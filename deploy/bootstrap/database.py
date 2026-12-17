"""Offline database maintenance. Only server-configured targets are accepted."""
import argparse
import contextlib
import datetime as dt
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import sqlite3
import tempfile
import uuid

HERE = Path(__file__).resolve().parent
ROWIDS = {'agent_execution', 'experience_obstacle', 'skill_usage', 'skill_read'}
SERIAL = {'audit_log':'id', 'stage_attempt':'id', 'agent_outcome_event':'event_id',
          'agent_model_revision':'seq', 'experience_event':'seq', 'experience_usage':'id'}
MAX_FILE = 16 << 20


def check(ok, message):
    if not ok:
        raise ValueError(message)


def timestamp():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def schema():
    path = HERE / 'schema.sql'
    if not path.exists():
        path = HERE.parents[1] / 'orchestrator/src/main/resources/schema.sql'
    return path.read_text('utf-8')


def postgres_schema():
    # Generate only from the packaged DDL, never from source DB contents.
    ddl = re.sub(r'--[^\n]*', '', schema())
    ddl = re.sub(r'\bINTEGER\b', 'BIGINT', ddl)
    ddl = ddl.replace('REAL', 'DOUBLE PRECISION').replace('BLOB', 'BYTEA')
    ddl = ddl.replace('BIGINT PRIMARY KEY AUTOINCREMENT','BIGSERIAL PRIMARY KEY')
    for table in ('experience_event', 'experience_usage'):
        start = 'CREATE TABLE IF NOT EXISTS '+table+' ('
        before, after = ddl.split(start)
        ddl = before+start+after.replace('BIGINT PRIMARY KEY','BIGSERIAL PRIMARY KEY',1)
    for table in ROWIDS:
        start = 'CREATE TABLE IF NOT EXISTS '+table+' ('
        ddl = ddl.replace(start, start+'\n rowid BIGSERIAL UNIQUE,')
    return (HERE/'postgresql.sql').read_text('utf-8') + '\n' + ddl


def pg():
    import psycopg
    host = os.environ['AI_TEAM_DB_HOST']
    return psycopg.connect(host=host, port=int(os.getenv('AI_TEAM_DB_PORT','5432')),
        dbname=os.environ['AI_TEAM_DB_NAME'], user=os.environ['AI_TEAM_DB_USERNAME'],
        password=os.environ['AI_TEAM_DB_PASSWORD'], connect_timeout=5,
        sslmode='prefer' if host=='127.0.0.1' else 'verify-full')


def sqlite(path, write=False):
    check(not path.is_symlink() and path.is_file(), '缺少資料庫或路徑不安全')
    return sqlite3.connect(path.as_uri()+('?mode=rw' if write else '?mode=ro'), uri=True, timeout=3)


def tables(db):
    sql = ("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
           if isinstance(db,sqlite3.Connection) else
           "SELECT tablename FROM pg_tables WHERE schemaname=current_schema()")
    return {r[0] for r in db.execute(sql)}


def columns(db, name):
    return [x[0] for x in db.execute(f'SELECT * FROM "{name}" LIMIT 0').description]


def layout():
    with contextlib.closing(sqlite3.connect(':memory:')) as db:
        db.executescript(schema())
        return {k:columns(db,k) for k in sorted(tables(db))}


def validate(db):
    model = layout()
    check(tables(db)==set(model), '資料表與目前版本不符，請先完成升級')
    for name, fields in model.items():
        expected = fields[:]
        if name in ROWIDS and not isinstance(db,sqlite3.Connection):
            expected.insert(0,'rowid')
        check(columns(db,name)==expected, '欄位不符 '+name)
    check(db.execute('SELECT version FROM storage_revision').fetchall()==[(1,)], '版本不符')
    check(db.execute('SELECT count(*) FROM task_sequence WHERE id=1').fetchone()[0]==1, '缺少發號器')
    if isinstance(db,sqlite3.Connection):
        check(db.execute('PRAGMA integrity_check').fetchall()==[('ok',)], 'SQLite 完整性驗證失敗')
    check(not db.execute('''SELECT 1 FROM task_artifact a LEFT JOIN artifact_blob b
        ON a.scope=b.scope AND a.digest=b.digest WHERE b.digest IS NULL LIMIT 1''').fetchone(), '缺少附件')
    for digest, codec, size, content in db.execute('SELECT digest,codec,raw_size,content FROM artifact_blob'):
        check(0<=size<=MAX_FILE and codec in ('gzip','none'), '不支援的附件')
        raw = gzip.GzipFile(fileobj=io.BytesIO(content)).read(size+1) if codec=='gzip' else content
        check(len(raw)==size and hashlib.sha256(raw).hexdigest()==digest, '附件驗證失敗')
    return model


def transfer(src, dest):
    model = validate(src)
    to_pg = not isinstance(dest,sqlite3.Connection)
    check(not tables(dest), '目的資料庫必須為空白')
    if to_pg:
        dest.execute(postgres_schema())
    else:
        dest.executescript(schema())
    dest.execute('DELETE FROM task_sequence')
    dest.execute('DELETE FROM storage_revision')
    counts = {}
    for name, fields in model.items():
        if name in ROWIDS:
            fields.insert(0, 'rowid')
        names = ','.join('"'+f+'"' for f in fields)
        select = f'SELECT {names} FROM "{name}"'
        params = ','.join(['%s' if to_pg else '?']*len(fields))
        insert = f'INSERT INTO "{name}" ({names}) VALUES ({params})'
        query = src.execute(select) if to_pg else src.cursor(name='transfer_'+name)
        if not to_pg:
            query.execute(select)
        counts[name] = 0
        with contextlib.closing(dest.cursor()) as writer:
            while rows := query.fetchmany(1 if name=='artifact_blob' else 128):
                writer.executemany(insert,rows)
                counts[name] += len(rows)
        query.close()
        # Order-independent multiset comparison, including NULL and binary values.
        def hashes(db):
            def digest(row):
                h = hashlib.sha256()
                for v in row:
                    b = v if isinstance(v,bytes) else json.dumps(v,ensure_ascii=False).encode()
                    h.update(len(b).to_bytes(8,'big'))
                    h.update(b)
                return h.digest()
            with contextlib.closing(db.cursor() if isinstance(db,sqlite3.Connection)
                                    else db.cursor(name='verify_'+name)) as cursor:
                cursor.execute(select)
                if name=='artifact_blob' and hasattr(cursor,'itersize'):
                    cursor.itersize=1
                return sorted(digest(row) for row in cursor)
        check(hashes(src)==hashes(dest),'內容比對失敗 '+name)
        key = 'rowid' if name in ROWIDS else SERIAL.get(name)
        if key:
            high = src.execute(f'SELECT coalesce(max({key}),0) FROM "{name}"').fetchone()[0]
            if to_pg:
                seq = src.execute('SELECT seq FROM sqlite_sequence WHERE name=?',(name,)).fetchone()
                high = max(high,seq[0] if seq else 0)
                if high:
                    dest.execute("SELECT setval(pg_get_serial_sequence(%s,%s),%s,true)",(name,key,high))
            elif name in ('audit_log','stage_attempt','agent_outcome_event','agent_model_revision'):
                seq = src.execute(f'SELECT last_value,is_called FROM "{name}_{key}_seq"').fetchone()
                if seq[1]:
                    dest.execute('DELETE FROM sqlite_sequence WHERE name=?',(name,))
                    dest.execute('INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)',(name,max(high,seq[0])))
    validate(dest)
    return counts


def archive(home, db, scope):
    check(re.fullmatch(r'[A-Za-z0-9_.-]{1,100}',scope), '缺少實例範圍')
    count = skipped = 0
    root = home/'flow-assets'
    check(root.is_dir() and not root.is_symlink(), '找不到安全的歷程目錄')
    for task, in db.execute('SELECT id FROM task'):
        if not re.fullmatch(r'\d+',task):
            continue
        for file in (root/task).glob('*/*-call-*/*'):
            rel = file.relative_to(root)
            node = file.parent.name.split('-call-')[0]
            if file.name not in {'input.json','system.md','prompt.md','schema.json','rejected.json',node+'-handoff-reports.json'}:
                continue
            if any(not re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9_.-]*',part) for part in rel.parts):
                continue
            if file.resolve()!=file or not file.is_file() or file.stat().st_nlink!=1:
                skipped+=1
                continue
            with file.open('rb') as stream:
                raw=stream.read(MAX_FILE+1)
            if len(raw)>MAX_FILE or re.search(rb'-----BEGIN .*PRIVATE KEY|xox[baprs]-|xapp-|gh[pousr]_|sk-[\w-]{20,}',raw):
                skipped+=1
                continue
            digest=hashlib.sha256(raw).hexdigest()
            compressed=gzip.compress(raw,mtime=0)
            codec,data=('gzip',compressed) if len(compressed)<len(raw) else ('none',raw)
            for table,values in [('artifact_blob',(scope,digest,codec,len(raw),data)),
                                 ('task_artifact',(scope,task,rel.as_posix(),digest,dt.datetime.fromtimestamp(file.parent.stat().st_mtime,dt.timezone.utc).isoformat()))]:
                mark='?' if isinstance(db,sqlite3.Connection) else '%s'
                db.execute('INSERT INTO '+table+' VALUES('+','.join([mark]*len(values))+') ON CONFLICT DO NOTHING',values)
            count+=1
    validate(db)
    return dict(files=count,skipped=skipped)


class Storage:
    def __init__(self,home,kind):
        check(kind in ('sqlite','postgresql'),'未知資料庫')
        self.home=Path(home).resolve(strict=True)
        self.kind=kind
        self.path=self.home/'ai-team.db'
        self.folder=self.home/'database-backups'
        self.folder.mkdir(mode=0o700,exist_ok=True)
        check(self.folder.resolve()==self.folder,'備份路徑不安全')

    def connect(self,write=False):
        if self.kind=='sqlite':
            return sqlite(self.path,write)
        db=pg()
        db.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ'+('' if write else ' READ ONLY'))
        return db

    def backups(self):
        return sorted([f.name for f in self.folder.glob('*.db') if not f.is_symlink()
                       and re.fullmatch(r'[0-9T-]+-[a-f0-9]{12}\.db',f.name)],reverse=True)

    def status(self):
        result=dict(engine=self.kind,backups=self.backups(),online=False)
        try:
            with contextlib.closing(self.connect()) as db:
                size=(self.path.stat().st_size if self.kind=='sqlite' else
                      db.execute('SELECT pg_database_size(current_database())').fetchone()[0])
                tasks=db.execute('SELECT count(*) FROM task').fetchone()[0]
                blobs,unique,packed=db.execute('SELECT count(*),coalesce(sum(raw_size),0),coalesce(sum(length(content)),0) FROM artifact_blob').fetchone()
                refs,raw=db.execute('SELECT count(*),coalesce(sum(raw_size),0) FROM task_artifact JOIN artifact_blob USING(scope,digest)').fetchone()
                version=db.execute('SELECT max(version) FROM storage_revision').fetchone()[0]
                result.update(online=True,size=size,tasks=tasks,version=version,blobs=blobs,
                              unique=int(unique),packed=int(packed),refs=refs,raw=int(raw))
        except Exception:
            result['error']='無法讀取資料庫，請核對連線及版本'
        return result

    def snapshot(self):
        name=dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%S-')+uuid.uuid4().hex[:12]+'.db'
        with tempfile.TemporaryDirectory(dir=self.folder) as tmp:
            path=Path(tmp)/name
            with contextlib.closing(self.connect()) as src, contextlib.closing(sqlite3.connect(path)) as dest:
                if self.kind=='sqlite':
                    src.backup(dest)
                else:
                    transfer(src,dest)
                dest.commit()
                validate(dest)
            digest=checksum(path)
            (self.folder/(name+'.sha256')).write_text(digest)
            path.rename(self.folder/name)
        return dict(backup=name,sha256=digest)

    def run(self,action,name=None):
        if action=='status':
            return self.status()
        if action=='backup':
            return self.snapshot()
        if action=='import':
            with contextlib.closing(self.connect(True)) as db:
                result=archive(self.home,db,os.environ['AI_TEAM_ARTIFACT_SCOPE'])
                db.commit()
                return result
        if action=='check':
            with contextlib.closing(self.connect()) as db:
                return dict(tables=len(validate(db)))
        if action=='preflight':
            with contextlib.closing(self.connect()) as src:
                validate(src)
                if self.kind=='sqlite':
                    with contextlib.closing(pg()) as dest:
                        check(not tables(dest),'目的資料庫必須為空白')
                else:
                    check(not self.path.exists(),'目標 SQLite 已存在')
            return dict(target='postgresql' if self.kind=='sqlite' else 'sqlite')
        check(name in self.backups(),'請指定備份')
        path=self.folder/name
        check(checksum(path)==(self.folder/(name+'.sha256')).read_text(),'備份雜湊不符')
        with contextlib.closing(sqlite(path)) as src:
            validate(src)
            if action=='verify':
                return dict(verified=name)
            if action=='restore':
                # Never replace a live database. Publish an isolated, verified copy.
                with tempfile.TemporaryDirectory(dir=self.folder) as tmp:
                    out=Path(tmp)/'ai-team.db'
                    with contextlib.closing(sqlite3.connect(out)) as dest:
                        src.backup(dest)
                        validate(dest)
                    restored=self.folder/('restore-'+uuid.uuid4().hex)
                    restored.mkdir(mode=0o700)
                    out.rename(restored/'ai-team.db')
                return dict(restored=restored.name)
            if action=='to-postgresql':
                with pg() as dest:
                    return transfer(src,dest)
            raise ValueError('不支援的操作')


def checksum(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream,'sha256').hexdigest()


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('action',choices=['status','backup','verify','restore','check','preflight',
                                         'import','to-postgresql','init-postgresql','serve','audit','export','idle'])
    parser.add_argument('name',nargs='?')
    args=parser.parse_args()
    os.umask(0o077)
    storage=Storage(os.environ['AI_TEAM_HOME'],os.getenv('AI_TEAM_DB_TYPE','sqlite'))
    if args.action=='idle' and storage.kind=='sqlite' and not storage.path.exists():
        return
    if args.action in ('idle','audit','export'):
        with contextlib.closing(storage.connect()) as db:
            if args.action=='idle':
                busy=db.execute("SELECT count(*) FROM task WHERE state LIKE '%RUNNING' OR state IN ('QUEUED','RESUME_QUEUED','TRIAGE_QUEUED')").fetchone()[0]
                check(not busy,'有執行中或排隊任務，拒絕停止')
            elif args.action=='export':
                check(storage.kind=='postgresql','僅供 PostgreSQL 停機備份使用')
                with Path(args.name).open('xb'):
                    pass
                with contextlib.closing(sqlite3.connect(args.name)) as dest:
                    transfer(db,dest)
                    dest.commit()
            else:
                if args.name=='list':
                    cursor=db.execute('SELECT id,state,created_at,updated_at FROM task ORDER BY CAST(id AS BIGINT) DESC')
                elif args.name=='cost':
                    cursor=db.execute('SELECT task_id,sum(cost_usd) AS reported_usd FROM audit_log GROUP BY task_id')
                else:
                    check(re.fullmatch(r'[0-9]+',args.name or ''),'無效的任務編號')
                    param='?' if storage.kind=='sqlite' else '%s'
                    cursor=db.execute('SELECT at,actor,action,detail,session_id FROM audit_log WHERE task_id='+param+' ORDER BY id',(args.name,))
                print(*[col[0] for col in cursor.description],sep='\t')
                for row in cursor:
                    print(*row,sep='\t')
        return
    if args.action=='serve':
        from db_admin import serve
        return serve(storage)
    if args.action=='init-postgresql':
        with pg() as dest:
            check(not tables(dest),'目的資料庫必須為空白')
            dest.execute(postgres_schema())
            validate(dest)
        return
    print(json.dumps(storage.run(args.action,args.name),ensure_ascii=False))


if __name__=='__main__':
    main()
