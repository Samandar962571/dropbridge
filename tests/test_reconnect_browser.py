"""Real Chromium simulates mobile socket loss, background return and tab reload."""
from ui_helpers import open_join,join_room,mock_save_dialog
import json, os, subprocess, sys, time, urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

ROOT=Path(__file__).resolve().parents[1]
PORT=int(os.environ.get('DROPBRIDGE_RESUME_TEST_PORT','18967'));URL=f'http://127.0.0.1:{PORT}'
KEY='dropbridge-guest-session-v1'
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
def tab(p,view):
 t=p.locator('#tab-'+view)
 if t.is_visible():t.click()
def record(p):
 raw=p.evaluate('(key)=>sessionStorage.getItem(key)',KEY)
 return json.loads(raw) if raw else None
def wait_ready(p):
 tab(p,'devices')
 p.locator('#peer-list .peer').filter(has_text='Encrypted relay ready').wait_for(timeout=15000)
def send_text(p,text):
 tab(p,'send');p.locator('#text').fill(text);p.locator('#send-text').click()
def message(p,text):
 tab(p,'transfers');p.locator('#transfers .transfer').filter(has_text=text).wait_for(timeout=10000)

try:
 for _ in range(100):
  try: urllib.request.urlopen(URL+'/health',timeout=.5);break
  except Exception:time.sleep(.1)
 else:raise RuntimeError('server unavailable')
 with sync_playwright() as pw:
  browser=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu'])
  errors=[]
  host_ctx=browser.new_context(viewport={'width':1280,'height':900},permissions=['clipboard-read','clipboard-write'])
  mock_save_dialog(host_ctx)
  phone_ctx=browser.new_context(viewport={'width':390,'height':844},is_mobile=True,has_touch=True,permissions=['clipboard-read','clipboard-write'])
  mock_save_dialog(phone_ctx)
  for ctx in (host_ctx,phone_ctx):ctx.add_init_script("""(()=>{
    Object.defineProperty(window,'RTCPeerConnection',{value:undefined});
    const Actual=window.WebSocket;
    window.WebSocket=class extends Actual{constructor(...args){super(...args);window.testRoomSocket=this}}
   })()""")
  h=host_ctx.new_page();p=phone_ctx.new_page()
  for page in (h,p):page.on('pageerror',lambda e:errors.append(str(e)))
  h.goto(URL);h.locator('#device').fill('Laptop');h.locator('#host-file-identity').check();h.locator('#create').click();h.locator('#room').wait_for()
  tab(h,'devices');h.locator('#copy-invite').click();link=h.evaluate('navigator.clipboard.readText()')
  p.goto(link);p.locator('#device').fill('Phone')
  p.locator('#remember-join').check()
  join_room(p)
  h.locator('#requests .request').filter(has_text='Phone').get_by_role('button',name='Approve',exact=True).click()
  p.locator('#room').wait_for();wait_ready(p);wait_ready(h)
  # Host explicitly remembers the verified in-room sender. Guest already
  # opted in, so its fresh verified host proof + encrypted grant remembers
  # automatically. Both must re-prove identity after reconnect.
  tab(h,'devices');h.get_by_role('button',name='Remember & auto-accept files').click()
  for page in (h,p):
   tab(page,'devices');page.get_by_text('Remembered device · auto-accept on',exact=True).wait_for()
  original=record(p);assert original and original['remember']
  assert p.evaluate('(k)=>localStorage.getItem(k)',KEY) is None
  assert original['token'] not in p.url and original['secret'] not in p.url
  send_text(h,'before disconnect');message(p,'before disconnect')
  # Chrome app switch can close a socket while preserving the document.
  phone_ctx.set_offline(True);p.evaluate('window.testRoomSocket.close()')
  expect(p.locator('#state')).to_contain_text('Reconnecting',timeout=15000)
  h.locator('#requests').get_by_text('Phone disconnected',exact=False).wait_for(timeout=15000)
  assert p.locator('#room').is_visible()
  assert p.locator('#transfers .transfer').filter(has_text='before disconnect').count()==1
  phone_ctx.set_offline(False);p.evaluate("window.dispatchEvent(new Event('online')); document.dispatchEvent(new Event('visibilitychange'));")
  for _ in range(100):
   current=record(p)
   if current and current['peer']!=original['peer']:break
   p.wait_for_timeout(200)
  else:raise AssertionError('Session credential did not rotate')
  wait_ready(p);wait_ready(h)
  restored=record(p);assert restored['token']!=original['token'] and restored['remember']
  assert h.locator('#requests .request').count()==0
  for page in (h,p):
   tab(page,'devices');page.get_by_text('Remembered device · auto-accept on',exact=True).wait_for()
  tab(h,'send');h.locator('#files').set_input_files({'name':'resumed-auto.bin','mimeType':'application/octet-stream','buffer':b'authenticated reconnect'})
  h.locator('#send-files').click();tab(p,'transfers')
  file=p.locator('#transfers .transfer').filter(has_text='resumed-auto.bin')
  file.get_by_text('Download file').wait_for(timeout=15000)
  with p.expect_download() as got:file.get_by_text('Download file').click()
  assert got.value.path().read_bytes()==b'authenticated reconnect'
  send_text(p,'after reconnect');message(h,'after reconnect')
  assert p.locator('#transfers .transfer').filter(has_text='before disconnect').count()==1
  print('Mobile same-document reconnect, token rotation, restored verified file auto-accept, preserved completed transfer UI, new encrypted message: PASS',flush=True)
  # A discarded tab reload restores the approved room without host approval.
  p.reload();p.locator('#room').wait_for(timeout=25000);wait_ready(p);wait_ready(h)
  refreshed=record(p);assert refreshed['peer']!=restored['peer'] and refreshed['token']!=restored['token'] and refreshed['remember']
  assert h.locator('#requests .request').count()==0
  for page in (h,p):
   tab(page,'devices');page.get_by_text('Remembered device · auto-accept on',exact=True).wait_for()
  send_text(h,'after reload');message(p,'after reload')
  print('Same-tab reload restores approval and remembered-device opt-in; encrypted delivery works: PASS',flush=True)
  # Host can remove the disconnected guest, ending the token's validity.
  phone_ctx.set_offline(True);p.evaluate('window.testRoomSocket.close()')
  expect(p.locator('#state')).to_contain_text('Reconnecting',timeout=15000)
  away=h.locator('#requests .request').filter(has_text='Phone disconnected')
  away.get_by_role('button',name='Remove',exact=True).click(timeout=15000)
  away.wait_for(state='detached')
  phone_ctx.set_offline(False);p.evaluate("window.dispatchEvent(new Event('online'))")
  p.locator('#setup').wait_for(timeout=25000)
  assert record(p) is None
  assert not errors,errors
  print('Host offline removal revokes reconnect; no automatic approval after revocation: PASS',flush=True)
  browser.close()
finally:
 proc.terminate();proc.wait(timeout=10)
