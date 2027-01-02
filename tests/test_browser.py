"""Real Chromium regression. Default demands WebRTC direct; relay-only for restricted networks."""
from ui_helpers import open_join,join_room,mock_save_dialog
import os, subprocess, sys, time, urllib.request, hashlib, re
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

ROOT=Path(__file__).resolve().parents[1]
PORT=18945;URL=f'http://127.0.0.1:{PORT}'
RELAY_ONLY=os.environ.get('DROPBRIDGE_RELAY_ONLY')=='1'
errors=[]
def wait_server():
 for _ in range(100):
  try:urllib.request.urlopen(URL+'/health',timeout=.5);return
  except Exception:time.sleep(.1)
 raise RuntimeError('server unavailable')
def create_peer(browser,label,mobile=False,relay=False,disk=False):
 c=browser.new_context(viewport={'width':390 if mobile else 1240,'height':844 if mobile else 850},is_mobile=mobile,has_touch=mobile,permissions=['clipboard-read','clipboard-write'],accept_downloads=True)
 if relay:c.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
 if mobile:c.add_init_script("Object.defineProperty(window,'showSaveFilePicker',{value:undefined})")
 # Desktop headless Chromium cannot display the OS save dialog. Exercise
 # the same writer and exact downloaded bytes with a simulated picker.
 if not mobile and not disk:mock_save_dialog(c)
 c.add_init_script('''(() => {
 const patch=(proto,prefix)=>{const original=proto.send;proto.send=function(value){
  const bytes=value instanceof ArrayBuffer?new Uint8Array(value):ArrayBuffer.isView(value)?new Uint8Array(value.buffer,value.byteOffset,value.byteLength):null;
  if(bytes&&bytes.length>prefix+21&&bytes[prefix]===0xD2&&new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength).getUint32(prefix+17)===5){
   if(window.dbCloseOne&&prefix===0){window.dbCloseOne=false;window.dbClosedTest=true;this.close();return}
   if(window.dbDropOne){window.dbDropOne=false;window.dbDroppedTest=true;return}
  }
  return original.call(this,value)
 }};
 patch(WebSocket.prototype,24);
 if(window.RTCDataChannel)patch(RTCDataChannel.prototype,0)
 })()''')
 if disk:
  # Simulate the user's picker choice with a REAL browser OPFS writable file handle.
  # This verifies streaming writes, not the OS native file-picker dialog.
  c.add_init_script("Object.defineProperty(window,'showSaveFilePicker',{value:async({suggestedName})=>{const root=await navigator.storage.getDirectory();return root.getFileHandle('test-'+suggestedName,{create:true})}})")
 p=c.new_page();p.on('pageerror',lambda e:errors.append(str(e)))
 p.goto(URL);p.locator('#device').fill(label)
 return c,p
def tab(p,view):
 loc=p.locator('#tab-'+view)
 if loc.is_visible():loc.click()
def join(h,p,label,link):
 p.goto(link);expect(p.locator("#code")).to_have_value(re.compile(r"^.{22}$"),timeout=20000);p.locator('#device').fill(label);join_room(p)
 tab(h,'devices');h.get_by_text(label+' wants to connect.').wait_for()
 h.locator('#requests .request').filter(has_text=label).get_by_role('button',name='Approve',exact=True).click()
 p.locator('#room').wait_for(state='visible')
def text_to(p,text):
 tab(p,'send');p.locator('#text').fill(text);p.locator('#text').press('Enter');expect(p.locator("#text")).to_have_value("",timeout=20000)
def choose_file(p,name,data):
 tab(p,'send');p.locator('#files').set_input_files({'name':name,'mimeType':'application/octet-stream','buffer':data});p.locator('#send-files').click()
def row(p,name):return p.locator('#transfers .transfer').filter(has_text=name)
def download_file(p,name,data,choice='Accept once'):
 tab(p,'transfers')
 r=row(p,name);r.wait_for()
 if choice:r.get_by_role('button',name=choice,exact=True).click()
 a=r.get_by_text('Download file');a.wait_for(timeout=120000 if len(data)>50*1024*1024 else 60000)
 with p.expect_download() as info:a.click()
 assert info.value.path().read_bytes()==data
 return r
def select(p,label):
 tab(p,'send');p.locator('#none').click();p.locator('#recipient-list label').filter(has_text=label).locator('input').check()
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
try:
 wait_server()
 with sync_playwright() as pw:
  browser=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--allow-loopback-in-peer-connection','--disable-features=WebRtcHideLocalIpsWithMdns'])
  _,h=create_peer(browser,'Laptop')
  assert h.evaluate("document.documentElement.dataset.theme")=='light'
  h.locator('#theme-toggle').click();h.reload();h.locator('#theme-toggle').wait_for()
  assert h.evaluate("document.documentElement.dataset.theme")=='dark'
  h.locator('#device').fill('Laptop');h.locator('#theme-toggle').click()
  h.locator('#create').click();h.locator('#room').wait_for();h.locator('#qr img').wait_for()
  h.locator('#copy-invite').click();link=h.evaluate('navigator.clipboard.readText()')
  assert link.startswith(URL+'/#join=')
  _,b=create_peer(browser,'Phone',True,relay=RELAY_ONLY);join(h,b,'Phone',link)
  tab(b,'devices')
  route=re.compile('Encrypted relay ready') if RELAY_ONLY else re.compile('Local direct|Online direct|Direct route unverified|Direct • encrypted')
  h.locator('.route-label').filter(has_text=route).first.wait_for(timeout=30000);b.locator('.route-label').filter(has_text=route).first.wait_for(timeout=30000)
  if RELAY_ONLY:assert h.locator('#state').inner_text()=='Online relay'
  print('QR approval and '+('relay-only' if RELAY_ONLY else 'real WebRTC direct'),flush=True)
  _,c=create_peer(browser,'Relay PC',relay=True,disk=True)
  h.locator('#short-pair-code').wait_for()
  short=h.locator('#short-pair-code').inner_text();pin=h.locator('#short-pair-pin').inner_text();assert len(short)==4 and len(pin)==4 and pin.isdigit()
  open_join(c);c.locator('#code').fill(short);c.locator('#pair-pin').fill(pin);join_room(c)
  c.locator('#pair-confirm .pair-code').wait_for()
  host_req=h.locator('#requests .request').filter(has_text='Relay PC')
  host_req.locator('.pair-code').wait_for()
  assert c.locator('#pair-confirm .pair-code').inner_text()==host_req.locator('.pair-code').inner_text()
  assert not c.locator('#room').is_visible()
  host_req.get_by_role('button',name='Codes match — approve',exact=True).click()
  assert not c.locator('#room').is_visible()
  c.locator('#pair-confirm').get_by_role('button',name='Codes match',exact=True).click()
  c.locator('#room').wait_for()
  print('Short code + matching SAS + both-device consent: PASS',flush=True)
  h.locator('#peer-list .peer').filter(has_text='Relay PC').get_by_text('Encrypted relay ready').wait_for(timeout=15000)
  h.locator('#recipient-list input:enabled').nth(1).wait_for()
  # Desktop transfers are truly alongside sending, and mobile tabs fit.
  assert h.locator('#transfers-panel').bounding_box()['x']>h.locator('#send-panel').bounding_box()['x']
  assert h.locator('#transfers-panel').bounding_box()['y']<h.locator('#send-panel').bounding_box()['y']+100
  assert b.evaluate('document.documentElement.scrollWidth<=innerWidth')
  b.locator('#theme-toggle').click();assert b.evaluate("document.documentElement.dataset.theme")=='dark'
  h.locator('#all').click();text_to(h,'https://example.org/game-room')
  tab(b,'transfers');b.get_by_text('https://example.org/game-room',exact=True).wait_for()
  c.get_by_text('https://example.org/game-room',exact=True).wait_for()
  b.locator('#transfers').get_by_role('button',name='Copy').click()
  assert b.evaluate('navigator.clipboard.readText()')=='https://example.org/game-room'
  select(h,'Phone');text_to(h,'Phone only secret');tab(b,'transfers');b.get_by_text('Phone only secret',exact=True).wait_for()
  assert not c.get_by_text('Phone only secret',exact=True).count()
  print('Theme + desktop dashboard + mobile tabs + selected broadcast: PASS',flush=True)
  # Sender auto-send is a separate opt-in. Off means draft only, even
  # while connected. On sends just the new attachment to selected peer;
  # group bystanders must never see it.
  h.locator('#settings-open').click();assert not h.locator('#auto-send').is_checked();h.locator('#settings-close').click()
  h.locator('#files').set_input_files({'name':'manual-draft.bin','mimeType':'application/octet-stream','buffer':b'manual'})
  h.wait_for_timeout(350)
  assert not row(b,'manual-draft.bin').count() and row(h,'manual-draft.bin').count()==0
  h.locator('#send-files').click();download_file(b,'manual-draft.bin',b'manual')
  row(h,'manual-draft.bin').get_by_text('Delivered ✓',exact=False).wait_for()
  h.locator('#settings-open').click();h.locator('#auto-send').check();h.locator('#settings-close').click()
  select(h,'Phone')
  h.locator('#files').set_input_files({'name':'auto-pick.bin','mimeType':'application/octet-stream','buffer':b'auto picker'})
  download_file(b,'auto-pick.bin',b'auto picker')
  row(h,'auto-pick.bin').get_by_text('Delivered ✓',exact=False).wait_for()
  assert not row(c,'auto-pick.bin').count()
  h.evaluate("""()=>{const dt=new DataTransfer();dt.items.add(new File(['drop payload'],'auto-drop.bin'));document.querySelector('#dropzone').dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:dt}))}""")
  download_file(b,'auto-drop.bin',b'drop payload');row(h,'auto-drop.bin').get_by_text('Delivered ✓',exact=False).wait_for()
  assert not row(c,'auto-drop.bin').count()
  h.locator('#settings-open').click();h.locator('#auto-send').uncheck();h.locator('#settings-close').click()
  print('Auto-send defaults off; attachment/drop opt-in only to selected verified peer: PASS',flush=True)
  # Receiver can explicitly authorize ordinary files for this room.
  data_chat_preauth=b'ordinary transfer' * 500
  select(h,'Phone');choose_file(h,'preauthorized.bin',data_chat_preauth);download_file(b,'preauthorized.bin',data_chat_preauth,'Always accept')
  row(h,'preauthorized.bin').get_by_text('Delivered ✓',exact=False).wait_for()
  # The chat has independent conversations, unread count, receipt and back view;
  # chat traffic never becomes a transfer card.
  n=h.locator('#transfers .transfer').count()
  h.locator('#chat-open').click();h.locator('#chat-input').fill('Hello everyone');h.locator('#chat-input').press('Enter')
  b.locator('#chat-unread').wait_for();c.locator('#chat-unread').wait_for()
  assert h.locator('#chat-input').input_value()==''
  b.locator('#chat-open').click();b.locator('#chat-messages').get_by_text('Hello everyone',exact=True).wait_for()
  c.locator('#chat-open').click();c.locator('#chat-messages').get_by_text('Hello everyone',exact=True).wait_for()
  h.locator('#chat-messages').get_by_text('Delivered ✓',exact=False).wait_for()
  # Acknowledgments and subsequent messages must not rebuild the existing
  # chat DOM, which would invalidate selections and multiply rendering work.
  h.evaluate("document.querySelector('#chat-messages .chat-message').dataset.retained='yes'")
  h.locator('#chat-input').fill('Another group message');h.locator('#chat-send').click()
  c.locator('#chat-messages').get_by_text('Another group message',exact=True).wait_for()
  h.locator('#chat-messages').get_by_text('Another group message',exact=True).wait_for()
  assert h.locator('#chat-messages .chat-message').first.get_attribute('data-retained')=='yes'
  h.locator('#chat-target').select_option(label='Phone')
  h.locator('#chat-input').fill('Private chat test');h.locator('#chat-send').click()
  b.locator('#chat-target option').filter(has_text='Laptop (1 new)').wait_for(state='attached');b.locator('#chat-target').select_option(label='Laptop (1 new)')
  b.locator('#chat-messages').get_by_text('Private chat test',exact=True).wait_for()
  assert not c.locator('#chat-messages').get_by_text('Private chat test',exact=True).count()
  assert not b.locator('#chat-messages .chat-sender').count(), 'Direct chat must not repeat sender names'
  assert c.locator('#chat-messages .chat-sender').count(), 'Group chat labels retained'
  composer_before=b.locator('.chat-compose').bounding_box()['y']
  h.locator('#chat-input').fill('Display long message\n' * 36);h.locator('#chat-send').click()
  b.locator('#chat-messages').get_by_text('Display long message',exact=False).wait_for()
  assert abs(b.locator('.chat-compose').bounding_box()['y']-composer_before)<3,'Composer must remain anchored'

  assert h.locator('#transfers .transfer').count()==n
  attachment=b'chat explicit approval' * 3000
  h.locator('#chat-files').set_input_files({'name':'chat-approved.bin','mimeType':'application/octet-stream','buffer':attachment})
  h.locator('#chat-file-draft').wait_for()
  assert not b.locator('#chat-messages .chat-message').filter(has_text='chat-approved.bin').count()
  h.locator('#chat-send').click()
  offer=b.locator('#chat-messages .chat-message').filter(has_text='chat-approved.bin')
  offer.get_by_role('button',name='Accept once',exact=True).wait_for(timeout=30000)
  assert offer.get_by_role('button',name='Always accept (this session)',exact=True).count()
  assert not offer.get_by_role('link',name='Download file',exact=False).count()
  b.wait_for_timeout(600)
  assert offer.get_by_role('button',name='Accept once',exact=True).is_visible(), 'Chat file must not autoaccept'
  offer.get_by_role('button',name='Always accept (this session)',exact=True).click()
  download=offer.get_by_role('link',name='Download file',exact=False)
  download.wait_for(timeout=60000)
  with b.expect_download() as info:download.click()
  assert info.value.path().read_bytes()==attachment
  assert not c.locator('#chat-messages').get_by_text('chat-approved.bin',exact=False).count()
  h.locator('#chat-back').click();h.locator('#settings-open').click();h.locator('#auto-send').check();h.locator('#settings-close').click();h.locator('#chat-open').click()
  h.locator('#chat-files').set_input_files({'name':'chat-session-next.bin','mimeType':'application/octet-stream','buffer':attachment})
  offer2=b.locator('#chat-messages .chat-message').filter(has_text='chat-session-next.bin')
  download2=offer2.get_by_role('link',name='Download file',exact=False)
  download2.wait_for(timeout=60000)
  with b.expect_download() as info:download2.click()
  assert info.value.path().read_bytes()==attachment
  assert not offer2.get_by_role('button',name='Accept once',exact=True).count()
  # A private-chat grant does not extend to Everyone or another sender.
  h.locator('#chat-target').select_option(label='Everyone in room')
  b.locator('#chat-target').select_option(label='Everyone in room')
  h.locator('#chat-files').set_input_files({'name':'chat-other-scope.bin','mimeType':'application/octet-stream','buffer':b'scope only'})
  offer3=b.locator('#chat-messages .chat-message').filter(has_text='chat-other-scope.bin')
  offer3.get_by_role('button',name='Accept once',exact=True).wait_for()
  offer3.get_by_role('button',name='Decline',exact=True).click()
  c.locator('#chat-messages .chat-message').filter(has_text='chat-other-scope.bin').get_by_role('button',name='Decline',exact=True).click()

  for p in (h,b,c):p.locator('#chat-back').click()
  h.locator('#settings-open').click();h.locator('#auto-send').uncheck();h.locator('#settings-close').click()
  assert h.locator('#room').is_visible()
  tab(b,'devices');b.get_by_role('button',name='Revoke auto-accept').click()
  print('Chat attachment explicit approval despite room trust, bytes exact; direct labels and pinned composer: PASS',flush=True)
  print('Chat group + direct + unread + delivery + separate inbox + back: PASS',flush=True)
  # A 4 MiB file traverses over 85 binary chunks; 64/24 chunk in-flight window.
  data=bytes(range(256))*16384
  start=time.monotonic();choose_file(h,'large.bin',data);download_file(b,'large.bin',data)
  elapsed=time.monotonic()-start
  row(h,'large.bin').get_by_text('Delivered ✓',exact=False).wait_for()
  print(f'Binary file 4 MiB byte-exact, including browser acceptance/download: {elapsed:.2f}s',flush=True)
  if not RELAY_ONLY and os.environ.get('DROPBRIDGE_SKIP_LARGE')!='1':
   # Match the user's ~85 MiB phone-to-PC case without Playwright's
   # 50 MB in-memory upload limit. Verify the entire file after download.
   import tempfile
   select(b,'Laptop')
   large=bytes(range(256))*(85*1024*1024//256)
   with tempfile.TemporaryDirectory() as tmp:
    upload=Path(tmp)/'direct-85mib.bin';upload.write_bytes(large)
    tab(b,'send');b.locator('#files').set_input_files(str(upload));b.locator('#send-files').click()
    download_file(h,'direct-85mib.bin',large)
    assert 'Server relay' not in row(h,'direct-85mib.bin').inner_text()
    row(b,'direct-85mib.bin').get_by_text('Delivered ✓',exact=False).wait_for(timeout=120000)
   print('85 MiB direct exact phone-to-PC file: PASS',flush=True)
  # Deliberately lose a binary chunk. No bytes are duplicated: receiver reports
  # its authenticated contiguous prefix and sender resumes without new acceptance.
  h.evaluate('window.dbDropOne=true')
  choose_file(h,'recovery.bin',data);download_file(b,'recovery.bin',data)
  assert h.evaluate('window.dbDroppedTest===true')
  row(h,'recovery.bin').get_by_text('recovered',exact=False).wait_for(timeout=30000)
  print('Dropped chunk: automatic prefix recovery, byte-exact file PASS',flush=True)
  if not RELAY_ONLY:
   h.evaluate('window.dbCloseOne=true')
   choose_file(h,'link-failure.bin',data);download_file(b,'link-failure.bin',data)
   assert h.evaluate('window.dbClosedTest===true')
   row(h,'link-failure.bin').get_by_text('recovered',exact=False).wait_for(timeout=30000)
   print('Direct channel closed mid-file: recovered via permitted route PASS',flush=True)
  # Consent is per sender, not blanket acceptance. First opt in, then auto-accept.
  choose_file(h,'trust.bin',b'private consent test');download_file(b,'trust.bin',b'private consent test','Always accept')
  choose_file(h,'automatic.bin',b'auto within room');download_file(b,'automatic.bin',b'auto within room',None)
  tab(b,'devices');b.get_by_text('Auto-accept on (this room)').wait_for()
  b.get_by_role('button',name='Revoke auto-accept').click()
  choose_file(h,'manual-again.bin',b'manual');tab(b,'transfers')
  row(b,'manual-again.bin').get_by_role('button',name='Accept once').wait_for()
  row(b,'manual-again.bin').get_by_role('button',name='Decline').click()
  row(h,'manual-again.bin').get_by_text('Declined',exact=True).wait_for()
  choose_file(h,'cancel.bin',b'cancel');tab(b,'transfers');row(b,'cancel.bin').get_by_role('button',name='Accept once').wait_for()
  row(h,'cancel.bin').get_by_role('button',name='Cancel').click();row(b,'cancel.bin').get_by_text('Cancelled',exact=True).wait_for()
  choose_file(h,'empty.bin',b'');download_file(b,'empty.bin',b'')
  select(h,'Relay PC');choose_file(h,'disk.bin',data)
  row(c,'disk.bin').get_by_role('button',name='Save to disk',exact=True).click()
  row(c,'disk.bin').get_by_text('Saved to disk ✓',exact=False).wait_for(timeout=60000)
  expected=hashlib.sha256(data).hexdigest()
  digest=c.evaluate("""async()=>{const dir=await navigator.storage.getDirectory();const handle=await dir.getFileHandle('test-disk.bin');const f=await handle.getFile();const hex=Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',await f.arrayBuffer())), b=>b.toString(16).padStart(2,'0')).join('');await dir.removeEntry('test-disk.bin');return hex}""")
  assert digest==expected
  print('Always accept / revoke / decline / zero byte / actual OPFS disk stream: PASS',flush=True)
  if RELAY_ONLY and os.environ.get('DROPBRIDGE_SKIP_LARGE')!='1':
   select(h,'Phone')
   fifty=bytes(range(256))*(50*1024*1024//256)
   import tempfile
   with tempfile.TemporaryDirectory() as tmp:
    upload=Path(tmp)/'relay-50mib.bin';upload.write_bytes(fifty)
    tab(h,'send');h.locator('#files').set_input_files(str(upload));h.locator('#send-files').click()
    download_file(b,'relay-50mib.bin',fifty)
    row(h,'relay-50mib.bin').get_by_text('Delivered ✓',exact=False).wait_for()
   print('50 MiB exact relay file: PASS',flush=True)

  select(b,'Laptop');text_to(b,'Phone to laptop');h.get_by_text('Phone to laptop',exact=True).wait_for()
  # 900px layout: transfers remain visible at the right.
  h.set_viewport_size({'width':900,'height':850})
  assert h.locator('#transfers-panel').is_visible()
  assert h.evaluate('document.documentElement.scrollWidth<=innerWidth')
  h.set_viewport_size({'width':1240,'height':850});h.locator('#theme-toggle').click();h.wait_for_timeout(200)
  h.screenshot(path=str(ROOT/'desktop-v11-preview.png'),full_page=False)
  tab(b,'transfers');b.screenshot(path=str(ROOT/'mobile-v11-preview.png'),full_page=False)
  h.locator('#peer-list .peer').filter(has_text='Relay PC').get_by_role('button',name='Remove').click()
  c.locator('#setup').wait_for();h.locator('#leave').click();b.locator('#setup').wait_for()
  # Rejoining a new room must not inherit the old chat-session grant.
  assert b.locator('#device').input_value()=='Phone'
  h.locator('#create').click();h.locator('#room').wait_for();h.locator('#copy-invite').click();new_link=h.evaluate('navigator.clipboard.readText()')
  join(h,b,'Phone',new_link)
  h.locator('.route-label').filter(has_text=route).first.wait_for(timeout=30000);h.locator('#chat-open').click();h.locator('#chat-target').select_option(label='Phone')
  b.locator('#chat-open').click();b.locator('#chat-target').select_option(label='Laptop')
  h.locator('#chat-files').set_input_files({'name':'new-session-consent.bin','mimeType':'application/octet-stream','buffer':b'new session'})
  h.locator('#chat-file-draft-send').click()
  new_offer=b.locator('#chat-messages .chat-message').filter(has_text='new-session-consent.bin')
  new_offer.get_by_role('button',name='Accept once',exact=True).wait_for();new_offer.get_by_role('button',name='Decline',exact=True).click()
  assert not errors,errors
  print('Room revocation, persistent device name and chat consent reset across rooms: PASS',flush=True)
  browser.close()
finally:
 proc.terminate();proc.wait()
