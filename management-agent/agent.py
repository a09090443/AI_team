"""One outbound connector per installation. No listener, discovery or shell API."""
import contextlib
import hashlib
import http.client
import json
import os
from pathlib import Path
import random
import re
import signal
import sqlite3
import ssl
import subprocess
import sys
import threading
import time
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent
sys.path.insert(0,str(ROOT if (ROOT/'database.py').is_file() else ROOT.parent/'deploy/bootstrap'))
from database import Storage, check

ACTIONS = {'backup','check','verify','restore','restart'}
STOP = threading.Event()


def read_config(path):
    config=json.loads(path.read_text('utf-8'))
    mode=config.get('mode','standalone')
    check(mode in ('standalone','monitor','managed'),'無效模式')
    if mode=='standalone':
        return {'mode':'standalone'}
    url=urlsplit(config['url'])
    check(url.scheme=='https' and url.hostname and not url.username and not url.password
          and url.path in ('','/') and not url.query and not url.fragment,'只接受 HTTPS 中心網址')
    actions=set(config.get('actions',[]))
    check(actions<=ACTIONS and (mode=='managed' or not actions),'無效操作範圍')
    check(re.fullmatch('[A-Za-z0-9_-]{1,80}',config['id']),'無效識別')
    check(Path(config['home']).resolve()==Path(os.environ['AI_TEAM_HOME']).resolve(),'實例目錄不符')
    return config


class Connector:
    def __init__(self,path,config):
        self.path=path
        self.config=config
        self.url=urlsplit(config['url'])
        self.tls=ssl.create_default_context(cafile=config['ca'])
        self.tls.load_cert_chain(config['cert'],config['key'])
        self.storage=Storage(config['home'],os.getenv('AI_TEAM_DB_TYPE','sqlite'))
        self.home=self.storage.home
        self.id=config['id']
        self.actions=set(config.get('actions',[]))
        if os.getenv('INVOCATION_ID') or os.name!='posix' or not (self.home/'service.sh').is_file():
            self.actions.discard('restart')
        self.version='unknown'
        jar=self.home/'orchestrator/target/ai-team-orchestrator-0.1.0.jar'
        if jar.is_file():
            with jar.open('rb') as stream:
                self.version=hashlib.file_digest(stream,'sha256').hexdigest()[:16]
        journal=self.storage.folder/'operations.db'
        check(not journal.is_symlink(),'維運紀錄不可為符號連結')
        self.journal=sqlite3.connect(journal)
        self.journal.execute('CREATE TABLE IF NOT EXISTS work(id TEXT PRIMARY KEY, body TEXT NOT NULL, sent INTEGER NOT NULL)')
        self.journal.commit()
        self.generation=None
        self.revoked=threading.Event()

    def post(self,endpoint,body):
        conn=http.client.HTTPSConnection(self.url.hostname,self.url.port,timeout=32,context=self.tls)
        try:
            conn.request('POST','/api/agent/'+endpoint,json.dumps(body).encode(),{'Content-Type':'application/json'})
            res=conn.getresponse()
            if res.status in (401,403):
                raise PermissionError(endpoint)
            if res.status!=200:
                raise ConnectionError(str(res.status))
            return json.loads(res.read(4096))
        finally:
            conn.close()

    def service(self,operation):
        script=self.home/'service.sh'
        if not script.is_file() or script.is_symlink():
            return 'UNKNOWN'
        # The executable is local installation code, never an argument from the network.
        proc=subprocess.run(['/bin/bash',str(script),operation],cwd=self.home,timeout=60,
                            stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,check=False)
        if operation=='status':
            if proc.stdout.startswith(b'STOPPED'):
                return 'STOPPED'
            return 'RUNNING' if proc.returncode==0 and b'RUNNING PID=' in proc.stdout else 'UNKNOWN'
        check(proc.returncode==0,'服務操作失敗')
        return 'OK'

    def beat(self):
        size=-1
        try:
            with contextlib.closing(self.storage.connect()) as db:
                db.execute('SELECT 1 FROM task LIMIT 1')
                size=(self.storage.path.stat().st_size if self.storage.kind=='sqlite' else
                      db.execute('SELECT pg_database_size(current_database())').fetchone()[0])
        except Exception:
            pass
        return dict(generation=self.generation,mode=self.config['mode'],service=self.service('status'),
                    engine=self.storage.kind,size=size,id=self.id,version=self.version,actions=sorted(self.actions))

    def authorized(self,action):
        return (not STOP.is_set() and not self.revoked.is_set() and read_config(self.path)==self.config
                and self.config['mode']=='managed' and action in self.actions)

    def perform(self,action):
        if action=='restart':
            check(self.service('status')=='RUNNING','未知或已停機')
            check(not os.getenv('INVOCATION_ID'),'啟用 systemd 的 Agent 不可接管服務程序')
            self.service('stop')
            self.service('start')
            for _ in range(20):
                time.sleep(1)
                if self.service('status')=='RUNNING':
                    time.sleep(2)
                    if self.service('status')=='RUNNING':
                        return 'process-running'
            raise TimeoutError()
        if action in ('verify','restore'):
            name=self.storage.backups()[0]
            result=self.storage.run(action,name)
            return result.get('verified') or result['restored']
        if action=='backup':
            result=self.storage.snapshot()
            return result['backup']+':'+result['sha256']
        check(action=='check','未知操作')
        return 'tables:'+str(self.storage.run('check')['tables'])

    def flush(self):
        for job,body in self.journal.execute('SELECT id,body FROM work WHERE sent=0').fetchall():
            self.post('receipt',json.loads(body))
            with self.journal:
                self.journal.execute('UPDATE work SET sent=1 WHERE id=?',(job,))

    def execute(self,job):
        action=job['action']
        if not self.authorized(action) or job['generation']!=self.generation or job['expires']<=time.time():
            return
        body=dict(id=job['id'],generation=self.generation,action=action)
        if self.journal.execute('SELECT 1 FROM work WHERE id=?',(body['id'],)).fetchone():
            return
        check(self.post('start',body).get('accepted') is True,'未核准')
        body.update(outcome='UNKNOWN',receipt='interrupted')
        with self.journal:
            self.journal.execute('INSERT INTO work VALUES(?,?,0)',(body['id'],json.dumps(body)))
        try:
            check(self.authorized(action) and job['expires']>time.time(),'授權失效')
            body.update(receipt=self.perform(action),outcome='OK')
        except Exception as e:
            body.update(receipt=type(e).__name__,outcome='UNKNOWN' if action=='restart' else 'FAILED')
        with self.journal:
            self.journal.execute('UPDATE work SET body=? WHERE id=?',(json.dumps(body),body['id']))
        self.flush()

    def heartbeat(self):
        while not self.revoked.wait(30):
            try:
                if read_config(self.path)!=self.config:
                    self.revoked.set()
                    break
                self.post('heartbeat',self.beat())
            except (PermissionError,ValueError,FileNotFoundError):
                self.revoked.set()
            except Exception as e:
                print('heartbeat',type(e).__name__,flush=True)

    def run(self):
        delay=1
        try:
            while not STOP.is_set() and not self.revoked.is_set():
                try:
                    if read_config(self.path)!=self.config:
                        return
                    if self.generation is None:
                        response=self.post('register',self.beat())
                        check(response['id']==self.id,'授權實例不符')
                        self.generation=response['generation']
                        print('registered',self.id,flush=True)
                        threading.Thread(target=self.heartbeat,daemon=True).start()
                    self.flush()
                    if self.config['mode']=='managed':
                        job=self.post('poll',dict(generation=self.generation))
                        if job:
                            self.execute(job)
                    else:
                        STOP.wait(3)
                    delay=1
                except PermissionError as e:
                    if str(e) in ('start','receipt'):
                        STOP.wait(2)
                        continue
                    self.revoked.set()
                except Exception as e:
                    print('retry',type(e).__name__,flush=True)
                    STOP.wait(delay+random.random())
                    delay=min(60,delay*2)
        finally:
            self.revoked.set()
            if self.generation:
                with contextlib.suppress(Exception):
                    self.post('leave' if read_config(self.path)['mode']=='standalone' else 'stop',dict(generation=self.generation))
            self.journal.close()


def main():
    os.umask(0o077)
    if not os.environ.get('AI_TEAM_MANAGEMENT_CONFIG'):
        return
    path=Path(os.environ['AI_TEAM_MANAGEMENT_CONFIG'])
    config=read_config(path)
    if config['mode']=='standalone':
        return
    signal.signal(signal.SIGTERM,lambda *_:STOP.set())
    signal.signal(signal.SIGINT,lambda *_:STOP.set())
    Connector(path,config).run()


if __name__=='__main__':
    main()
