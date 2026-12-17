"""Loopback-only maintenance service, independent of the Slack process."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from collections import deque
from pathlib import Path
import hmac
import json
import os
import secrets
import threading
import time
from database import check, timestamp, checksum

ACTIONS = {'viewer':set(), 'backup':{'backup','verify','check'},
           'operator':{'backup','verify','check','restore','preflight','import','to-postgresql'}}
MESSAGES = {'backup':'已建立並檢查備份','verify':'雜湊與資料庫檢查通過',
            'restore':'已還原至獨立目錄','check':'結構、附件及雜湊檢查通過',
            'preflight':'已確認目的庫空白，尚未切換服務','import':'已完成派工檔案掃描',
            'to-postgresql':'已寫入空白 PostgreSQL 並逐表核對，尚未切換服務'}


class Admin:
    def __init__(self, storage, keys):
        self.storage=storage
        self.keys=keys
        self.lock=threading.Lock()
        self.nonces={}
        self.log=storage.folder/'maintenance.jsonl'
        check(not self.log.is_symlink(),'不安全的紀錄路徑')
        self.history=deque(maxlen=60)
        if self.log.exists():
            with self.log.open(encoding='utf8') as stream:
                for line in stream:
                    self.history.append(json.loads(line))
        self.active=None
        self.approval=None
        self.cached=None

        self.policy=storage.folder/'schedule.json'
        check(not self.policy.is_symlink(),'不安全的排程路徑')
        self.schedule=json.loads(self.policy.read_text()) if self.policy.exists() else dict(days=0,keep=0,next=0)
        if self.history and self.history[-1]['state']=='running':
            self.record('operator',self.history[-1]['action'],'failed','服務中斷，請核對已產生的結果')

    def save_policy(self):
        temp=self.policy.with_suffix('.tmp')
        check(not temp.is_symlink(),'排程路徑不安全')
        temp.write_text(json.dumps(self.schedule))
        temp.replace(self.policy)

    def scheduled(self):
        while True:
            time.sleep(30)
            with self.lock:
                if self.active or not self.schedule['days'] or time.time()<self.schedule['next']:
                    continue
                self.schedule['next']=time.time()+86400*self.schedule['days']
                self.save_policy()
                self.record('scheduler','backup','running','排程備份')
                self.active='backup'
            self.execute('scheduler','backup',None)

    def authenticate(self, token):
        for role,key in self.keys.items():
            if hmac.compare_digest(token.encode(),key.encode()):
                return role
        return None

    def record(self, role, action, state, message):
        row=dict(at=timestamp(),role=role,action=action,state=state,message=message)
        with self.log.open('a',encoding='utf8') as stream:
            print(json.dumps(row,ensure_ascii=False),file=stream,flush=True)
            os.fsync(stream.fileno())
        self.history.append(row)

    def state(self,role):
        with self.lock:
            if self.cached is None or (not self.active and time.monotonic()-self.cached[0]>20):
                self.cached=(time.monotonic(),self.storage.status())
            nonce=secrets.token_urlsafe()
            self.nonces[role]=nonce
            return dict(**self.cached[1],role=role,rights=sorted(ACTIONS[role]),nonce=nonce,
                        schedule=self.schedule.copy(),active=self.active,history=list(reversed(self.history)),approved=self.approval is not None)

    def submit(self,role,data):
        action=data.get('action')
        with self.lock:
            check(action in ACTIONS[role] or (action=='schedule' and role=='operator'),'無權限')
            check(data.get('nonce') and self.nonces.pop(role,None)==data['nonce'],'請重新整理')
            check(not self.active,'已有工作')
            if action=='schedule':
                days=int(data.get('days','-1'))
                keep=int(data.get('keep','-1'))
                check(days in (0,1,7) and 0<=keep<=365,'無效排程')
                self.schedule=dict(days=days,keep=keep,next=time.time()+86400*days)
                self.save_policy()
                self.record(role,action,'ok',f'週期 {days} 天，保留提醒 {keep} 份')
                return
            name=data.get('name')
            if action=='to-postgresql':
                check(name in self.storage.backups(),'無效的備份')
                check(self.storage.kind=='sqlite' and self.approval and self.approval[:2]==(name,self.target()) and time.monotonic()<self.approval[2] and checksum(self.storage.folder/name)==self.approval[3],'請重新預檢')
            self.approval=None
            self.record(role,action,'running','執行中')
            self.active=action
            threading.Thread(target=self.execute,args=(role,action,name)).start()

    def target(self):
        return tuple(os.getenv('AI_TEAM_DB_'+k) for k in ('HOST','PORT','NAME','USERNAME'))

    def execute(self,role,action,name):
        approval=None
        try:
            if action=='preflight' and self.storage.kind=='sqlite':
                self.storage.run('verify',name)
                approval=(name,self.target(),time.monotonic()+300,checksum(self.storage.folder/name))
            result=self.storage.run(action,name)
            message=MESSAGES[action]
            if action=='import':
                message+=f" · {result['files']} 份，略過 {result['skipped']} 份"
            elif action in ('backup','restore'):
                message+=' · '+(result.get('backup') or result['restored'])
            elif name and action in ('verify','preflight','to-postgresql'):
                message+=' · '+name
            state='ok'
        except Exception as error:
            approval=None
            state='failed'
            message=type(error).__name__+' · '+{
                'preflight':'請檢查備份、目標連線及空白資料庫',
                'verify':'請檢查備份及對應雜湊檔',
                'import':'請檢查實例範圍及派工目錄',
                'to-postgresql':'請檢查目標權限、空白狀態與資料相容性'
            }.get(action,'請檢查連線、結構、容量與檔案權限')
        with self.lock:
            self.record(role,action,state,message)
            self.approval=approval
            self.active=None
            self.cached=None


def serve(storage):
    keys={role:os.getenv('AI_TEAM_ADMIN_'+role.upper()) for role in ACTIONS}
    keys={k:v for k,v in keys.items() if v}
    check(keys and all(len(v)>=32 and v.isascii() for v in keys.values()) and len(set(keys.values()))==len(keys),
          '請為啟用的角色設定不同的管理金鑰，至少 32 個 ASCII 字元')
    admin=Admin(storage,keys)
    address='127.0.0.1:'+str(int(os.getenv('AI_TEAM_ADMIN_PORT','18731')))
    page=Path(__file__).with_name('db_admin.html').read_bytes()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args):
            pass

        def send(self,status,data):
            html=isinstance(data,bytes)
            body=data if html else json.dumps(data).encode()
            self.send_response(status)
            self.send_header('Content-Type',('text/html' if html else 'application/json')+'; charset=utf-8')
            self.send_header('Cache-Control','no-store')
            self.send_header('Content-Length',str(len(body)))
            self.send_header('Content-Security-Policy',"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'")
            self.send_header('X-Content-Type-Options','nosniff')
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path!='/' or self.headers.get('Host')!=address:
                return self.send(404,{})
            self.send(200,page)

        def do_POST(self):
            role=admin.authenticate(self.headers.get('Authorization','').removeprefix('Bearer '))
            if not role or self.headers.get('Host')!=address or self.headers.get('Origin')!='http://'+address:
                return self.send(403,{})
            try:
                length=int(self.headers.get('Content-Length',0))
                check(0<length<=1024 and self.headers.get('Content-Type')=='application/json','請求格式錯誤')
                data=json.loads(self.rfile.read(length))
                check(isinstance(data,dict) and all(isinstance(v,str) for v in data.values()),'格式錯誤')
                if self.path=='/status':
                    return self.send(200,admin.state(role))
                if self.path=='/run':
                    admin.submit(role,data)
                    return self.send(202,{})
            except (ValueError,TypeError):
                return self.send(409,{})
            self.send(404,{})

    threading.Thread(target=admin.scheduled,daemon=True).start()
    print('http://'+address,flush=True)
    ThreadingHTTPServer(('127.0.0.1',int(address.split(':')[1])),Handler).serve_forever()
