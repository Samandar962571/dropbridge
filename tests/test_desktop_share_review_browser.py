"""Real Chromium + native proxy: queued Windows share manual and legacy paths.

The real queue and encrypted server transport are used. Explorer and WebView2
are represented by the native proxy; actual Windows right-click remains a
physical-device test. WebRTC is disabled for deterministic relay verification.
"""
import asyncio
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import zipfile
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
from ui_helpers import mock_save_dialog
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from desktop.clipboard import Clipboard
from desktop.external_share import PendingShares
from desktop.proxy import create_app, bind
from desktop.preferences import Preferences
from test_desktop import MemoryClipboard

PORT = 18984
UPSTREAM = f'http://127.0.0.1:{PORT}'


def check_download(page, row, contents):
    link = row.get_by_role('link', name='Download file')
    link.wait_for(timeout=30000)
    with page.expect_download() as download:
        link.click()
    assert download.value.path().read_bytes() == contents


def expect_offer(page, name, ordinal=0):
    row = page.locator('#transfers .transfer').filter(has_text=name).nth(ordinal)
    expect(row.get_by_role('button', name='Accept once', exact=True)).to_be_visible(timeout=15000)
    return row


def run():
    process = subprocess.Popen([sys.executable, 'server.py'], cwd=ROOT,
                               env=dict(os.environ, PORT=str(PORT), STUN_URL=''),
                               stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
    loop = asyncio.new_event_loop()
    queue = PendingShares()
    prefs_temp = tempfile.TemporaryDirectory()
    prefs = Preferences(Path(prefs_temp.name))
    clipboard = MemoryClipboard('')
    ready = threading.Event()
    proxy = {}

    def run_proxy():
        asyncio.set_event_loop(loop)
        proxy['runner'], proxy['url'] = loop.run_until_complete(
            bind(create_app(Clipboard(clipboard), upstream=UPSTREAM, external_shares=queue, preferences=prefs)))
        ready.set()
        loop.run_forever()
        loop.run_until_complete(proxy['runner'].cleanup())
        loop.close()

    thread = None
    try:
        for _ in range(100):
            try:
                urllib.request.urlopen(UPSTREAM + '/health', timeout=.5)
                break
            except Exception:
                time.sleep(.1)
        else:
            raise RuntimeError('upstream unavailable')
        thread = threading.Thread(target=run_proxy, daemon=True)
        thread.start()
        assert ready.wait(10)
        with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,
                                         headless=True, args=['--no-sandbox', '--disable-dev-shm-usage'])
            ctx = browser.new_context(viewport={'width': 1280, 'height': 850}, accept_downloads=True)
            mock_save_dialog(ctx)
            ctx.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
            h = ctx.new_page()
            h.goto(proxy['url'])
            h.locator('#device').fill('Desktop review host')
            h.locator('#create').click()
            h.locator('#qr img').wait_for()
            h.locator('#copy-invite').click()
            for _ in range(40):
                if clipboard.value.startswith(UPSTREAM + '/#join='):
                    break
                h.wait_for_timeout(100)
            invite = clipboard.value
            assert invite.startswith(UPSTREAM + '/#join=')

            def join(legacy=False):
                phone = browser.new_context(viewport={'width':390,'height':844},is_mobile=True,
                                            has_touch=True,accept_downloads=True,
                                            user_agent='Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36')
                mock_save_dialog(phone)
                phone.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
                if legacy:
                    def no_capability(route):
                        response = route.fetch()
                        body = response.text().replace(
                            "packet(p,{t:'direct_share_capability',id:randomId()},'relay').catch(()=>{});", '')
                        route.fulfill(response=response, body=body)
                    phone.route('**/assets/app.js', no_capability)
                m = phone.new_page()
                m.goto(invite)
                m.locator('#invite-join').click()
                h.locator('#requests').get_by_role('button', name='Approve', exact=True).click()
                m.locator('#room').wait_for()
                h.get_by_text('Encrypted relay ready', exact=True).wait_for()
                m.get_by_text('Encrypted relay ready', exact=True).wait_for(state='attached')
                return phone, m

            def enqueue(name, data):
                path = Path(tmp)/name
                path.write_bytes(data)
                assert queue.enqueue([str(path)])['accepted'] == 1
                h.evaluate('window.DropBridgeExternalShareWake()')
                h.locator('#external-list-room').get_by_text(name, exact=False).wait_for()
                return path

            # Reopen an already-created, collapsed invite while the app is
            # on Home. A real folder comes through the same queue as Explorer.
            h.locator('#qr-toggle').click()
            expect(h.locator('#qr')).to_be_hidden()
            h.locator('#nav-home').click()
            folder=Path(tmp)/'selected folder'
            folder.mkdir();(folder/'nested').mkdir();(folder/'empty').mkdir()
            (folder/'nested'/'photo.jpg').write_bytes(b'folder payload')
            assert queue.enqueue([str(folder)])['accepted']==1
            h.evaluate('window.DropBridgeExternalShareWake()')
            expect(h.locator('#qr img')).to_be_visible()
            expect(h.locator('#qr-toggle')).to_have_attribute('aria-expanded','true')
            expect(h.locator('#external-qr-note')).to_be_visible()
            assert h.locator('#selected-files .file-row').count()==0
            phone, m = join()
            row = expect_offer(m, 'selected folder.zip')
            expect(row.get_by_role('button', name='Always accept', exact=True)).to_have_count(0)
            row.get_by_role('button', name='Accept once', exact=True).click()
            link=row.get_by_role('link', name='Download file')
            link.wait_for(timeout=30000)
            with m.expect_download() as download:link.click()
            with zipfile.ZipFile(download.value.path()) as archive:
                assert archive.testzip() is None
                assert set(archive.namelist())=={'selected folder/','selected folder/nested/','selected folder/empty/','selected folder/nested/photo.jpg'}
                assert archive.read('selected folder/nested/photo.jpg')==b'folder payload'
            h.locator('#external-share-room').wait_for(state='hidden')
            print('Collapsed QR + Home automatically reopen; selected folder auto-offered only after verified QR approval; ZIP bytes and folders intact: PASS',flush=True)
            # Give ordinary transfer consent, proving manual direct shares cannot
            # silently inherit the normal room's Always accept grant.
            h.locator('#files').set_input_files({'name':'grant.bin','mimeType':'application/octet-stream','buffer':b'grant'})
            h.locator('#send-files').click()
            row = expect_offer(m, 'grant.bin')
            row.get_by_role('button', name='Always accept', exact=True).click()
            check_download(m, row, b'grant')
            h.locator('#transfers .transfer').filter(has_text='grant.bin').get_by_text('Delivered ✓',exact=False).wait_for()

            h.locator('#none').click()
            manual = b'queued manual bytes'
            enqueue('manual-share.bin', manual)
            send = h.locator('#external-send')
            expect(send).to_be_disabled()
            expect(h.locator('#external-auto-status')).to_contain_text('Select exactly one')
            # No stale or automatic fallback while recipient is not selected.
            assert m.locator('#transfers .transfer').filter(has_text='manual-share.bin').count() == 0
            h.locator('#external-cancel-auto').click()
            h.locator('#recipient-list input').check()
            expect(send).to_be_enabled()
            expect(h.locator('#external-auto-status')).to_contain_text('Ready to send directly')
            send.click()
            row = expect_offer(m, 'manual-share.bin')
            expect(send).to_be_disabled()
            expect(row.get_by_role('button', name='Always accept', exact=True)).to_have_count(0)
            row.get_by_role('button',name='Decline',exact=True).click()
            expect(send).to_be_enabled()
            assert len(queue.list()['files']) == 1
            print('Direct queue manual button enabled by one recipient; declined file retained: PASS',flush=True)
            send.click()
            row = expect_offer(m, 'manual-share.bin')
            expect(row.get_by_role('button', name='Always accept', exact=True)).to_have_count(0)
            row.get_by_role('button', name='Accept once', exact=True).click()
            check_download(m, row, manual)
            h.locator('#external-share-room').wait_for(state='hidden')
            assert not queue.list()['files']
            assert m.locator('#transfers .transfer').filter(has_text='manual-share.bin').count() == 2
            print('Manual retry explicit consent and exact bytes; no duplicate offers: PASS',flush=True)

            # Add to draft must not downgrade supported direct files' permission.
            h.locator('#none').click()
            enqueue('direct-draft.bin', b'draft keeps require-consent flag')
            h.locator('#external-review').click()
            h.locator('#recipient-list input').check()
            h.locator('#send-files').click()
            row = expect_offer(m, 'direct-draft.bin')
            expect(row.get_by_role('button', name='Always accept', exact=True)).to_have_count(0)
            row.get_by_role('button', name='Accept once', exact=True).click()
            check_download(m,row,b'draft keeps require-consent flag')
            h.locator('#external-share-room').wait_for(state='hidden')
            print('Explicit draft Send for supported recipient retains direct consent flag: PASS',flush=True)

            m.locator('#leave').click()
            phone.close()
            expect(h.locator('#recipient-list input')).to_have_count(0)
            legacy, m = join(legacy=True)
            # Normally selected recipient but no direct capability. Clicking
            # queue Send must offer nothing and clearly stage manual ordinary send.
            enqueue('legacy-review.bin', b'legacy ordinary only')
            expect(h.locator('#external-auto-status')).to_contain_text('capability not confirmed')
            expect(send).to_be_enabled()
            send.click()
            expect(h.locator('#selected-files')).to_contain_text('legacy-review.bin')
            expect(h.locator('#notice')).to_contain_text('Older receivers use ordinary')
            assert m.locator('#transfers .transfer').filter(has_text='legacy-review.bin').count() == 0
            h.locator('#send-files').click()
            row = expect_offer(m, 'legacy-review.bin')
            expect(row.get_by_role('button', name='Always accept', exact=True)).to_be_visible()
            row.get_by_role('button',name='Accept once',exact=True).click()
            check_download(m,row,b'legacy ordinary only')
            h.locator('#external-share-room').wait_for(state='hidden')
            assert not queue.list()['files']
            print('Legacy receiver: direct queue Send opens ordinary draft; second explicit Send succeeds: PASS',flush=True)
            legacy.close()
            browser.close()
    finally:
        if ready.is_set():
            loop.call_soon_threadsafe(loop.stop)
        if thread:
            thread.join(10)
        queue.close()
        prefs_temp.cleanup()
        process.terminate()
        process.wait()


if __name__ == '__main__':
    run()
