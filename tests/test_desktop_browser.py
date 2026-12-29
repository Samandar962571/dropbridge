"""Native-proxy integration through real Chromium; fake OS clipboard only.
Tests local trusted pages joining a real protocol-v4 server and sending
encrypted relay text and files. No public endpoints or physical clipboard.
"""
import asyncio, threading, os, sys, time, subprocess, urllib.request, tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT))
from desktop.clipboard import Clipboard
from desktop.proxy import create_app,bind
from desktop.preferences import Preferences
from test_desktop import MemoryClipboard
PORT=18947;UPSTREAM=f"http://127.0.0.1:{PORT}"
class TestModes:
    # Mode decision/transport behavior is separately unit-tested. This fixture
    # deliberately uses one isolated local server for both UI selections.
    mode="online";preference="auto";address=None;reason="Online available · direct preferred"
    def info(self):return {"mode":self.mode,"preference":self.preference,"address":self.address,"reason":self.reason,"adapters":[{"name":"Example Wi-Fi","address":"192.168.1.3"}]}
    async def change_mode(self,mode,address):
        self.preference=mode;self.mode="online" if mode=="auto" else mode
        self.address=address;return UPSTREAM
class Proxies:
    def __init__(self):
        self.loop=asyncio.new_event_loop();self.ready=threading.Event()
        self.temp=tempfile.TemporaryDirectory();self.prefs=[Preferences(Path(self.temp.name)/str(i)) for i in range(2)];self.modes=[TestModes(),TestModes()]
        self.clipboards=[MemoryClipboard("old private clipboard text"),MemoryClipboard("original receiver clipboard")]
        self.thread=threading.Thread(target=self.run,daemon=True);self.thread.start()
        assert self.ready.wait(10)
    def run(self):
        asyncio.set_event_loop(self.loop)
        async def start():return [await bind(create_app(Clipboard(x),upstream=UPSTREAM,preferences=self.prefs[i],mode_control=self.modes[i])) for i,x in enumerate(self.clipboards)]
        self.apps=self.loop.run_until_complete(start());self.ready.set();self.loop.run_forever()
        for runner,url in self.apps:self.loop.run_until_complete(runner.cleanup())
        self.loop.close()
    def close(self):self.loop.call_soon_threadsafe(self.loop.stop);self.thread.join(10);self.temp.cleanup()
proc=subprocess.Popen([sys.executable,"server.py"],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=""),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
proxy=None
try:
    for _ in range(100):
        try:urllib.request.urlopen(UPSTREAM+"/health",timeout=.5);break
        except Exception:time.sleep(.1)
    else:raise RuntimeError("upstream unavailable")
    proxy=Proxies()
    with sync_playwright() as pw:
        b=pw.chromium.launch(executable_path=os.environ.get("DROPBRIDGE_CHROMIUM") or None,headless=True,args=["--no-sandbox","--disable-dev-shm-usage"])
        def page(url,label):
            c=b.new_context(viewport={"width":1280,"height":850},accept_downloads=True)
            c.add_init_script("""Object.defineProperty(window,'RTCPeerConnection',{value:undefined});
            // Simulate delayed native clipboard permission setup while the JS
            // polling interval runs; pending consent must not be reset.
            const originalFetch=window.fetch.bind(window);
            window.fetch=(url,options)=>{if(typeof url==='string'&&url.includes('/native/clipboard')&&options?.body){
              try{if(JSON.parse(options.body).action==='configure')return new Promise((resolve,reject)=>setTimeout(()=>originalFetch(url,options).then(resolve,reject),1300));}catch{}
            }return originalFetch(url,options);};""")
            page=c.new_page();page.goto(url);page.locator("#device").fill(label);return page
        h=page(proxy.apps[0][1],"Windows host");g=page(proxy.apps[1][1],"Windows guest")
        h.locator("#native-mode-controls").wait_for();h.locator("#native-mode-controls summary").click()
        assert h.locator("#native-mode-select").input_value()=="auto"
        h.locator("#device").fill("Windows host persisted");h.locator("#device").press("Tab")
        h.locator("#native-theme-select").select_option("dark")
        for _ in range(30):
            if Preferences(proxy.prefs[0].file.parent).theme=="dark":break
            h.wait_for_timeout(100)
        assert Preferences(proxy.prefs[0].file.parent).theme=="dark"
        h.reload();h.locator("#native-mode-controls").wait_for();h.locator("#native-mode-controls summary").click()
        assert h.locator("html").get_attribute("data-theme")=="dark"
        assert h.locator("#native-theme-select").input_value()=="dark"
        assert h.locator("#device").input_value()=="Windows host persisted"
        if os.environ.get("DROPBRIDGE_PREVIEW_DIR"):h.screenshot(path=str(Path(os.environ["DROPBRIDGE_PREVIEW_DIR"])/"desktop-dark.png"),full_page=True)
        h.locator("#theme-toggle").click()
        for _ in range(30):
            if Preferences(proxy.prefs[0].file.parent).theme=="light":break
            h.wait_for_timeout(100)
        assert Preferences(proxy.prefs[0].file.parent).theme=="light"
        h.locator("#native-mode-select").select_option("host")
        h.locator("#native-mode-apply").click()
        h.locator('meta[name="dropbridge-native-mode"][content="host"]').wait_for(state="attached");h.locator("#native-mode-controls").wait_for();h.locator("#native-mode-controls summary").click()
        assert h.locator("#native-mode-select").input_value()=="host"
        h.locator("#create").click();h.locator("#room").wait_for()
        assert h.locator("#qr").is_hidden()
        assert h.evaluate("""async()=>{const token=document.querySelector('meta[name="dropbridge-native-token"]').content;return (await fetch('/native/clipboard',{method:'POST',headers:{'Content-Type':'application/json','X-DropBridge-Native':token},body:JSON.stringify({action:'mode-set',mode:'online'})})).status}""")==409
        assert "phone browser" in h.locator("#invite-instructions").inner_text()
        h.locator("#leave").click();h.wait_for_timeout(300)
        h.locator("#native-mode-select").select_option("auto");h.locator("#native-mode-apply").click()
        h.locator('meta[name="dropbridge-native-mode"][content="online"]').wait_for(state="attached");h.locator("#native-mode-controls").wait_for();h.locator("#native-mode-controls summary").click()
        assert h.locator("#native-mode-select").input_value()=="auto"
        h.locator("#device").fill("Windows host")
        print("Native UI mode selector, offline phone explanation and persistent Light/Dark: PASS")
        h.locator("#create").click();h.locator("#room").wait_for();h.locator("#qr img").wait_for();h.locator("#copy-invite").click()
        for _ in range(40):
            if proxy.clipboards[0].value.startswith(UPSTREAM+"/#join="):break
            h.wait_for_timeout(100)
        invite=proxy.clipboards[0].value;assert invite.startswith(UPSTREAM+"/#join=")
        # Simulate phone camera QR link opening the same public invite endpoint
        # in a fresh mobile browser context (isolated local test server).
        mobile=b.new_context(viewport={"width":390,"height":844},is_mobile=True,has_touch=True,user_agent="Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
        mobile.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
        m=mobile.new_page();m.goto(invite);m.locator("#invite-banner").wait_for()
        assert m.locator("#code").input_value()==invite.split("#join=")[1]
        assert m.locator(".brand-icon").evaluate("(i)=>i.complete && i.naturalWidth>0")
        if os.environ.get("DROPBRIDGE_PREVIEW_DIR"):m.screenshot(path=str(Path(os.environ["DROPBRIDGE_PREVIEW_DIR"])/"mobile-join.png"),full_page=True)
        m.locator("#invite-join").click()
        h.locator("#requests").get_by_role("button",name="Approve").click();m.locator("#room").wait_for()
        # A room welcome is not yet an authenticated peer connection.
        h.get_by_text("Encrypted relay ready",exact=True).wait_for()
        m.get_by_text("Encrypted relay ready",exact=True).wait_for(state="attached")
        h.locator("#text").fill("QR phone pairing test");h.locator("#text").press("Enter")
        m.get_by_text("QR phone pairing test",exact=True).wait_for()
        # Both directions: automatic native source -> browser inbox; explicit
        # tagged browser clipboard -> consented automatic native clipboard.
        h.locator("#native-send").check();h.locator("#native-receive").check()
        h.locator("#native-status").get_by_text("Enabled",exact=False).wait_for()
        assert h.locator("#native-send").is_checked() and h.locator("#native-receive").is_checked()
        proxy.clipboards[0].copy("Windows clipboard to phone test")
        h.evaluate("window.DropBridgeClipboardWake()")
        m.get_by_text("Windows clipboard to phone test",exact=True).wait_for()
        row=m.locator("#transfers .transfer").filter(has_text="Windows clipboard to phone test")
        assert row.get_by_role("button",name="Copy",exact=True).is_visible()
        proxy.clipboards[0].copy("requirements")
        h.locator("#native-status").get_by_text("Skipped single word",exact=False).wait_for()
        assert not m.get_by_text("requirements",exact=True).count()
        h.locator("#native-words").check();h.locator("#native-status").get_by_text("Enabled",exact=False).wait_for()
        proxy.clipboards[0].copy("google");h.evaluate("window.DropBridgeClipboardWake()")
        m.get_by_text("google",exact=True).wait_for()
        h.locator("#native-words").uncheck();h.locator("#native-status").get_by_text("Enabled",exact=False).wait_for()
        m.locator("#tab-send").click()
        m.locator("#text").fill("Phone clipboard to Windows test");m.locator("#send-clipboard").click()
        h.get_by_text("Phone clipboard to Windows test",exact=True).wait_for()
        h.get_by_text("Copied to Windows clipboard ✓",exact=True).wait_for()
        assert proxy.clipboards[0].value=="Phone clipboard to Windows test"
        # Ordinary text remains a message, never an automatic clipboard edit.
        m.locator("#text").fill("Ordinary phone message");m.locator("#send-text").click()
        h.get_by_text("Ordinary phone message",exact=True).wait_for()
        assert proxy.clipboards[0].value=="Phone clipboard to Windows test"
        # Disable both before leaving; no automatic future sends.
        h.locator("#native-pause").click()
        print("Phone/Windows clipboard: delayed consent race, native wake, tagged manual send, ordinary text isolation: PASS")
        m.locator("#leave").click();m.locator("#setup").wait_for();mobile.close()
        h.locator("#peer-list").get_by_text("My phone",exact=True).wait_for(state="detached")
        print("QR invite opened by mobile browser, visible join banner, host approval and text: PASS")
        g.locator("#code").fill(invite);g.locator("#join").click()
        h.locator("#requests").get_by_role("button",name="Approve").click();g.locator("#room").wait_for()
        h.get_by_text("Encrypted relay ready",exact=True).wait_for();g.get_by_text("Encrypted relay ready",exact=True).wait_for()
        assert not h.locator("#native-send").is_checked() and not g.locator("#native-receive").is_checked()
        proxy.clipboards[0].copy("before opt in");h.wait_for_timeout(1400)
        assert not g.get_by_text("before opt in",exact=True).count()
        h.locator("#native-send").check();g.locator("#native-receive").check()
        h.locator("#native-status").get_by_text("Enabled",exact=False).wait_for()
        g.locator("#native-status").get_by_text("Enabled",exact=False).wait_for()
        proxy.clipboards[0].copy("https://example.com/hello")
        g.get_by_text("https://example.com/hello",exact=True).wait_for()
        g.get_by_text("Copied to Windows clipboard",exact=False).wait_for()
        assert proxy.clipboards[1].value=="https://example.com/hello"
        proxy.clipboards[0].copy("123456");h.wait_for_timeout(1600)
        assert proxy.clipboards[1].value=="https://example.com/hello"
        h.locator("#native-pause").click();proxy.clipboards[0].copy("after pause private text")
        h.wait_for_timeout(1600);assert not g.get_by_text("after pause private text",exact=True).count()
        # Normal manual sending remains unchanged and does not auto-copy.
        h.locator("#text").fill("manual normal text");h.locator("#text").press("Enter")
        g.get_by_text("manual normal text",exact=True).wait_for()
        assert proxy.clipboards[1].value=="https://example.com/hello"
        # Relay binary file exact through both local proxies.
        data=bytes(range(256))*4096
        h.locator("#files").set_input_files({"name":"test.bin","mimeType":"application/octet-stream","buffer":data})
        h.locator("#send-files").click()
        row=g.locator("#transfers .transfer").filter(has_text="test.bin");row.get_by_role("button",name="Accept once").click()
        a=row.get_by_text("Download file");a.wait_for(timeout=30000)
        with g.expect_download() as info:a.click()
        assert info.value.path().read_bytes()==data
        h.get_by_text("Delivered ✓",exact=False).first.wait_for()
        h.locator("#leave").click();g.locator("#setup").wait_for()
        print("Native proxy: public invite origin, consented clipboard sync, OTP skip, pause, manual text, exact 1 MiB relay, room leave: PASS")
        b.close()
finally:
    if proxy:proxy.close()
    proc.terminate();proc.wait()
