"""Browser/native-host remembered-device integration, isolated loopback."""
from ui_helpers import open_join,join_room,mock_save_dialog
import asyncio, os, sys, subprocess, time, threading, tempfile, urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT))
from desktop.clipboard import Clipboard
from desktop.proxy import create_app,bind
from desktop.identity import DeviceIdentity
from test_desktop import MemoryClipboard,TestProtector
PORT=18948;UPSTREAM=f"http://127.0.0.1:{PORT}"
proc=subprocess.Popen([sys.executable,"server.py"],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL="",DROPBRIDGE_LAN_MODE="1",RELAY_BYTES_PER_MINUTE=str(8*1024*1024*60),RELAY_GLOBAL_BYTES_PER_MINUTE=str(24*1024*1024*60)),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
loop=asyncio.new_event_loop();ready=threading.Event();store={};tmp=tempfile.TemporaryDirectory()
identity=DeviceIdentity(Path(tmp.name)/"host",TestProtector());native_guest=DeviceIdentity(Path(tmp.name)/"guest",TestProtector());clip=MemoryClipboard()
def serve():
    asyncio.set_event_loop(loop)
    async def start():
        return [await bind(create_app(Clipboard(clip),identity=identity,upstream=UPSTREAM)),
                await bind(create_app(Clipboard(MemoryClipboard()),identity=native_guest,upstream=UPSTREAM))]
    store["apps"]=loop.run_until_complete(start());store["url"]=store["apps"][0][1];ready.set()
    loop.run_forever()
    for runner,url in store["apps"]:loop.run_until_complete(runner.cleanup())
    loop.close()
thread=None
try:
 for _ in range(100):
    try:urllib.request.urlopen(UPSTREAM+"/health",timeout=.5);break
    except Exception:time.sleep(.1)
 else:raise RuntimeError("upstream unavailable")
 import json
 config=json.load(urllib.request.urlopen(UPSTREAM+"/config"));assert config["stun"]=="" and config["relayFileLimit"]==1024*1024*1024
 thread=threading.Thread(target=serve,daemon=True);thread.start();assert ready.wait(10)
 with sync_playwright() as pw:
    b=pw.chromium.launch(executable_path=os.environ.get("DROPBRIDGE_CHROMIUM") or None,headless=True,args=["--no-sandbox","--disable-dev-shm-usage"])
    def context():
        c=b.new_context(viewport={"width":1280,"height":850},accept_downloads=True);mock_save_dialog(c);c.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})");return c
    h=context().new_page();h.goto(store["url"]);h.locator("#device").fill("Native host")
    h.locator("#create").click();h.locator("#copy-invite").click()
    for _ in range(40):
       if clip.value.startswith(UPSTREAM+"/#join="):break
       h.wait_for_timeout(100)
    invite=clip.value;assert invite.startswith(UPSTREAM+"/#join=")
    c=context();g=c.new_page()
    def request(page,remember=True):
       page.goto(UPSTREAM);page.locator("#device").fill("Guest")
       if remember:page.locator("#remember-join").check()
       open_join(page);page.locator('#code').fill(invite);join_room(page)
    request(g)
    h.get_by_text("Verified device ID",exact=False).wait_for(timeout=20000)
    assert not g.locator("#room").is_visible()
    h.get_by_role("button",name="Approve & remember").click();g.locator("#room").wait_for()
    h.locator("#native-room-trust > summary").click()
    h.locator("#native-trust-room").get_by_role("button",name="Forget").first.wait_for()
    h.get_by_text("Remembered device · auto-accept on",exact=True).wait_for()
    # Guest explicitly opted in on joining and host explicitly remembered it.
    # Mutual signed proof plus the encrypted grant creates the host pair.
    g.get_by_text("Remembered device · auto-accept on",exact=True).wait_for()
    h.locator("#files").set_input_files({"name":"host-auto.bin","mimeType":"application/octet-stream","buffer":b"host verified"})
    h.locator("#send-files").click()
    host_auto=g.locator("#transfers .transfer").filter(has_text="host-auto.bin")
    host_auto.get_by_text("Download file").wait_for()
    with g.expect_download() as got:host_auto.get_by_text("Download file").click()
    assert got.value.path().read_bytes()==b"host verified"
    # File acceptance follows fresh persistent proof bound to the actual
    # encrypted peer, not a displayed name or a mere room invitation.
    g.locator("#send-files").wait_for(state="attached")
    g.locator("#files").set_input_files({"name":"remembered-auto.bin","mimeType":"application/octet-stream","buffer":b"verified auto accept"})
    g.locator("#send-files").click()
    auto=h.locator("#transfers .transfer").filter(has_text="remembered-auto.bin")
    auto.get_by_text("Download file").wait_for()
    with h.expect_download() as got:auto.get_by_text("Download file").click()
    assert got.value.path().read_bytes()==b"verified auto accept"
    h.get_by_role("button",name="Revoke auto-accept").click()
    g.locator("#files").set_input_files({"name":"paused-auto.bin","mimeType":"application/octet-stream","buffer":b"manual approval"})
    g.locator("#send-files").click()
    paused=h.locator("#transfers .transfer").filter(has_text="paused-auto.bin")
    paused.get_by_role("button",name="Accept once").wait_for();paused.get_by_role("button",name="Decline").click()
    h.get_by_role("button",name="Allow files automatically").click()
    g.locator("#leave").click();g.locator("#setup").wait_for()
    # Native host and browser guest now use the same private, authenticated PIN rendezvous.
    g.locator("#trusted-host-panel").wait_for(timeout=15000)
    h.locator("#trusted-room-pin-panel").wait_for()
    g.locator("#trusted-host-list").get_by_role("button",name="Native host · Join with PIN").click()
    g.locator("#trusted-pin").fill(h.locator("#trusted-room-pin").inner_text())
    g.locator("#trusted-join").click();g.locator("#room").wait_for(timeout=20000)
    assert not g.locator("#pair-confirm").is_visible()
    print("Native host + browser remembered PIN login: PASS",flush=True)
    assert h.locator("#requests .request").count()==0
    g.get_by_text("Remembered device · auto-accept on",exact=True).wait_for()
    g.locator("#device-history-open").click()
    g.locator("#device-history-list").get_by_text("Native host",exact=True).wait_for()
    g.locator("#device-history-close").click()
    g.locator("#native-room-trust > summary").click()
    g.locator("#native-trust-room").get_by_role("button",name="Forget").click()
    g.get_by_role("button",name="Remember & auto-accept files").wait_for()
    h.locator("#files").set_input_files({"name":"host-forgotten.bin","mimeType":"application/octet-stream","buffer":b"manual after forget"})
    h.locator("#send-files").click()
    row=g.locator("#transfers .transfer").filter(has_text="host-forgotten.bin")
    row.get_by_role("button",name="Accept once").wait_for();row.get_by_role("button",name="Decline").click()
    g.locator("#leave").click();g.locator("#setup").wait_for()
    # Same name from a fresh profile must not be auto-approved.
    impostor=context().new_page();request(impostor)
    h.get_by_text("Verified device ID",exact=False).wait_for()
    assert not impostor.locator("#room").is_visible()
    h.get_by_role("button",name="Decline").click();impostor.locator("#setup").wait_for()
    # Revoke and verify the remembered device again needs approval.
    if not h.locator("#native-room-trust").evaluate("(d)=>d.open"):
        h.locator("#native-room-trust > summary").click()
    h.locator("#native-trust-room").get_by_role("button",name="Forget").click()
    h.locator("#native-trust-room").get_by_text("No remembered",exact=False).wait_for()
    request(g);h.get_by_text("Verified device ID",exact=False).wait_for()
    assert not g.locator("#room").is_visible()
    h.get_by_role("button",name="Approve",exact=True).click();g.locator("#room").wait_for()
    g.get_by_text("Encrypted relay ready",exact=True).wait_for()
    g.locator("#files").set_input_files({"name":"forgotten-manual.bin","mimeType":"application/octet-stream","buffer":b"manual"})
    g.locator("#send-files").click()
    row=h.locator("#transfers .transfer").filter(has_text="forgotten-manual.bin")
    row.get_by_role("button",name="Accept once").wait_for();row.get_by_role("button",name="Decline").click()
    g.locator("#leave").click();g.locator("#setup").wait_for()
    # First-time short pairing can remember a verified device, but still
    # requires both users to compare/confirm the SAS.
    # Wait for the current code to be displayed, then wait for the
    # refreshed code after clicking (the UI hides old credentials while pending).
    h.locator("#short-pair-details").wait_for()
    h.locator("#short-pair-generate").click()
    h.locator("#short-pair-details").wait_for()
    short=h.locator("#short-pair-code").inner_text();pin=h.locator("#short-pair-pin").inner_text()
    g.goto(UPSTREAM);g.locator("#device").fill("Guest");g.locator("#remember-join").check()
    open_join(g);g.locator('#code').fill(short);g.locator("#pair-pin").fill(pin);join_room(g)
    h.get_by_text("Verified device ID",exact=False).wait_for(timeout=20000)
    host_sas=h.locator("#requests .pair-code");guest_sas=g.locator("#pair-confirm .pair-code")
    guest_sas.wait_for();assert host_sas.inner_text()==guest_sas.inner_text()
    h.get_by_role("button",name="Codes match — approve & remember",exact=True).click()
    assert not g.locator("#room").is_visible()
    g.get_by_role("button",name="Codes match",exact=True).click();g.locator("#room").wait_for()
    g.locator("#leave").click();g.locator("#setup").wait_for()
    # Remembered short join does not need a second host click. The guest
    # still compares the displayed SAS before receiving the room secret.
    h.locator("#short-pair-details").wait_for()
    h.locator("#short-pair-generate").click();h.locator("#short-pair-details").wait_for()
    short=h.locator("#short-pair-code").inner_text();pin=h.locator("#short-pair-pin").inner_text()
    g.goto(UPSTREAM);g.locator("#device").fill("Guest");g.locator("#remember-join").check()
    open_join(g);g.locator('#code').fill(short);g.locator("#pair-pin").fill(pin);join_room(g)
    h.get_by_role("button",name="Waiting for verification",exact=False).wait_for(timeout=20000)
    assert not g.locator("#room").is_visible()
    assert h.locator("#requests .pair-code").inner_text()==g.locator("#pair-confirm .pair-code").inner_text()
    g.get_by_role("button",name="Codes match",exact=True).click();g.locator("#room").wait_for()
    g.locator("#leave").click();g.locator("#setup").wait_for()
    request(g);g.locator("#room").wait_for(timeout=20000)
    g.locator("#leave").click();g.locator("#setup").wait_for()
    # Native peer uses its DPAPI-backed identity (test protector only here).
    n=context().new_page();native_url=store["apps"][1][1]
    def native_request():
        n.goto(native_url);n.locator("#device").fill("Native guest");n.locator("#remember-join").check()
        open_join(n);n.locator('#code').fill(invite);join_room(n)
    native_request()
    h.get_by_text("Verified device ID",exact=False).wait_for(timeout=20000)
    h.get_by_role("button",name="Approve & remember").click();n.locator("#room").wait_for()
    n.get_by_text("Remembered device · auto-accept on",exact=True).wait_for(timeout=20000)
    n.locator("#leave").click();n.locator("#trusted-host-panel").wait_for(timeout=15000)
    h.locator("#trusted-room-pin-panel").wait_for()
    n.locator("#trusted-host-list").get_by_role("button",name="Native host · Join with PIN").click()
    n.locator("#trusted-pin").fill(h.locator("#trusted-room-pin").inner_text());n.locator("#trusted-join").click()
    n.locator("#room").wait_for(timeout=20000)
    print("Native host + native guest remembered PIN login: PASS",flush=True)
    h.get_by_text("LAN relay ready",exact=True).wait_for();n.get_by_text("LAN relay ready",exact=True).wait_for()
    h.get_by_text("Remembered device · auto-accept on",exact=True).wait_for()
    # Real encrypted file through the local-only relay, past the 50 MiB
    # public relay cap. Both ends use bundled Windows UI via local proxies.
    data=bytes(range(256))*(64*1024*1024//256)
    with tempfile.TemporaryDirectory() as td:
        path=Path(td)/"offline-64mib.bin";path.write_bytes(data)
        n.locator("#files").set_input_files(str(path));n.locator("#send-files").click()
        row=h.locator("#transfers .transfer").filter(has_text="offline-64mib.bin")
        link=row.get_by_text("Download file");link.wait_for(timeout=120000)
        with h.expect_download() as downloaded:link.click()
        assert downloaded.value.path().read_bytes()==data
        assert "LAN relay" in row.inner_text()
        n.locator("#transfers .transfer").filter(has_text="offline-64mib.bin").get_by_text("Delivered ✓",exact=False).wait_for()
    print("64 MiB offline local relay byte-exact, remembered receiver auto-accept, pause and revoke: PASS")
    h.locator("#leave").click();n.locator("#setup").wait_for()
    print("Offline local config + browser/native persistent identity, first explicit remember, fresh challenge auto-rejoin, same-name impostor rejected, revoke, short SAS + remember: PASS")
    b.close()
finally:
 if thread:loop.call_soon_threadsafe(loop.stop);thread.join(10)
 tmp.cleanup();proc.terminate();proc.wait()
