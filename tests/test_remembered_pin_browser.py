"""Real Chromium: first trust, new host room, PIN rejoin, mutual key proof and revocation."""
from ui_helpers import open_join,join_room
import os, subprocess, sys, time, urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
ROOT=Path(__file__).resolve().parents[1]
PORT=int(os.environ.get('DROPBRIDGE_TRUSTED_PIN_TEST_PORT','18968'));URL=f'http://127.0.0.1:{PORT}'
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
def tab(p,v):
 t=p.locator('#tab-'+v)
 if t.is_visible():t.click()
def ready(p):tab(p,'devices');p.get_by_text('Encrypted relay ready',exact=True).wait_for(timeout=15000)
def fresh_pin(h):
 tab(h,'devices');h.locator('#trusted-room-pin-panel').wait_for(timeout=10000)
 return h.locator('#trusted-room-pin').inner_text()
def join_pin(g,pin):
 g.locator('#trusted-host-list').get_by_role('button',name='Laptop · Join with PIN').click()
 g.locator('#trusted-pin').fill(pin);g.locator('#trusted-join').click()
try:
 for _ in range(100):
  try:urllib.request.urlopen(URL+'/health',timeout=.5);break
  except Exception:time.sleep(.1)
 else:raise RuntimeError('server unavailable')
 with sync_playwright() as pw:
  b=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu'])
  errors=[]
  def context(mobile=False):
   c=b.new_context(viewport={'width':390 if mobile else 1280,'height':844 if mobile else 900},is_mobile=mobile,has_touch=mobile,permissions=['clipboard-read','clipboard-write'])
   c.add_init_script("""(()=>{
    Object.defineProperty(window,'RTCPeerConnection',{value:undefined});
    const original=WebSocket.prototype.send;
    WebSocket.prototype.send=function(data){
     if(window.corruptTrustedHostProof&&typeof data==='string'){
      try{const d=JSON.parse(data);if(d.t==='short-key'&&d.payload?.hostPub){d.payload.signature='A'.repeat(86);data=JSON.stringify(d)}}catch{}
     }
     return original.call(this,data)
    }
   })()""")
   return c
  h=context().new_page();g=context(True).new_page()
  for page in (h,g):page.on('pageerror',lambda e:errors.append(str(e)))
  h.goto(URL);h.locator('#device').fill('Laptop');assert h.locator('#host-file-identity').is_checked()
  h.locator('#settings-open').click();h.locator('#host-file-identity').uncheck();h.locator('#web-trust-auto').uncheck();h.locator('#auto-files').uncheck();h.reload()
  assert not h.locator('#host-file-identity').is_checked() and not h.locator('#web-trust-auto').is_checked() and not h.locator('#auto-files').is_checked()
  h.locator('#settings-open').click();h.locator('#host-file-identity').check();h.locator('#web-trust-auto').check();h.locator('#auto-files').check();h.locator('#settings-close').click()
  h.locator('#create').click();h.locator('#room').wait_for();tab(h,'devices');h.locator('#copy-invite').click()
  link=h.evaluate('navigator.clipboard.readText()')
  g.goto(URL);assert g.locator('#remember-join').is_checked();g.locator('#settings-open').click();g.locator('#remember-join').uncheck();g.reload()
  assert not g.locator('#remember-join').is_checked()
  g.locator('#settings-open').click();g.locator('#remember-join').check();g.locator('#settings-close').click()
  g.goto(link);g.locator('#device').fill('Phone');assert g.locator('#remember-join').is_checked()
  join_room(g);h.get_by_text('Verified device ID',exact=False).wait_for(timeout=15000)
  h.get_by_role('button',name='Approve & remember').click()
  g.locator('#room').wait_for();ready(h);ready(g)
  g.get_by_text('Remembered device · auto-accept on',exact=True).wait_for(timeout=15000)
  g.locator('#leave').click();g.locator('#trusted-host-panel').wait_for(timeout=15000)
  h.locator('#leave').click();h.locator('#setup').wait_for()
  # New room/new secret, same stable host and guest identities, current PIN only.
  h.reload();h.locator('#device').wait_for();assert h.locator('#device').input_value()=='Laptop'
  h.locator('#create').click();h.locator('#room').wait_for();h.locator('#short-pair-details').wait_for()
  g.reload();g.locator('#trusted-host-panel').wait_for(timeout=15000)
  pin=fresh_pin(h);wrong='0000' if pin!='0000' else '0001'
  join_pin(g,wrong);g.locator('#setup').wait_for(timeout=15000)
  expect(g.locator('#notice')).to_contain_text('PIN',timeout=10000)
  assert h.locator('#requests .request').count()==0
  # Correct PIN and genuine guest proof cannot authorize an impersonated host.
  h.evaluate('window.corruptTrustedHostProof=true');join_pin(g,pin)
  g.locator('#setup').wait_for(timeout=15000)
  expect(g.locator('#notice')).to_contain_text('signature did not match',timeout=10000)
  assert not g.locator('#room').is_visible()
  h.evaluate('window.corruptTrustedHostProof=false');assert fresh_pin(h)==pin
  join_pin(g,pin);g.locator('#room').wait_for(timeout=15000);ready(g);ready(h)
  assert not g.locator('#pair-confirm').is_visible();assert h.locator('#requests .request').count()==0
  tab(g,'send');g.locator('#text').fill('PIN-only trusted encrypted text');g.locator('#send-text').click()
  tab(h,'transfers');h.locator('#transfers').get_by_text('PIN-only trusted encrypted text',exact=True).wait_for()
  print('New room remembered-host PIN join: wrong PIN rejected, forged host signature rejected, mutual verified login + encrypted text PASS',flush=True)
  g.locator('#leave').click();g.locator('#trusted-host-panel').wait_for()
  # Auto-join OFF keeps remembered PIN route but requires explicit approval.
  h.locator('#settings-open').click();h.locator('#web-trust-auto').uncheck();h.locator('#settings-close').click()
  join_pin(g,pin)
  h.get_by_text('Remembered identity verified. Approve this join?',exact=True).wait_for(timeout=15000)
  assert not g.locator('#room').is_visible()
  h.locator('#requests').get_by_role('button',name='Approve',exact=True).click()
  g.locator('#room').wait_for(timeout=15000);ready(g);ready(h)
  h.locator('#settings-open').click();h.locator('#auto-files').uncheck();h.locator('#settings-close').click()
  tab(g,'send');g.locator('#files').set_input_files({'name':'global-gate.bin','mimeType':'application/octet-stream','buffer':b'consent'});g.locator('#send-files').click()
  offer=h.locator('#transfers .transfer').filter(has_text='global-gate.bin')
  offer.get_by_role('button',name='Accept once',exact=True).wait_for()
  assert not offer.get_by_role('button',name='Always accept',exact=True).count()
  offer.get_by_role('button',name='Decline',exact=True).click()
  h.locator('#settings-open').click();h.locator('#web-trust-auto').check();h.locator('#auto-files').check();h.locator('#settings-close').click()
  g.locator('#leave').click();g.locator('#trusted-host-panel').wait_for()
  # Host can rotate the independent PIN without replacing remembered records.
  tab(h,'devices');h.locator('#trusted-pin-rotate').click()
  expect(h.locator('#trusted-room-pin')).not_to_have_text(pin,timeout=10000)
  changed=fresh_pin(h);join_pin(g,pin);g.locator('#setup').wait_for(timeout=15000)
  expect(g.locator('#notice')).to_contain_text('PIN',timeout=10000)
  join_pin(g,changed);g.locator('#room').wait_for(timeout=15000);ready(g);ready(h)
  g.locator('#leave').click();g.locator('#trusted-host-panel').wait_for()
  pin=changed
  tab(h,'devices');h.locator('#native-room-trust > summary').click();h.locator('#native-trust-room').get_by_role('button',name='Forget').click();h.locator('#native-trust-room').wait_for(state='hidden');assert fresh_pin(h)==pin
  join_pin(g,pin);g.locator('#setup').wait_for(timeout=15000)
  expect(g.locator('#notice')).to_contain_text('unavailable',timeout=10000)
  assert h.locator('#requests .request').count()==0
  print('Host Forget revokes stored PIN join capability PASS',flush=True)
  assert not errors,errors
  b.close()
finally:
 proc.terminate();proc.wait(timeout=10)
