"""Regression coverage for the audit's reproducible data-safety issues."""
import asyncio, os, subprocess, sys, tempfile, unittest
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from aiohttp.test_utils import TestClient, TestServer
from desktop.save_locations import SaveLocations
from desktop.preferences import Preferences
from server import make_app, SERVER_STATE, client_address


class SaveSafety(unittest.TestCase):
    def test_crash_never_exposes_partial_final(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); folder=root/'files';folder.mkdir()
            s=SaveLocations(root);s.mode='custom';s.folder=folder
            token=s.begin('report.txt',100);s.write(token,b'partial')
            self.assertFalse((folder/'report.txt').exists())
            self.assertTrue(list(folder.glob('.dropbridge-*.part')))
            s.close()
            self.assertEqual(list(folder.iterdir()),[])

    def test_process_exit_leaves_only_staging(self):
        with tempfile.TemporaryDirectory() as d:
            folder=Path(d)
            code="""import os,sys
from pathlib import Path
from desktop.save_locations import SaveLocations
s=SaveLocations(sys.argv[1]);s.mode='custom';s.folder=Path(sys.argv[1])
t=s.begin('archive.zip',1048576);s.write(t,b'x'*65536)
s.open_files[t][0].flush()
os._exit(0)
"""
            subprocess.run([sys.executable,'-c',code,d],check=True)
            self.assertFalse((folder/'archive.zip').exists())
            self.assertEqual(len(list(folder.glob('.dropbridge-*.part'))),1)

    def test_collision_and_unknown_commit(self):
        with tempfile.TemporaryDirectory() as d:
            folder=Path(d);(folder/'report.txt').write_bytes(b'original')
            s=SaveLocations(folder);s.mode='custom';s.folder=folder
            a=s.begin('report.txt',3);b=s.begin('report.txt',3)
            s.write(a,b'abc');s.write(b,b'xyz')
            s.end(a,True);s.end(b,True)
            self.assertEqual((folder/'report.txt').read_bytes(),b'original')
            self.assertEqual((folder/'report (1).txt').read_bytes(),b'abc')
            self.assertEqual((folder/'report (2).txt').read_bytes(),b'xyz')
            with self.assertRaises(ValueError):s.end(a,True)
            s.end(a,False)
            with self.assertRaises(ValueError):s.write(a,b'x')

    def test_truncated_and_publish_failure(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as d:
            folder=Path(d);s=SaveLocations(folder);s.mode='custom';s.folder=folder
            a=s.begin('short',3);s.write(a,b'x')
            with self.assertRaises(ValueError):s.end(a,True)
            b=s.begin('complete',1);s.write(b,b'x')
            with patch('desktop.save_locations.publish_unique',side_effect=OSError('disk error')):
                with self.assertRaises(OSError):s.end(b,True)
            self.assertFalse((folder/'complete').exists())
            self.assertEqual(len(list(folder.glob('.dropbridge-*.part'))),1)

    def test_connection_choice_migration(self):
        with tempfile.TemporaryDirectory() as d:
            p=Preferences(d);p.set_workspace_preferences({'connectionChoice':'host'})
            self.assertEqual(Preferences(d).workspace['connectionChoice'],'host')
            with self.assertRaises(ValueError):p.set_workspace_preferences({'connectionChoice':[]})
            p.set_workspace_preferences({'lanFirst':False})
            self.assertEqual(Preferences(d).workspace['connectionChoice'],'online')


class ServerSafety(unittest.IsolatedAsyncioTestCase):
    async def test_isolation_and_proxy_quota(self):
        a=make_app(lan_mode=True,stun_url='',relay_bytes_per_minute=123,rooms_per_client=1,trusted_proxy_hops=1)
        b=make_app(lan_mode=False,rooms_per_client=1)
        self.assertIsNot(a[SERVER_STATE].rooms,b[SERVER_STATE].rooms)
        self.assertEqual(a[SERVER_STATE].relay_bytes_per_minute,123)
        self.assertNotEqual(a[SERVER_STATE].relay_file_limit,b[SERVER_STATE].relay_file_limit)
        async with TestClient(TestServer(a)) as client:
            origin=str(client.make_url('/')).rstrip('/')
            async def create(room,xff):
                ws=await client.ws_connect('/ws',headers={'Origin':origin,'X-Forwarded-For':xff})
                await ws.send_json({'v':4,'t':'create','room':room,'name':'test'})
                return ws,await ws.receive_json(timeout=2)
            one,msg=await create('a'*64,'198.51.100.1')
            self.assertEqual(msg['t'],'welcome')
            two,msg=await create('b'*64,'198.51.100.1')
            self.assertEqual(msg['t'],'error')
            three,msg=await create('c'*64,'198.51.100.2')
            self.assertEqual(msg['t'],'welcome')
            self.assertFalse(b[SERVER_STATE].rooms)
            await one.close();await two.close();await three.close()

    async def test_malformed_initial_type_and_version(self):
        async with TestClient(TestServer(make_app())) as client:
            origin=str(client.make_url('/')).rstrip('/')
            for t in ([],{},None,3):
                ws=await client.ws_connect('/ws',headers={'Origin':origin})
                await ws.send_json({'v':4,'t':t,'room':'a'*64})
                self.assertEqual((await ws.receive_json(timeout=2))['t'],'error')
                await ws.close()
            ws=await client.ws_connect('/ws',headers={'Origin':origin})
            await ws.send_json({'v':True,'t':'create','room':'a'*64})
            self.assertEqual((await ws.receive_json(timeout=2))['t'],'error')
            await ws.close()

    def test_untrusted_forwarded_header_ignored(self):
        from types import SimpleNamespace
        req=SimpleNamespace(remote='127.0.0.1',headers={'X-Forwarded-For':'198.51.100.1'})
        from server import ServerState
        self.assertEqual(client_address(req,ServerState(trusted_proxy_hops=0)),'127.0.0.1')
        req.headers['X-Forwarded-For']='not-an-ip'
        self.assertEqual(client_address(req,ServerState(trusted_proxy_hops=1)),'127.0.0.1')


if __name__=='__main__':unittest.main()
