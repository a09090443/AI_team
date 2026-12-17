"""Isolated integration test. Run after packaging the UI and center, with JDK and OpenSSL on PATH."""
import contextlib
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import sqlite3
import ssl
import subprocess
import tempfile
import time
import unittest
import sys

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'deploy/bootstrap'))
from database import schema

def run(*args):
    subprocess.run(args,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)

def write(path,obj):
    tmp=path.with_suffix('.new')
    tmp.write_text(json.dumps(obj))
    tmp.replace(path)

def wait(fn,timeout=45):
    end=time.monotonic()+timeout
    while time.monotonic()<end:
        try:
            value=fn()
            if value:
                return value
        except (ConnectionError,TimeoutError):
            pass
        time.sleep(.35)
    raise AssertionError('timeout: '+fn.__name__)

def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(36)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()

class Fleet:
    def __init__(self,folder,port):
        self.dir=folder
        self.port=port
        self.url='https://127.0.0.1:'+str(port)
        self.password=secrets.token_hex(24)
        self.tokens={name:secrets.token_hex(32) for name in ['admin','viewer','operator']}
        self.policy={'agents':[], 'users':[dict(name=k,hash=hashlib.sha256(v.encode()).hexdigest(),
                    role=k,instances=['*'] if k=='admin' else ['alpha']) for k,v in self.tokens.items()]}
        self.file=folder/'policy.json'
        write(self.file,self.policy)
        self.ca=folder/'ca.crt'
        self.cakey=folder/'ca.key'
        run('openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','2','-subj','/CN=fleet-test-ca',
            '-keyout',self.cakey,'-out',self.ca)
        self.tls=ssl.create_default_context(cafile=str(self.ca))
        self.cert('center',True)
        run('openssl','pkcs12','-export','-in',folder/'center.crt','-inkey',folder/'center.key',
            '-out',folder/'server.p12','-passout','pass:'+self.password)
        run('keytool','-importcert','-noprompt','-alias','test-ca','-keystore',folder/'trust.p12',
            '-storetype','PKCS12','-file',self.ca,'-storepass',self.password)

    def cert(self,name,server=False):
        base=self.dir/name
        ext=base.with_suffix('.ext')
        ext.write_text('basicConstraints=CA:FALSE\nextendedKeyUsage='+
                      ('serverAuth\nsubjectAltName=IP:127.0.0.1' if server else 'clientAuth'))
        key=base.with_suffix('.key')
        crt=base.with_suffix('.crt')
        csr=base.with_suffix('.csr')
        run('openssl','req','-new','-newkey','rsa:2048','-nodes','-subj','/CN='+name,'-keyout',key,'-out',csr)
        run('openssl','x509','-req','-in',csr,'-CA',self.ca,'-CAkey',self.cakey,'-CAcreateserial',
            '-days','2','-extfile',ext,'-out',crt)
        return hashlib.sha256(ssl.PEM_cert_to_DER_cert(crt.read_text())).hexdigest()

    def prepare(self,name,host,mode):
        home=self.dir/('home-'+name)
        home.mkdir()
        with contextlib.closing(sqlite3.connect(home/'ai-team.db')) as db:
            db.executescript(schema())
            db.execute("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES('1001','demo','1','demo','demo','COMPLETED','now','now')")
            db.commit()
        config=dict(mode=mode)
        if mode!='standalone':
            actions=['backup','check','verify','restore'] if mode=='managed' else []
            fp=self.cert(name)
            self.policy['agents'].append(dict(id=name,host=host,name='Web API',mode=mode,actions=actions,fingerprint=fp))
            write(self.file,self.policy)
            config.update(id=name,home=str(home),url=self.url,ca=str(self.ca),
                          cert=str(self.dir/(name+'.crt')),key=str(self.dir/(name+'.key')),actions=actions)
        write(home/'config.json',config)

    def center(self):
        jar=ROOT/'management-center/target/management-center-0.1.0.jar'
        with (self.dir/'center.log').open('ab') as log:
            return subprocess.Popen(['java','-jar',str(jar)],cwd=self.dir,env=dict(os.environ,
            CENTER_POLICY=str(self.file),CENTER_STORE_PASSWORD=self.password,CENTER_PORT=str(self.port),
            CENTER_KEYSTORE=str(self.dir/'server.p12'),CENTER_TRUSTSTORE=str(self.dir/'trust.p12'),
            CENTER_JDBC_URL=os.getenv('TEST_CENTER_JDBC_URL','jdbc:sqlite:'+str(self.dir/'fleet.db'))),
            stdout=log,stderr=subprocess.STDOUT)

    def agent(self,name):
        home=self.dir/('home-'+name)
        return subprocess.Popen([sys.executable,'-B',str(ROOT/'management-agent/agent.py')],cwd=home,
            env=dict(os.environ,AI_TEAM_HOME=str(home),AI_TEAM_DB_TYPE='sqlite',
                     AI_TEAM_MANAGEMENT_CONFIG=str(home/'config.json')))

    def request(self,path='overview',body=None,who='admin',agent=None,expect=200):
        tls=self.tls
        if agent:
            tls=ssl.create_default_context(cafile=str(self.ca))
            tls.load_cert_chain(self.dir/(agent+'.crt'),self.dir/(agent+'.key'))
        conn=http.client.HTTPSConnection('127.0.0.1',self.port,context=tls,timeout=26)
        try:
            conn.request('POST' if body is not None else 'GET','/api/'+path,
                json.dumps(body) if body is not None else None,
                {'Content-Type':'application/json','Authorization':'Bearer '+self.tokens.get(who,'invalid')})
            r=conn.getresponse()
            data=r.read()
            assert r.status==expect,(path,r.status,expect)
            return json.loads(data) if expect==200 else None
        finally:
            conn.close()

    def rows(self):
        return {r['id']:r for r in self.request()['instances']}

    def batch(self,action,names):
        import uuid
        rows=self.rows()
        return dict(requestId=str(uuid.uuid4()),action=action,targets={k:rows[k]['generation'] for k in names})


class FleetTest(unittest.TestCase):
    def test_fleet(self):
        temp=tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0))
            port=sock.getsockname()[1]
        url=os.getenv('TEST_CENTER_JDBC_URL')
        if url:
            self.assertRegex(url,r'^jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/fleet_test$')
        f=Fleet(Path(temp.name),port)
        center=f.center()
        self.addCleanup(stop,center)
        wait(f.request)
        f.request(who='bad',expect=403)
        f.request('agent/register',{},expect=403)
        def add(name,host,mode):
            f.prepare(name,host,mode)
            proc=f.agent(name)
            self.addCleanup(stop,proc)
            return proc
        private=add('private','east','standalone')
        self.assertEqual(private.wait(5),0)
        a=add('alpha','east','managed')
        wait(lambda:'alpha' in f.rows())
        b=add('bravo','east','monitor')
        c=add('charlie','west','managed')
        d=add('delta','west','monitor')
        wait(lambda:len(f.rows())==4)
        rows=f.rows()
        self.assertEqual(set(rows),{'alpha','bravo','charlie','delta'})
        self.assertNotIn('restart',rows['alpha']['actions'])
        # Remove a grant while running, without restarting the center.
        member=f.policy['agents'].pop()
        write(f.file,f.policy)
        self.assertNotIn('delta',f.rows())
        f.policy['agents'].append(member)
        write(f.file,f.policy)
        self.assertIn('delta',f.rows())
        self.assertEqual({i['host'] for i in rows.values()},{'east','west'})
        self.assertEqual(len(f.request(who='viewer')['instances']),1)
        f.request('jobs',f.batch('backup',['alpha','bravo']),expect=403)
        batch=f.batch('backup',['alpha','charlie'])
        for who in ('viewer','operator'):
            f.request('jobs',batch,who,expect=403)
        self.assertFalse(f.request()['jobs'])
        for _ in range(2):
            f.request('jobs',batch)
        wait(lambda:len([j for j in f.request()['jobs'] if j['status']=='OK'])==2)
        for name,count in [('private',0),('bravo',0),('alpha',1),('charlie',1)]:
            self.assertEqual(len(list((f.dir/('home-'+name)/'database-backups').glob('*-*.db'))),count)
        for action in ('verify','restore','check'):
            f.request('jobs',f.batch(action,['alpha']))
            wait(lambda:any(j['action']==action and j['status']=='OK' for j in f.request()['jobs']))
        # Revoke between offer and execution. A second request cannot start the stale job.
        f.prepare('manual','east','managed')
        beat=dict(id='manual',generation=None,mode='managed',engine='sqlite',size=1,service='UNKNOWN',version='test',actions=['backup'])
        session=f.request('agent/register',beat,agent='manual')
        f.request('jobs',f.batch('backup',['manual']))
        gen=session['generation']
        job=f.request('agent/poll',dict(generation=gen),agent='manual')
        body=dict(id=job['id'],action='backup',generation=gen)
        f.request('revoke',dict(id='manual',generation=gen),who='operator',expect=403)
        f.request('revoke',dict(id='manual',generation=gen))
        f.request('agent/start',body,agent='manual',expect=403)
        f.request('agent/register',beat,agent='manual',expect=403)
        self.assertNotIn('manual',f.rows())
        stop(b)
        wait(lambda:f.rows()['bravo']['state']=='STOPPED')
        b=f.agent('bravo')
        self.addCleanup(stop,b)
        wait(lambda:f.rows()['bravo']['generation']!=rows['bravo']['generation'])
        f.request('revoke',dict(id='bravo',generation=rows['bravo']['generation']),expect=403)
        write(f.dir/'home-bravo/config.json',dict(mode='standalone'))
        wait(lambda:'bravo' not in f.rows())
        # Service loss leaves in-flight operations ambiguous. A late receipt settles them once.
        f.prepare('resumable','west','managed')
        beat['id']='resumable'
        generation=f.request('agent/register',beat,agent='resumable')['generation']
        f.request('jobs',f.batch('backup',['resumable']))
        outstanding=f.request('agent/poll',dict(generation=generation),agent='resumable')
        started=dict(id=outstanding['id'],action='backup',generation=generation)
        f.request('agent/start',started,agent='resumable')
        f.request('agent/start',started,agent='resumable',expect=403)
        stop(center)
        from database import Storage
        self.assertIn('sha256',Storage(f.dir/'home-private','sqlite').snapshot())
        center=f.center()
        self.addCleanup(stop,center)
        wait(f.request)
        self.assertEqual(set(f.rows()),{'alpha','charlie','delta','resumable'})
        for _ in range(2):
            f.request('agent/receipt',dict(**started,outcome='OK',receipt='test-ack'),agent='resumable')
        self.assertEqual(len([j for j in f.request()['jobs'] if j['receipt']=='test-ack']),1)
        f.request('jobs',f.batch('check',['charlie']))
        wait(lambda:any(j['action']=='check' and j['instance_id']=='charlie' and j['status']=='OK' for j in f.request()['jobs']))
        for proc in [a,c,d]:
            proc.terminate()


if __name__=='__main__':
    os.umask(0o077)
    unittest.main()
