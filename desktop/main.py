"""Windows launcher with a local trusted WebView2 UI and tray."""
import asyncio, argparse, sys, threading, pathlib, os
from desktop.clipboard import Clipboard
from desktop.proxy import create_app,bind,PROJECT_URL
from desktop.lan import preferred_adapters,auto_candidates,select_recommended,lan_url,LAN_PORT
from desktop.identity import DeviceIdentity
from desktop.external_share import PendingShares, WindowsShareListener, handoff_windows

class LocalService:
    def __init__(self,clipboard,mode="auto",address=None,identity=None,external_shares=None):
        self.mode=mode;self.address=address;self.lan_runner=None;self.nearby_broker=None;self.clipboard=clipboard;self.identity=identity;self.loop=asyncio.new_event_loop();self.ready=threading.Event();self.error=None
        self.reason="";self.preference=mode;self.external_shares=external_shares
        self.thread=threading.Thread(target=self._run,daemon=True,name="DropBridge loopback")
    def info(self):
        return {"mode":self.mode,"preference":self.preference,"address":self.address,"reason":self.reason,
                "adapters":[{"name":n,"address":a} for n,a in preferred_adapters()]}
    def nearby_visible(self, visible, room=None):
        if self.nearby_broker is None:
            if visible:raise ValueError("Choose Host on LAN first")
            return False
        return self.nearby_broker.set_visible(visible,room)
    def request_update_exit(self):
        if not hasattr(self,"update_exit"):raise RuntimeError("Restart unavailable")
        threading.Timer(1.0,self.update_exit).start()

    async def prepare_online_room(self):
        preference=self.preference
        await self.change_mode("online")
        self.preference=preference
        return self.info()

    async def prepare_auto_room(self):
        # Start a LAN listener only after an explicit Create action. Keep the
        # user's Auto preference, and fall back to online if binding fails.
        if self.mode=="join":
            # Create must not create a room on a previously joined remote LAN host.
            await self.change_mode("online")
            self.preference="auto"
        self.preference="auto"
        choices=auto_candidates(preferred_adapters())
        if self.mode == "host" and self.address in {address for _,address in choices}:
            return self.info()
        if self.mode == "host":
            await self.change_mode("online")
            self.preference="auto"
        for _,address in choices:
            try:
                await self.change_mode("host",address)
                self.preference="auto"
                self.reason="Auto · private LAN room ready"
                return self.info()
            except (OSError, ValueError, RuntimeError):
                continue
        await self.change_mode("online")
        self.preference="auto"
        self.reason="Auto · online fallback (no usable LAN host)"
        return self.info()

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
            import server
            from aiohttp import web
            from desktop.nearby import NearbyBroker
            state=server.ServerState(lan_mode=True,stun_url="",relay_bytes_per_minute=32*1024*1024*60,
                                     relay_global_bytes_per_minute=64*1024*1024*60,trusted_proxy_hops=0)
            broker=NearbyBroker(address,state.rooms.get)
            runner=web.AppRunner(server.make_app(nearby_broker=broker,state=state),access_log=None)
            await runner.setup()
            try:await web.TCPSite(runner,address,LAN_PORT).start()
            except Exception:
                await runner.cleanup();raise
            if self.nearby_broker:self.nearby_broker.close()
            if self.lan_runner:await self.lan_runner.cleanup()
            self.lan_runner=runner
            self.nearby_broker=broker
            await broker.start()
        elif mode!="host" and self.lan_runner:
            if self.nearby_broker:self.nearby_broker.close();self.nearby_broker=None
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
                return await bind(create_app(self.clipboard,identity=self.identity,upstream=upstream,mode_control=self,external_shares=self.external_shares))
            self.runner,self.url=self.loop.run_until_complete(start())
            self.ready.set();self.loop.run_forever()
            self.loop.run_until_complete(self.runner.cleanup())
            if self.nearby_broker:self.nearby_broker.close()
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

def self_test(path, stage=lambda message: None):
    stage("Check bundled web assets")
    from desktop.clipboard import safe_auto_text
    from desktop.proxy import ROOT
    assert (ROOT/"index.html").is_file() and (ROOT/"app.js").is_file() and (ROOT/"dropbridge.ico").is_file()
    assert safe_auto_text("https://example.com/hello")
    assert not safe_auto_text("123456")
    import tempfile, io, zipfile
    stage("Check Windows device identity and DPAPI")
    with tempfile.TemporaryDirectory() as d:
        device=DeviceIdentity(d)
        assert DeviceIdentity(d).info()==device.info() # real DPAPI on Windows
        challenge={"room":"a"*64,"host":"b"*24,"guest":"c"*24,"nonce":"x"*22}
        assert device.check(device.pub,challenge,device.sign(challenge))["valid"]
    stage("Import packaged Windows dependencies")
    # Ensure packaged dependencies import on Windows.
    import pyperclip, webview, pystray, psutil, win32crypt, win32pipe, win32file, win32security, win32api, pywintypes
    from PIL import Image,ImageDraw
    # Exercise the real packaged Win32 API, including the same-user IPC
    # route used when a second Explorer action reaches the tray instance.
    stage("Start local Explorer sharing pipe")
    with tempfile.TemporaryDirectory() as d:
        sample=pathlib.Path(d)/"selected file.txt";sample.write_bytes(b"dropbridge")
        shares=PendingShares(diagnostics=True);wakeup=threading.Event()
        ipc=WindowsShareListener(shares,wakeup.set)
        try:
            ipc.start()
            stage("Test file handoff over Windows pipe")
            result=handoff_windows([str(sample)])
            assert result=={"accepted":1,"rejected":0} and wakeup.wait(2)
            listed=shares.list()["files"]
            assert len(listed)==1 and listed[0]["name"]==sample.name
            assert shares.read_range(listed[0]["id"],0,9)==(b"dropbridge",10)
            folder=pathlib.Path(d)/"selected folder";folder.mkdir()
            (folder/"nested").mkdir();(folder/"nested"/"test.txt").write_bytes(b"folder content")
            wakeup.clear()
            stage("Test folder handoff over Windows pipe")
            result=handoff_windows([str(folder)])
            if result!={"accepted":1,"rejected":0}:
                raise AssertionError(f"Folder handoff rejected: {result}; reason={shares.last_rejection or 'unavailable'}")
            if not wakeup.wait(2):
                raise AssertionError("Folder handoff notification missing")
            item=next(e for e in shares.list()["files"] if e["name"]=="selected folder.zip")
            payload=shares.read_range(item["id"],0,item["size"]-1)[0]
            with zipfile.ZipFile(io.BytesIO(payload)) as zipped:
                assert zipped.testzip() is None
                assert zipped.read("selected folder/nested/test.txt")==b"folder content"
        finally:
            stage("Stop local Explorer sharing pipe")
            ipc.stop();shares.close()
    stage("All checks passed")
    pathlib.Path(path).write_text("DropBridge Windows V2 package and share IPC self-test passed",encoding="utf-8")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--self-test",metavar="REPORT")
    parser.add_argument("--share",action="store_true",help="Share files or folders explicitly selected in Explorer")
    parser.add_argument("files",nargs="*")
    a=parser.parse_args()
    if a.files and not a.share:parser.error("File launches require --share -- followed by paths")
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
        try:
            if a.share:
                result=handoff_windows(a.files)
                if result["rejected"]:
                    windll.user32.MessageBoxW(None,"Some selections were unavailable or exceeded DropBridge's limits. Review available files in the app.","DropBridge",0x30)
            else:
                windll.user32.MessageBoxW(None,"DropBridge is already running. Open it from the system tray.","DropBridge",0x40)
        except OSError:
            windll.user32.MessageBoxW(None,"Could not queue files in the running DropBridge. Quit the older tray app, open this version, then retry Share.","DropBridge",0x30)
        finally:windll.kernel32.CloseHandle(c_void_p(mutex))
        return
    shares=PendingShares()
    if a.share:shares.enqueue(a.files)
    from desktop.preferences import Preferences
    identity=DeviceIdentity()
    choice=Preferences(identity.directory).workspace_preferences()["connectionChoice"]
    # Restore the preference without starting a LAN host or joining a peer.
    # Host/join is performed only after an explicit user action.
    service=LocalService(Clipboard(pyperclip),mode="auto" if choice=="auto" else "online",
                         identity=identity,external_shares=shares)
    tray_ready=threading.Event();quitting=threading.Event();view_loaded=threading.Event();share_wakeup=threading.Event();icon=None
    listener=WindowsShareListener(shares,share_wakeup.set)
    try:
        # Start immediately, even while the backend/GUI is starting, so
        # multiple Explorer launches queue in this same application instance.
        try:listener.start()
        except OSError:windll.user32.MessageBoxW(None,"Explorer handoff is unavailable. Files selected on initial launch still work; use the app's file picker.","DropBridge",0x30)
        url=service.start()
        webview.settings["OPEN_EXTERNAL_LINKS_IN_BROWSER"]=True
        webview.settings["ALLOW_DOWNLOADS"]=True
        window=webview.create_window("DropBridge",url,width=1280,height=850,min_size=(720,540))
        def pick_save_destination(kind,name):
            dialog=webview.FOLDER_DIALOG if kind=="folder" else webview.SAVE_DIALOG
            result=window.create_file_dialog(dialog,save_filename=name if kind=="save" else "")
            if isinstance(result,(tuple,list)):return result[0] if result else None
            return result or None
        if getattr(service,"saves",None):service.saves.dialog=pick_save_destination
        def show(*_):
            window.show();window.restore()
        def pause(*_):
            service.pause()
        def quit_app(*_):
            quitting.set();service.pause();window.destroy()
        def closing():
            if quitting.is_set() or not tray_ready.is_set():return True
            window.hide();return False
        def exit_for_update():
            quitting.set()
            try:window.destroy()
            except Exception:pass
        service.update_exit=exit_for_update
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
        def external_share_wake():
            ticks=0
            while not quitting.wait(.2):
                ticks+=1
                if ticks%300==0:shares.expire()
                if not share_wakeup.is_set() or not view_loaded.is_set():continue
                share_wakeup.clear()
                try:
                    window.show();window.restore()
                    window.evaluate_js("if (typeof window.DropBridgeExternalShareWake === 'function') window.DropBridgeExternalShareWake(); null;")
                except Exception:pass
        threading.Thread(target=external_share_wake,daemon=True,name="DropBridge external share wake").start()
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
        listener.stop()
        shares.close()
        if icon:icon.stop()
        service.stop()
        windll.kernel32.CloseHandle(c_void_p(mutex))

if __name__=="__main__":main()
