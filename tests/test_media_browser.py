"""Test the actual mobile media-picker and mixed attachment entry points via Chromium.
File chooser payload is injected (the OS gallery UI itself needs a physical phone).
"""
from ui_helpers import open_join,join_room,mock_save_dialog
import base64, os, subprocess, sys, time, urllib.request, zipfile, asyncio, threading, tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright

ROOT=Path(__file__).resolve().parents[1]
URL='http://127.0.0.1:18986'
PNG=base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAsAAAAHCAIAAABRDCAKAAAAFElEQVR4nGPUKb3MgBcw4ZceUioAXcgBggtfdAMAAAAASUVORK5CYII=')
JPG=base64.b64decode('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAHAAsDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDJooor7Q+YP//Z')
MP4=base64.b64decode('AAAAHGZ0eXBpc29tAAACAGlzb21pc28ybXA0MQAAA0Btb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAD6AABAAABAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAACa3RyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAD6AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAEAAAABAAAAAAACRlZHRzAAAAHGVsc3QAAAAAAAAAAQAAA+gAAAAAAAEAAAAAAeNtZGlhAAAAIG1kaGQAAAAAAAAAAAAAAAAAAEAAAABAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFuZGxlcgAAAAGObWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAABTnN0YmwAAADqc3RzZAAAAAAAAAABAAAA2m1wNHYAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAEAAQAEgAAABIAAAAAAAAAAETTGF2YzYxLjE5LjEwMSBtcGVnNAAAAAAAAAAAAAAAAAAY//8AAABgZXNkcwAAAAADgICATwABAASAgIBBIBEAAAAAAw1AAAAAoAWAgIAvAAABsAEAAAG1iRMAAAEAAAABIADEjYgADQCEAhRjAAABskxhdmM2MS4xOS4xMDEGgICAAQIAAAAQcGFzcAAAAAEAAAABAAAAFGJ0cnQAAAAAAAMNQAAAAKAAAAAYc3R0cwAAAAAAAAABAAAAAQAAQAAAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAEAAAABAAAAFHN0c3oAAAAAAAAAFAAAAAEAAAAUc3RjbwAAAAAAAAABAAADbAAAAGF1ZHRhAAAAWW1ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAG1kaXJhcHBsAAAAAAAAAAAAAAAALGlsc3QAAAAkqXRvbwAAABxkYXRhAAAAAQAAAABMYXZmNjEuNy4xMDMAAAAIZnJlZQAAABxtZGF0AAABswAQBwAAAbYWBRgqG2B4Ba8=')
errors=[]
sys.path.insert(0,str(ROOT))
from desktop.clipboard import Clipboard
from desktop.proxy import create_app, bind
from desktop.preferences import Preferences
from test_desktop import MemoryClipboard
native=os.environ.get('DROPBRIDGE_BULK_NATIVE')=='1'
proxy={};loop=None;worker=None;prefs_dir=None
def check_zip(page,expected):
    b=page.locator('#download-all')
    assert b.inner_text()==f'Download all ({len(expected)})'
    with page.expect_download(timeout=30000) as e: b.click()
    with zipfile.ZipFile(e.value.path()) as z:
        assert z.testzip() is None
        assert set(z.namelist())==set(expected),z.namelist()
        for n,data in expected.items():assert z.read(n)==data,n


def tab(page,name):
    target=page.locator('#tab-'+name)
    if target.is_visible(): target.click()

def choose(page,selector,entries):
    with page.expect_file_chooser() as event: page.locator(selector).click()
    picker=event.value
    assert picker.is_multiple()
    picker.set_files([{'name':name,'mimeType':mime,'buffer':data} for name,mime,data in entries])

def download(row,page,expected):
    row.get_by_role('button',name='Accept once',exact=True).wait_for(timeout=15000)
    assert not row.get_by_role('link',name='Download file',exact=False).count()
    row.get_by_role('button',name='Accept once',exact=True).click()
    link=row.get_by_role('link',name='Download file',exact=False)
    link.wait_for(timeout=30000)
    with page.expect_download() as result: link.click()
    assert result.value.path().read_bytes()==expected

server=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT='18986',STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
try:
    for _ in range(100):
        try: urllib.request.urlopen(URL+'/health',timeout=.5);break
        except Exception: time.sleep(.1)
    else: raise RuntimeError('Server unavailable')
    url=URL
    if native:
        loop=asyncio.new_event_loop();ready=threading.Event();prefs_dir=tempfile.TemporaryDirectory()
        clipboard=MemoryClipboard('')
        def start_proxy():
            asyncio.set_event_loop(loop)
            proxy['runner'],proxy['url']=loop.run_until_complete(bind(create_app(Clipboard(clipboard),upstream=URL,preferences=Preferences(Path(prefs_dir.name)))))
            ready.set();loop.run_forever();loop.run_until_complete(proxy['runner'].cleanup());loop.close()
        worker=threading.Thread(target=start_proxy,daemon=True);worker.start();assert ready.wait(10)
        url=proxy['url']
    with sync_playwright() as pw:
        browser=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM'),args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu'])
        host=browser.new_context(viewport={'width':1280,'height':850},permissions=['clipboard-read','clipboard-write'],accept_downloads=True)
        phone=browser.new_context(viewport={'width':390,'height':844},is_mobile=True,has_touch=True,accept_downloads=True)
        for context in (host,phone):
            mock_save_dialog(context)
            context.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
        h,b=host.new_page(),phone.new_page()
        for page in (h,b): page.on('pageerror',lambda e:errors.append(str(e)))
        h.goto(url);h.locator('#device').fill('Desktop');h.locator('#create').click();h.locator('#room').wait_for()
        h.locator('#copy-invite').click()
        if native:
            for _ in range(40):
                if clipboard.value.startswith(URL+'/#join='):break
                h.wait_for_timeout(100)
            link=clipboard.value
        else:link=h.evaluate('navigator.clipboard.readText()')
        b.goto(link);b.wait_for_function("document.getElementById('code').value.length===22")
        b.locator('#device').fill('Phone');join_room(b)
        h.get_by_role('button',name='Approve',exact=True).click()
        b.locator('#room').wait_for()
        tab(b,'devices');b.get_by_text('Encrypted relay ready').wait_for(timeout=15000)
        tab(b,'send')
        assert b.locator('#media-files').get_attribute('accept')=='image/*,video/*'
        assert b.locator('#files').get_attribute('accept') is None
        b.locator('#settings-open').click();assert not b.locator('#auto-send').is_checked();b.locator('#settings-close').click()
        choose(b,'#media-picker',[('photo.png','image/png',PNG),('photo.jpg','image/jpeg',JPG),('clip.mp4','video/mp4',MP4)])
        choose(b,'#dropzone',[('ordinary.bin','application/octet-stream',b'normal file')])
        assert b.locator('#selected-files .file-row').count()==4
        assert h.locator('#transfers .transfer').count()==0, 'Default attachment chooser must not auto-send'
        b.locator('#send-files').click()
        for filename,payload in [('photo.png',PNG),('photo.jpg',JPG),('clip.mp4',MP4),('ordinary.bin',b'normal file')]:
            download(h.locator('#transfers .transfer').filter(has_text=filename),h,payload)
        assert b.locator('#selected-files .file-row').count()==0
        print('Phone media chooser -> PNG/JPEG/MP4 + ordinary file: exact downloaded bytes, receiver approval, default manual Send: PASS',flush=True)
        # Verify identical chat draft and per-conversation receiver approval.
        b.locator('#chat-open').click();h.locator('#chat-open').click()
        assert b.locator('#chat-media-files').get_attribute('accept')=='image/*,video/*'
        b.locator('#chat-target').select_option(label='Desktop')
        choose(b,'#chat-media-picker',[('chat-photo.jpg','image/jpeg',JPG)])
        b.locator('#chat-file-draft').wait_for()
        assert not h.locator('#chat-messages').get_by_text('chat-photo.jpg',exact=False).count()
        b.locator('#chat-file-draft-send').click()
        h.locator('#chat-target option').filter(has_text='Phone (1 new)').wait_for(state='attached')
        h.locator('#chat-target').select_option(label='Phone (1 new)')
        download(h.locator('#chat-messages .chat-message').filter(has_text='chat-photo.jpg'),h,JPG)
        print('Phone chat media picker -> draft -> explicit receiver acceptance -> JPEG byte-exact download: PASS',flush=True)
        h.locator('#chat-back').click();b.locator('#chat-back').click()
        expected={'photo.png':PNG,'photo.jpg':JPG,'clip.mp4':MP4,'ordinary.bin':b'normal file','chat-photo.jpg':JPG}
        check_zip(h,expected)
        # No destructive side effects from the ZIP export; discard only explicit file.
        h.locator('#transfers .transfer').filter(has_text='ordinary.bin').get_by_role('button',name='Discard',exact=True).click()
        del expected['ordinary.bin'];check_zip(h,expected)
        # Reverse direction: mobile browser receives two files and downloads one ZIP.
        choose(h,'#dropzone',[('mobile-one.bin','application/octet-stream',b'one'),('mobile-two.bin','application/octet-stream',b'two')])
        h.locator('#send-files').click()
        tab(b,'transfers')
        for filename,payload in [('mobile-one.bin',b'one'),('mobile-two.bin',b'two')]:
            download(b.locator('#transfers .transfer').filter(has_text=filename),b,payload)
        check_zip(b,{'mobile-one.bin':b'one','mobile-two.bin':b'two'})
        print(('Windows native proxy' if native else 'Desktop browser')+' and mobile browser: exact ZIP entries including chat files; discarded items excluded; original files retained: PASS',flush=True)
        assert not errors,errors
        browser.close()
finally:
    if worker and loop:loop.call_soon_threadsafe(loop.stop);worker.join(5)
    if prefs_dir:prefs_dir.cleanup()
    server.terminate()
    try: server.wait(timeout=5)
    except subprocess.TimeoutExpired: server.kill();server.wait()
