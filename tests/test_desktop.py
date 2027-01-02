"""Portable tests of clipboard consent, filter/loop prevention, and proxy auth."""
import sys, asyncio, unittest, re
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from aiohttp import ClientSession
from desktop.clipboard import Clipboard,safe_auto_text
from desktop.proxy import create_app,bind
from desktop.identity import DeviceIdentity,verify
from desktop.lan import private_ipv4,lan_url,select_recommended,first_reachable
from desktop.preferences import Preferences
import tempfile
class MemoryClipboard:
    def __init__(self,text=""):self.value=text;self.reads=0;self.writes=0
    def paste(self):self.reads+=1;return self.value
    def copy(self,text):self.value=text;self.writes+=1

class TestProtector:
    # Test-only temporary directories; never used in packaged Windows client.
    def protect(self,data):return data[::-1]
    def unprotect(self,data):return data[::-1]
class Tests(unittest.TestCase):
    def test_theme_preferences(self):
        with tempfile.TemporaryDirectory() as path:
            self.assertEqual(Preferences(path).theme,"light")
            Preferences(path).set_name("My Laptop")
            Preferences(path).set_theme("dark")
            self.assertEqual(Preferences(path).name,"My Laptop")
            self.assertEqual(Preferences(path).theme,"dark")
            with self.assertRaises(ValueError):Preferences(path).set_theme("bad")
            Preferences(path).set_theme("light")
            self.assertEqual(Preferences(path).theme,"light")
            self.assertEqual(Preferences(path).pair_preferences(),{"remember":True,"shareIdentity":True,"autoApprove":True})
            Preferences(path).set_pair_preferences({"remember":False,"autoApprove":False})
            Preferences(path).set_name("My PC")
            Preferences(path).set_theme("dark")
            self.assertEqual(Preferences(path).pair_preferences(),{"remember":False,"shareIdentity":True,"autoApprove":False})
            with self.assertRaises(ValueError):Preferences(path).set_pair_preferences({"remember":"false"})
    def test_workspace_preferences_persist_and_validate(self):
        with tempfile.TemporaryDirectory() as path:
            p=Preferences(path)
            self.assertEqual(p.workspace_preferences(),{"mode":"normal","autoFiles":True,"autoSend":False,"autoTransfers":True,"lanFirst":True,"connectionChoice":"auto"})
            p.set_workspace_preferences({"mode":"clipboard","autoFiles":False,"autoSend":True,"autoTransfers":True,"lanFirst":True,"connectionChoice":"auto"})
            p.set_theme("dark")
            p.set_pair_preferences({"autoApprove":False})
            p=Preferences(path)
            self.assertEqual(p.workspace_preferences(),{"mode":"clipboard","autoFiles":False,"autoSend":True,"autoTransfers":True,"lanFirst":True,"connectionChoice":"auto"})
            self.assertEqual(p.theme,"dark")
            self.assertFalse(p.pair_preferences()["autoApprove"])
            for value in ({"mode":"other"},{"autoFiles":"true"},{"autoSend":1},{"autoSend":"true"},{}):
                with self.assertRaises(ValueError):p.set_workspace_preferences(value)
    def test_lan_address(self):
        self.assertTrue(private_ipv4("192.168.43.1"));self.assertTrue(private_ipv4("10.0.0.1"))
        for ip in ("8.8.8.8","localhost","127.0.0.1","192.168.1.1:90","http://192.168.0.1"):
            self.assertFalse(private_ipv4(ip))
        self.assertEqual(lan_url("172.16.0.1"),"http://172.16.0.1:8766")
    def test_device_challenge_and_persistence(self):
        with tempfile.TemporaryDirectory() as a,tempfile.TemporaryDirectory() as b:
            host=DeviceIdentity(a,TestProtector());guest=DeviceIdentity(b,TestProtector())
            challenge={"room":"a"*64,"host":"2"*24,"guest":"3"*24,"nonce":"x"*22}
            sig=guest.sign(challenge)
            self.assertTrue(verify(guest.pub,challenge,sig))
            self.assertFalse(verify(guest.pub,{**challenge,"nonce":"y"*22},sig))
            self.assertFalse(verify(host.pub,challenge,sig))
            short={**challenge,"pair":guest.pub};shortsig=guest.sign(short)
            self.assertTrue(verify(guest.pub,short,shortsig));self.assertFalse(verify(guest.pub,{**short,"pair":host.pub},shortsig))
            self.assertFalse(host.check(guest.pub,challenge,sig)["trusted"])
            fid=host.remember(guest.pub,challenge,sig,"Guest")
            host2=DeviceIdentity(a,TestProtector());guest2=DeviceIdentity(b,TestProtector())
            self.assertEqual(guest2.pub,guest.pub)
            self.assertTrue(host2.check(guest2.pub,challenge,sig)["trusted"])
            host2.revoke(fid)
            self.assertFalse(DeviceIdentity(a,TestProtector()).check(guest.pub,challenge,sig)["trusted"])

    def test_remembered_pairs_dpapi_and_revoke(self):
        with tempfile.TemporaryDirectory() as a,tempfile.TemporaryDirectory() as b:
            host=DeviceIdentity(a,TestProtector());guest=DeviceIdentity(b,TestProtector())
            challenge={"room":"a"*64,"host":"2"*24,"guest":"3"*24,"nonce":"x"*22,"pair":guest.pub}
            sig=guest.sign(challenge);handle="0123456789abcdef"*4
            for role in ("guest","host"):
                rec=host.remember_pair(guest.pub,challenge,sig,"Phone",handle,role,"https://dropbridge-6oq8.onrender.com")
                self.assertEqual(rec["role"],role)
            with self.assertRaises(ValueError):
                host.remember_pair(guest.pub,challenge,sig,"Phone",handle,"guest","https://evil.example")
            with self.assertRaises(ValueError):
                host.remember_pair(guest.pub,{**challenge,"nonce":"y"*22},sig,"Phone",handle,"guest")
            loaded=DeviceIdentity(a,TestProtector())
            self.assertEqual(len(loaded.list_pairs()),2)
            self.assertNotIn(handle.encode(),loaded.pairfile.read_bytes())
            loaded.revoke(rec["id"])
            self.assertEqual(DeviceIdentity(a,TestProtector()).list_pairs(),[])
    def test_default_off_and_baseline(self):
        b=MemoryClipboard("old clipboard text");c=Clipboard(b)
        self.assertIsNone(c.poll()["text"]);self.assertEqual(b.reads,0)
        self.assertFalse(c.write_auto("new text"));self.assertEqual(b.writes,0)
        c.configure(True,True);self.assertIsNone(c.poll()["text"])
        b.copy("new ordinary text");self.assertEqual(c.poll()["text"],"new ordinary text")
        self.assertIsNone(c.poll()["text"])
        b.copy("123456");self.assertTrue(c.poll()["skipped"])
        self.assertTrue(c.write_auto("remote ordinary text"));self.assertIsNone(c.poll()["text"])
        c.pause();b.copy("private after pause");self.assertIsNone(c.poll()["text"])
        self.assertFalse(c.write_auto("remote text"))
    def test_single_words_are_explicitly_opt_in(self):
        self.assertFalse(safe_auto_text("requirements"))
        self.assertTrue(safe_auto_text("requirements",True))
        for value in ("123456","PJEX8X","password","x"*36,"-----BEGIN PRIVATE KEY-----"):
            self.assertFalse(safe_auto_text(value,True),value)
        backend=MemoryClipboard("old text");clipboard=Clipboard(backend)
        clipboard.configure(True,True)
        backend.copy("requirements");self.assertTrue(clipboard.poll()["skipped"])
        clipboard.configure(True,True,True)
        backend.copy("google");self.assertEqual(clipboard.poll()["text"],"google")
        self.assertTrue(clipboard.write_auto("requirements"));self.assertIsNone(clipboard.poll()["text"])
        clipboard.pause();clipboard.configure(True,True)
        backend.copy("google");self.assertTrue(clipboard.poll()["skipped"])
    def test_sensitive(self):
        for x in ("123456","my password is abc","-----BEGIN PRIVATE KEY-----","https://example.com/?token=123","https://example.com/#join=abc","https://user:pw@example.com","longopaque1234567890123456789012345","singleword",""):
            self.assertFalse(safe_auto_text(x),x)
        for x in ("https://example.com/hello","hello my friend","https://example.com/?page=2"):self.assertTrue(safe_auto_text(x),x)

class ProxyTests(unittest.IsolatedAsyncioTestCase):
    async def test_parallel_reachability(self):
        cancelled=asyncio.Event()
        async def slow():
            try:await asyncio.sleep(10)
            finally:cancelled.set()
        async def fast():
            await asyncio.sleep(.02)
            return True
        self.assertTrue(await asyncio.wait_for(first_reachable(slow,fast),.5))
        self.assertTrue(cancelled.is_set())
        async def no():return False
        async def fail():raise OSError()
        self.assertFalse(await first_reachable(no,fail))
    async def test_recommendation(self):
        async def yes():return True
        async def no():return False
        async def failed():raise OSError("offline")
        choices=[("Wi-Fi","192.168.1.4"),("Ethernet","10.1.1.4")]
        self.assertEqual((await select_recommended("https://example.test",choices,yes))[:2],("host","192.168.1.4"))
        self.assertEqual((await select_recommended("https://example.test",choices,no))[:2],("host","192.168.1.4"))
        self.assertEqual((await select_recommended("https://example.test",choices,failed))[:2],("host","192.168.1.4"))
        self.assertEqual((await select_recommended("https://example.test",[],failed))[:2],("online",None))

    async def test_mode_switch(self):
        class Modes:
            mode="online";preference="auto"
            def info(self):return {"mode":self.mode,"preference":self.preference,"adapters":[]}
            async def change_mode(self,mode,address):
                if mode!="join":raise ValueError("Invalid mode")
                self.mode=mode;self.preference=mode;return lan_url(address)
        modes=Modes()
        runner,url=await bind(create_app(Clipboard(MemoryClipboard()),mode_control=modes))
        try:
            async with ClientSession() as s:
                async with s.get(url) as r:
                    body=await r.text()
                    token=re.search('name="dropbridge-native-token" content="([^"]+)"',body).group(1)
                    self.assertIn('name="dropbridge-native-mode" content="online"',body)
                async with s.post(url+"/native/clipboard",json={"action":"mode-set","mode":"join","address":"192.168.1.9"}) as r:self.assertEqual(r.status,403)
                hdr={"X-DropBridge-Native":token}
                async with s.post(url+"/native/clipboard",headers=hdr,json={"action":"mode-set","mode":"join","address":"8.8.8.8"}) as r:self.assertEqual(r.status,400)
                async with s.post(url+"/native/clipboard",headers=hdr,json={"action":"mode-set","mode":"join","address":"192.168.1.9"}) as r:self.assertEqual(r.status,200)
                async with s.get(url) as r:
                    body=await r.text()
                    self.assertIn('name="dropbridge-native-mode" content="join"',body)
                    self.assertIn('content="http://192.168.1.9:8766"',body)
        finally:await runner.cleanup()

    async def test_authenticated_pair_store_proxy(self):
        with tempfile.TemporaryDirectory() as a,tempfile.TemporaryDirectory() as b:
            host=DeviceIdentity(a,TestProtector());guest=DeviceIdentity(b,TestProtector())
            runner,url=await bind(create_app(Clipboard(MemoryClipboard()),identity=host))
            try:
                async with ClientSession() as s:
                    async with s.get(url) as r:
                        token=re.search('name="dropbridge-native-token" content="([^"]+)"',await r.text()).group(1)
                    headers={"X-DropBridge-Native":token}
                    challenge={"room":"a"*64,"host":"2"*24,"guest":"3"*24,"nonce":"x"*22,"pair":guest.pub}
                    data={"action":"device-pair-remember","pub":guest.pub,"challenge":challenge,
                          "signature":guest.sign(challenge),"name":"Phone","handle":"0123456789abcdef"*4,
                          "role":"host","base":"https://dropbridge-6oq8.onrender.com"}
                    async with s.post(url+"/native/clipboard",json=data) as r:self.assertEqual(r.status,403)
                    async with s.post(url+"/native/clipboard",headers={**headers,"Origin":"https://attacker.test"},json=data) as r:self.assertEqual(r.status,403)
                    async with s.post(url+"/native/clipboard",headers=headers,json=data) as r:
                        self.assertEqual(r.status,200);pair=await r.json();self.assertEqual(pair["role"],"host")
                    async with s.post(url+"/native/clipboard",headers=headers,json={"action":"device-pairs"}) as r:
                        self.assertEqual((await r.json())["pairs"],[pair])
                    async with s.post(url+"/native/clipboard",headers=headers,json={"action":"device-pair-forget","id":pair["id"]}) as r:
                        self.assertEqual((await r.json())["pairs"],[])
                    self.assertEqual(host.list(),[])
            finally:await runner.cleanup()
    async def test_auth_and_clipboard(self):
        b=MemoryClipboard("old text");app=create_app(Clipboard(b),upstream="http://127.0.0.1:12345")
        runner,url=await bind(app)
        try:
            async with ClientSession() as s:
                async with s.get(url) as r:
                    self.assertEqual(r.status,200);body=await r.text()
                    token=re.search('name="dropbridge-native-token" content="([^"]+)"',body).group(1)
                    from desktop.updates import current_version
                    self.assertIn("Windows V"+current_version(),body)
                async with s.get(url,headers={"Host":"attacker.test"}) as r:self.assertEqual(r.status,403)
                async with s.post(url+"/native/clipboard",json={"action":"paste"}) as r:self.assertEqual(r.status,403)
                headers={"X-DropBridge-Native":token}
                async with s.post(url+"/native/clipboard",headers={**headers,"Origin":"https://evil.test"},json={"action":"paste"}) as r:self.assertEqual(r.status,403)
                async with s.post(url+"/native/clipboard",headers=headers,json={"action":"poll"}) as r:self.assertIsNone((await r.json())["text"])
                self.assertEqual(b.reads,0)
                async with s.post(url+"/native/clipboard",headers=headers,json={"action":"configure","send":True,"receive":True}) as r:self.assertEqual(r.status,200)
                b.copy("new ordinary text")
                async with s.post(url+"/native/clipboard",headers=headers,json={"action":"poll"}) as r:self.assertEqual((await r.json())["text"],"new ordinary text")
                async with s.post(url+"/native/clipboard",headers=headers,json={"action":"receive","text":"654321"}) as r:self.assertFalse((await r.json())["copied"])
                async with s.post(url+"/native/clipboard",headers=headers,json={"action":"pause"}) as r:self.assertEqual(await r.json(),{"send":False,"receive":False})
        finally:await runner.cleanup()
if __name__=="__main__":unittest.main()
