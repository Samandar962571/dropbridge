"""Real Chromium browser regression. Run with python tests/test_browser.py."""
import asyncio, os, subprocess, sys, time, urllib.request, tempfile, hashlib
from pathlib import Path
from playwright.sync_api import sync_playwright
ROOT=Path(__file__).resolve().parents[1]
PORT=18945;URL=f'http://127.0.0.1:{PORT}'
def wait_server():
 for _ in range(100):
  try: urllib.request.urlopen(URL+'/health',timeout=.5);return
  except Exception: time.sleep(.1)
 raise RuntimeError('server not available')
def create_peer(browser,label,mobile=False,relay=False):
 c=browser.new_context(viewport={'width':390 if mobile else 1160,'height':844 if mobile else 850},is_mobile=mobile,has_touch=mobile,permissions=['clipboard-read','clipboard-write'],accept_downloads=True)
 if not relay:c.add_init_script("window.pcs=[]; const RTC=window.RTCPeerConnection; if(RTC) window.RTCPeerConnection=class extends RTC{constructor(...a){super(...a);window.pcs.push(this)}};")
 if relay:c.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
 p=c.new_page();p.on('pageerror',lambda e: errors.append(str(e)));p.on('console',lambda m: print('console',label,m.text,flush=True) if m.type=='error' else None)
 p.goto(URL);p.locator('#device').fill(label)
 return c,p
def join(h,p,label,link):
 p.goto(link);p.locator('#code').wait_for();p.wait_for_function("document.getElementById('code').value.length===22");p.locator('#device').fill(label);p.locator('#join').click()
 h.get_by_text(label+' wants to connect.').wait_for()
 h.locator('#requests .request').filter(has_text=label).get_by_role('button',name='Approve').click()
 p.locator('#room').wait_for(state='visible')
def text_to(p,text):
 p.locator('#text').fill(text);p.locator('#send-text').click()
def choose_file(p,name,data):
 p.locator('#files').set_input_files({'name':name,'mimeType':'application/octet-stream','buffer':data});p.locator('#send-files').click()
def download_file(p,name,data):
 p.locator('.transfer').filter(has_text=name).get_by_role('button',name='Accept').click()
 a=p.locator('.transfer').filter(has_text=name).get_by_text('Download file')
 a.wait_for(timeout=30000)
 with p.expect_download() as info:a.click()
 assert info.value.path().read_bytes()==data
errors=[]
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
try:
 wait_server()
 with sync_playwright() as pw:
  browser=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--allow-loopback-in-peer-connection','--disable-features=WebRtcHideLocalIpsWithMdns'])
  _,h=create_peer(browser,'Laptop')
  assert h.evaluate("document.documentElement.dataset.theme")=='light'
  h.locator('#theme-toggle').click()
  assert h.evaluate("document.documentElement.dataset.theme")=='dark'
  h.reload();h.locator('#theme-toggle').wait_for()
  assert h.evaluate("document.documentElement.dataset.theme")=='dark'
  assert h.locator('#theme-toggle').get_attribute('aria-pressed')=='true'
  h.locator('#device').fill('Laptop')
  h.locator('#device').blur()
  h.screenshot(path=str(ROOT/'dark-home-preview.png'),full_page=True)
  h.locator('#theme-toggle').click()
  assert h.evaluate("document.documentElement.dataset.theme")=='light'
  print('Theme toggle and refresh persistence: PASS',flush=True)
  h.locator('#create').click();h.locator('#room').wait_for(state='visible')
  h.locator('#qr img').wait_for();h.locator('#copy-invite').click()
  link=h.evaluate('navigator.clipboard.readText()')
  assert link.startswith(URL+'/#join=')
  print('QR generated / secret in URL fragment',flush=True)
  _,b=create_peer(browser,'Phone',True,relay=os.environ.get('DROPBRIDGE_RELAY_ONLY')=='1')
  join(h,b,'Phone',link)
  relay_only=os.environ.get('DROPBRIDGE_RELAY_ONLY')=='1'
  if relay_only:
   h.get_by_text('Encrypted relay ready').wait_for(timeout=15000)
   b.get_by_text('Encrypted relay ready').wait_for(timeout=15000)
   print('Local environment: relay-only test; WebRTC direct not asserted',flush=True)
  else:
   h.get_by_text('Direct • encrypted').wait_for(timeout=30000)
   b.get_by_text('Direct • encrypted').wait_for(timeout=30000)
   print('Actual WebRTC direct connection open',flush=True)
  _,c=create_peer(browser,'Relay PC',relay=True)
  join(h,c,'Relay PC',link)
  h.locator('#peer-list .peer').filter(has_text='Relay PC').get_by_text('Encrypted relay ready').wait_for(timeout=15000)
  h.locator('#recipient-list input:enabled').nth(1).wait_for()
  # Theme change never reloads or loses the private room.
  h.locator('#theme-toggle').click()
  b.locator('#theme-toggle').click()
  assert h.evaluate("document.documentElement.dataset.theme")=='dark'
  assert b.evaluate("document.documentElement.dataset.theme")=='dark'
  assert h.locator('#room').is_visible() and b.locator('#room').is_visible()
  assert b.evaluate('document.documentElement.scrollWidth<=innerWidth')
  h.screenshot(path=str(ROOT/'dark-room-preview.png'),full_page=True)
  h.locator('#theme-toggle').click()
  # Broadcast to both direct and relay.
  h.locator('#all').click();text_to(h,'https://example.org/game-room')
  b.get_by_text('https://example.org/game-room',exact=True).wait_for()
  c.get_by_text('https://example.org/game-room',exact=True).wait_for()
  b.locator('#transfers').get_by_role('button',name='Copy').click()
  assert b.evaluate('navigator.clipboard.readText()')=='https://example.org/game-room'
  print('Broadcast selected devices, clipboard copy',flush=True)
  # Selected recipient only.
  h.locator('#none').click();h.locator('#recipient-list label').filter(has_text='Phone').locator('input').check()
  text_to(h,'Phone only secret');b.get_by_text('Phone only secret',exact=True).wait_for();c.wait_for_timeout(300)
  assert not c.get_by_text('Phone only secret',exact=True).count()
  # Send direct file and an empty file, and relay file separately.
  data=bytes(range(256))*2048
  choose_file(h,'direct.bin',data);download_file(b,'direct.bin',data)
  choose_file(h,'empty.bin',b'');download_file(b,'empty.bin',b'')
  h.locator('#none').click();h.locator('#recipient-list label').filter(has_text='Relay PC').locator('input').check()
  choose_file(h,'relay.bin',data);download_file(c,'relay.bin',data)
  print('Byte-exact 512 KiB files + zero-byte file',flush=True)
  # Mobile sending to PC.
  b.locator('#none').click();b.locator('#recipient-list label').filter(has_text='Laptop').locator('input').check()
  text_to(b,'Phone to laptop');h.get_by_text('Phone to laptop',exact=True).wait_for()
  # Host revokes guest; guest clears its data.
  h.locator('#peer-list .peer').filter(has_text='Relay PC').get_by_role('button',name='Remove').click()
  c.locator('#setup').wait_for(state='visible');assert c.locator('#transfers').inner_text()==''
  # Responsive screenshots before end.
  h.screenshot(path=str(ROOT/'desktop-preview.png'),full_page=True)
  b.screenshot(path=str(ROOT/'dark-mobile-preview.png'),full_page=True)
  b.locator('#theme-toggle').click()
  assert b.evaluate("document.documentElement.dataset.theme")=='light'
  b.screenshot(path=str(ROOT/'mobile-preview.png'),full_page=True)
  h.locator('#leave').click();b.locator('#setup').wait_for(state='visible')
  print('Host revocation, room close, mobile send: PASS',flush=True)
  assert not errors,errors
  browser.close()
finally:
 proc.terminate();proc.wait()
