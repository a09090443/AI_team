import os
from pathlib import Path
import sqlite3
import tempfile
import unittest
import database as d


class DatabaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name).resolve()
        self.storage = d.Storage(self.home,'sqlite')
        with d.contextlib.closing(sqlite3.connect(self.storage.path)) as db, db:
            db.executescript(d.schema())
            db.execute("INSERT INTO task(id,slack_channel,slack_thread_ts,requester_user_id,request_text,state,created_at,updated_at) VALUES ('1001','test','1','user','測試','COMPLETED','now','now')")
            db.execute('UPDATE task_sequence SET value=1036')
            db.execute("INSERT INTO skill_read VALUES ('test','1001','qa','local','now','test','1','ok')")
        self.files = self.home/'flow-assets/1001/v1/qa-call-001'
        self.files.mkdir(parents=True)
        for name in ('system.md','prompt.md'):
            (self.files/name).write_text('test '*300)
        with d.contextlib.closing(self.storage.connect(True)) as db:
            d.archive(self.home,db,'test')
            db.commit()

    def test_admin(self):
        from db_admin import Admin
        admin=Admin(self.storage,{'viewer':'a'*32,'operator':'b'*32})
        self.assertIsNone(admin.authenticate('unknown'))
        with self.assertRaises(ValueError):
            admin.submit('viewer',dict(action='backup',nonce=admin.state('viewer')['nonce']))
        request=dict(action='schedule',nonce=admin.state('operator')['nonce'],days='7',keep='5')
        admin.submit('operator',request)
        with self.assertRaises(ValueError):
            admin.submit('operator',request)
        self.assertEqual(Admin(self.storage,{}).schedule['days'],7)
        with self.assertRaises(ValueError):
            admin.submit('operator',dict(action='to-postgresql',nonce=admin.state('operator')['nonce'],name='unknown'))

    def test_backup(self):
        s=self.storage
        self.assertEqual((s.status()['refs'],s.status()['blobs']),(2,1))
        name=s.snapshot()['backup']
        self.assertEqual(s.run('verify',name)['verified'],name)
        folder=s.run('restore',name)['restored']
        self.assertEqual(d.Storage(s.folder/folder,'sqlite').status()['tasks'],1)
        with self.assertRaises(ValueError):
            s.run('restore','../ai-team.db')
        with (s.folder/name).open('ab') as file:
            file.write(b'bad')
        with self.assertRaises(ValueError):
            s.run('verify',name)

    @unittest.skipUnless(os.getenv('AI_TEAM_DB_NAME')=='dual_test','needs empty dual_test')
    def test_postgres(self):
        s=self.storage
        name=s.snapshot()['backup']
        s.run('to-postgresql',name)
        with self.assertRaises(ValueError):
            s.run('to-postgresql',name)
        pg=d.Storage(self.home,'postgresql')
        self.assertEqual(pg.status()['refs'],2)
        name=pg.snapshot()['backup']
        with d.contextlib.closing(d.sqlite(pg.folder/name)) as db:
            self.assertEqual(db.execute('SELECT value FROM task_sequence').fetchone()[0],1036)
            self.assertEqual(db.execute('SELECT rowid FROM skill_read').fetchone()[0],1)


if __name__=='__main__':
    unittest.main()
