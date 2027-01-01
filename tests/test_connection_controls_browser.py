"""Connection picker, next-room deferral and local history UI smoke tests."""
import asyncio, os, sys, subprocess, threading, tempfile, time, urllib.request
from pathlib import Path
from types import SimpleNamespace
from playwright.sync_api import sync_playwright, expect
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT))
from desktop.proxy import create_app,bind
from desktop.clipboard import Clipboard
from desktop.identity import DeviceIdentity
from test_desktop import MemoryClipboard,TestProtector
import desktop.proxy as proxy_module
PORT=18970;URL=f'http://127.0.0.1:{PORT}'
proxy_module.PROJECT_URL=URL
proxy_module.lan_url=lambda address:URL
class Modes:
    def __init__(self):self.mode='online';self.preference='auto';self.address=None;self.calls=[]
    def info(self):return dict(mode=self.mode,preference=self.preference,address=self.address,reason='Test network',adapters=[dict(name='Wi-Fi',address='192.168.1.3')])
    async def change_mode(self,mode,address):
        self.calls.append(mode);self.preference=mode;self.mode='online' if mode=='auto' else mode
        self.address=address;return URL
    async def prepare_auto_room(self):await self.change_mode('auto',None);return self.info()
    async def prepare_online_room(self):await self.change_mode('online',None);return self.info()
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=''),stdout=subprocess.DEVNULL)
loop=asyncio.new_event_loop();ready=threading.Event();modes=Modes();tmp=tempfile.TemporaryDirectory()
def serve():
    asyncio.set_event_loop(loop)
    async def start():
        identity=DeviceIdentity(Path(tmp.name),TestProtector())
        app=create_app(Clipboard(MemoryClipboard('')),upstream=URL,identity=identity,mode_control=modes)
        app  # the real Windows host supplies its OS save picker
        modes.saves.dialog=lambda *args:None
        return await bind(app)
    global runner,native_url
    runner,native_url=loop.run_until_complete(start());ready.set();loop.run_forever()
    loop.run_until_complete(runner.cleanup());loop.close()
thread=None
try:
    for _ in range(100):
        try:urllib.request.urlopen(URL+'/health',timeout=.5);break
        except Exception:time.sleep(.1)
    else:raise RuntimeError('Server unavailable')
    thread=threading.Thread(target=serve,daemon=True);thread.start();assert ready.wait(10)
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,args=['--no-sandbox'])
        web=browser.new_page();web.goto(URL)
        expect(web.locator('#connection-choice')).to_have_value('auto')
        web.locator('#lan-apply').click();expect(web.locator('#connection-choice')).to_have_value('lan')
        web.locator('#lan-apply').click();expect(web.locator('#connection-choice')).to_have_value('auto')
        web.locator('#connection-choice').select_option('online');web.reload()
        expect(web.locator('#connection-choice')).to_have_value('online')
        native=browser.new_page();native.goto(native_url)
        expect(native.locator('#connection-choice')).to_have_value('auto')
        native.locator('#lan-apply').click()
        expect(native.locator('#connection-choice')).to_have_value('host',timeout=15000)
        assert modes.preference=='host'
        native.locator('#create').click();native.locator('#room').wait_for(timeout=15000)
        count=len(modes.calls)
        native.locator('#lan-apply').click()
        expect(native.locator('#connection-choice')).to_have_value('auto')
        assert len(modes.calls)==count, 'Active room must not be switched'
        native.locator('#leave').click()
        native.locator('meta[name="dropbridge-native-mode"][content="online"]').wait_for(state='attached',timeout=20000)
        expect(native.locator('#connection-choice')).to_have_value('auto',timeout=20000)
        native.locator('#create').click();native.locator('#room').wait_for(timeout=15000)
        native.locator('#device-history-open').click()
        expect(native.locator('#device-history-dialog')).to_be_visible()
        expect(native.locator('#device-history-list')).to_contain_text('No verified connections')
        native.locator('#device-history-close').click()
        browser.close()
    print('PASS: web/native connection selection, persistence, LAN toggle, deferred switch, history dialog')
finally:
    if thread and thread.is_alive():loop.call_soon_threadsafe(loop.stop);thread.join(10)
    proc.terminate();proc.wait();tmp.cleanup()
