import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import tempfile,unittest
from pathlib import Path
from desktop.save_locations import SaveLocations,safe_name
from desktop.preferences import Preferences
from desktop.lan import select_recommended

class SaveTests(unittest.TestCase):
    def test_names(self):
        self.assertEqual(safe_name('CON.txt'),'_CON.txt')
        self.assertNotIn('/',safe_name('../a'))
    def test_custom_no_overwrite_and_abort(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);folder=root/'received';folder.mkdir()
            s=SaveLocations(root);s.dialog=lambda kind,name:str(folder)
            s.choose_folder();self.assertEqual(SaveLocations(root).mode,'custom')
            a=s.begin('a.txt',3);s.write(a,b'abc');s.end(a,True)
            b=s.begin('a.txt',1);s.write(b,b'x');s.end(b,True)
            self.assertEqual((folder/'a.txt').read_bytes(),b'abc')
            self.assertEqual((folder/'a (1).txt').read_bytes(),b'x')
            c=s.begin('cancel.txt',5);s.write(c,b'12');s.end(c,False)
            self.assertFalse((folder/'cancel.txt').exists())
    def test_ask_preserves_existing_on_failure(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'keep.txt';p.write_bytes(b'old')
            s=SaveLocations(d);s.dialog=lambda kind,name:str(p)
            t=s.begin('keep.txt',3);s.write(t,b'x')
            with self.assertRaises(ValueError):s.end(t,True)
            self.assertEqual(p.read_bytes(),b'old')
    def test_preference_persists(self):
        with tempfile.TemporaryDirectory() as d:
            p=Preferences(d);p.set_workspace_preferences({'lanFirst':False,'autoTransfers':False})
            q=Preferences(d);self.assertFalse(q.workspace['lanFirst']);self.assertFalse(q.workspace['autoTransfers'])
            with self.assertRaises(ValueError):q.set_workspace_preferences({'lanFirst':'yes'})

class LanTests(unittest.IsolatedAsyncioTestCase):
    async def test_lan_first_no_network_probe(self):
        async def fail():raise AssertionError('should not probe online')
        self.assertEqual((await select_recommended('https://example.test',[('VPN','10.1.1.2'),('Wi-Fi','192.168.1.4')],fail))[:2],('host','192.168.1.4'))
        self.assertEqual((await select_recommended('https://example.test',[],fail))[:2],('online',None))


class ProxyV3Tests(unittest.IsolatedAsyncioTestCase):
    async def test_auto_and_online_change_proxy_upstream(self):
        from types import SimpleNamespace
        from aiohttp import ClientSession
        from desktop.proxy import create_app,bind
        class Modes:
            mode='online'
            async def prepare_auto_room(self):
                self.mode='host'
                return {'mode':'host','address':'192.168.1.8'}
            async def prepare_online_room(self):
                self.mode='online'
                return {'mode':'online','address':None}
        class Clipboard:
            def pause(self):pass
        with tempfile.TemporaryDirectory() as d:
            modes=Modes()
            app=create_app(Clipboard(),identity=SimpleNamespace(directory=Path(d)),mode_control=modes)
            runner,url=await bind(app)
            try:
                import re
                async with ClientSession() as client:
                    async with client.get(url) as r: token=re.search(r'name="dropbridge-native-token" content="([^"]+)"',await r.text()).group(1)
                    headers={'X-DropBridge-Native':token}
                    async with client.post(url+'/native/clipboard',headers=headers,json={'action':'auto-room'}) as r:self.assertEqual(r.status,200)
                    async with client.get(url) as r:self.assertIn('content="http://192.168.1.8:8766"',await r.text())
                    async with client.post(url+'/native/clipboard',headers=headers,json={'action':'online-room'}) as r:self.assertEqual(r.status,200)
                    async with client.get(url) as r:self.assertIn('content="https://dropbridge-6oq8.onrender.com"',await r.text())
                    modes.saves.dialog=lambda kind,name:str(Path(d)/name)
                    async with client.post(url+'/native/clipboard',headers=headers,json={'action':'save-location-begin','name':'x.txt','size':3}) as r:
                        self.assertEqual(r.status,200);save_id=(await r.json())['token']
                    async with client.post(url+'/native/save-chunk/'+save_id,headers=headers,data=b'abc') as r:self.assertEqual(r.status,200)
                    async with client.post(url+'/native/clipboard',headers=headers,json={'action':'save-location-end','token':save_id}) as r:self.assertEqual(r.status,200)
                    self.assertEqual((Path(d)/'x.txt').read_bytes(),b'abc')
            finally:await runner.cleanup()

if __name__=='__main__':unittest.main()
