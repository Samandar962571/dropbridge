"""Windows launcher with a local trusted WebView2 UI and tray."""
import asyncio, argparse, sys, threading, pathlib, os
from desktop.clipboard import Clipboard
from desktop.proxy import create_app,bind,PROJECT_URL
from desktop.lan import preferred_adapters,select_recommended,lan_url,LAN_PORT
from desktop.identity import DeviceIdentity

class LocalService:
    def __init__(self,clipboard,mode="auto",address=None,identity=None):
        self.mode=mode;self.address=address;self.lan_runner=None;self.clipboard=clipboard;self.identity=identity;self.loop=asyncio.new_event_loop();self.ready=threading.Event();self.error=None
        self.reason="";self.preference=mode
        self.thread=threading.Thread(target=self._run,daemon=True,name="DropBridge loopback")
    def info(self):
        return {"mode":self.mode,"preference":self.preference,"address":self.address,"reason":self.reason,
                "adapters":[{"name":n,"address":a} for n,a in preferred_adapters()]}
    async def change_mode(self,mode,address=None):
        if mode not in ("auto","online","host","join"):raise ValueError("Invalid connection mode")
        preference=mode
        choices=preferred_adapters()
        reason="Manual connection selection"
        if mode=="auto":mode,address,reason=await select_recommended(PROJECT_URL,choices)
        if mode=="host":
            if not address and choices:address=choices[0][1]
            if address not in {a for _,a in choices}:raise ValueError("Choose an active private-network adapter.")
        elif mode=="join":lan_url(address)
        else:address=None
        if mode=="host" and not (self.lan_runner and self.address==address):
            os.environ["STUN_URL"]=""
            os.environ["DROPBRIDGE_LAN_MODE"]="1"
            os.environ["RELAY_BYTES_PER_MINUTE"]=str(8*1024*1024*60)
            os.environ["RELAY_GLOBAL_BYTES_PER_MINUTE"]=str(24*1024*1024*60)
            import server
            from aiohttp import web
            runner=web.AppRunner(server.make_app(),access_log=None)
            await runner.setup()
            try:await web.TCPSite(runner,address,LAN_PORT).start()
            except Exception:
                await runner.cleanup();raise
            if self.lan_runner:await self.lan_runner.cleanup()
            self.lan_runner=runner
        elif mode!="host" and self.lan_runner:
            await self.lan_runner.cleanup();self.lan_runner=None
        self.mode,self.address,self.reason,self.preference=mode,address,reason,preference
        return PROJECT_URL if mode=="online" else lan_url(address)
    def _run(self):
        asyncio.set_event_loop(self.loop)
        try:
            async def start():
                try:upstream=await self.change_mode(self.mode,self.address)
                except Exception:
                    # A busy/blocked LAN port never prevents opening the app.
                    upstream=await self.change_mode("online")
                    self.preference="auto";self.reason="LAN host unavailable · online selected; change mode to retry"
                return await bind(create_app(self.clipboard,identity=self.identity,upstream=upstream,mode_control=self))
            self.runner,self.url=self.loop.run_until_complete(start())
            self.ready.set();self.loop.run_forever()
            self.loop.run_until_complete(self.runner.cleanup())
            if self.lan_runner:self.loop.run_until_complete(self.lan_runner.cleanup())
        except Exception as e:self.error=e;self.ready.set()
        finally:self.loop.close()
    def start(self):
        self.thread.start()
        if not self.ready.wait(25) or self.error:raise RuntimeError("Local desktop service failed")
        return self.url
    def pause(self):self.loop.call_soon_threadsafe(self.clipboard.pause)
    def stop(self):
        if self.loop.is_running():self.loop.call_soon_threadsafe(self.loop.stop)
        self.thread.join(5)

def self_test(path):
    from desktop.clipboard import safe_auto_text
    from desktop.proxy import ROOT
    assert (ROOT/"index.html").is_file() and (ROOT/"app.js").is_file() and (ROOT/"dropbridge.ico").is_file()
    assert safe_auto_text("https://example.com/hello")
    assert not safe_auto_text("123456")
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        device=DeviceIdentity(d)
        assert DeviceIdentity(d).info()==device.info() # real DPAPI on Windows
        challenge={"room":"a"*64,"host":"b"*24,"guest":"c"*24,"nonce":"x"*22}
        assert device.check(device.pub,challenge,device.sign(challenge))["valid"]
    # Ensure packaged dependencies import on Windows.
    import pyperclip, webview, pystray, psutil, win32crypt
    from PIL import Image,ImageDraw
    pathlib.Path(path).write_text("DropBridge Windows V2 package self-test passed",encoding="utf-8")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--self-test",metavar="REPORT")
    a=parser.parse_args()
    if a.self_test:self_test(a.self_test);return
    if sys.platform!="win32":raise SystemExit("DropBridge V2 preview is a Windows desktop app.")
    import pyperclip, webview, pystray
    from PIL import Image, ImageDraw
    from ctypes import windll, c_void_p
    try:windll.shell32.SetCurrentProcessExplicitAppUserModelID("DropBridge.Desktop.V2")
    except Exception:pass
    windll.kernel32.CreateMutexW.restype=c_void_p
    mutex=windll.kernel32.CreateMutexW(None,False,"Local\\DropBridgeDesktopV2")
    if not mutex:raise RuntimeError("Unable to create instance lock")
    if windll.kernel32.GetLastError()==183:
        windll.user32.MessageBoxW(None,"DropBridge is already running. Open it from the system tray.","DropBridge",0x40)
        windll.kernel32.CloseHandle(c_void_p(mutex));return
    service=LocalService(Clipboard(pyperclip),identity=DeviceIdentity())
    tray_ready=threading.Event();quitting=threading.Event();view_loaded=threading.Event();icon=None
    try:
        url=service.start()
        webview.settings["OPEN_EXTERNAL_LINKS_IN_BROWSER"]=True
        webview.settings["ALLOW_DOWNLOADS"]=True
        window=webview.create_window("DropBridge",url,width=1280,height=850,min_size=(720,540))
        def show(*_):
            window.show();window.restore()
        def pause(*_):
            service.pause()
        def quit_app(*_):
            quitting.set();service.pause();window.destroy()
        def closing():
            if quitting.is_set() or not tray_ready.is_set():return True
            window.hide();return False
        window.events.closing+=closing
        def loaded():view_loaded.set()
        window.events.loaded+=loaded
        def clipboard_wake():
            # WebView2 can throttle timers while minimized or occluded.
            # Wake only the trusted bundled view while clipboard consent is
            # active; content never travels through injected JS or is logged.
            while not quitting.wait(1):
                if not view_loaded.is_set() or not (service.clipboard.send or service.clipboard.receive):continue
                try:window.evaluate_js("if (typeof window.DropBridgeClipboardWake === 'function') window.DropBridgeClipboardWake(); null;")
                except Exception:pass
        threading.Thread(target=clipboard_wake,daemon=True,name="DropBridge clipboard wake").start()
        from desktop.proxy import ROOT
        png=Image.open(ROOT/"dropbridge.png").convert("RGBA")
        icon=pystray.Icon("DropBridge",png,"DropBridge · right-click for controls",menu=pystray.Menu(
            pystray.MenuItem("Open DropBridge",show,default=True),
            pystray.MenuItem("Pause clipboard sync",pause),
            pystray.MenuItem("Quit DropBridge",quit_app)))
        def setup(i):i.visible=True;tray_ready.set()
        threading.Thread(target=lambda:icon.run(setup=setup),daemon=True).start()
        webview.start(gui="edgechromium",debug=False,private_mode=True,icon=str(ROOT/"dropbridge.ico"))
    except Exception:
        windll.user32.MessageBoxW(None,"DropBridge could not open. Make sure Microsoft Edge WebView2 Runtime is installed. If this persists, report the issue to the project.","DropBridge",0x10)
        raise
    finally:
        quitting.set()
        if icon:icon.stop()
        service.stop()
        windll.kernel32.CloseHandle(c_void_p(mutex))

if __name__=="__main__":main()
