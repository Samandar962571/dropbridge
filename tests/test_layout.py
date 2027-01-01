"""Standalone Chromium layout/consent regression. Run: python tests/test_layout.py."""
from ui_helpers import open_join,join_room
import os,time,subprocess,sys,urllib.request,tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright
root=Path(__file__).resolve().parents[1]
preview=Path(os.environ.get('DROPBRIDGE_LAYOUT_PREVIEWS',tempfile.mkdtemp(prefix='dropbridge-layout-')));preview.mkdir(parents=True,exist_ok=True)
port=int(os.environ.get('DROPBRIDGE_LAYOUT_PORT','18946'))
url=f'http://127.0.0.1:{port}/'
def visible(p,id): return p.locator('#'+id).is_visible()
def box(p,id): return p.locator('#'+id).bounding_box()
def no_x_overflow(p): return p.evaluate('document.documentElement.scrollWidth<=innerWidth')
def make_page(b,width,height,mobile=False):
  ctx=b.new_context(viewport={'width':width,'height':height},is_mobile=mobile,has_touch=mobile,permissions=['clipboard-read','clipboard-write'])
  ctx.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
  p=ctx.new_page();p.goto(url);return p

def main():
 proc=subprocess.Popen([sys.executable,'server.py'],cwd=root,env=dict(os.environ,PORT=str(port),STUN_URL=''),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
 try:
  for _ in range(100):
   try:urllib.request.urlopen(url+'health',timeout=.5);break
   except Exception:time.sleep(.1)
  with sync_playwright() as pw:
   b=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu'])
   h=make_page(b,1280,900);h.locator('#device').fill('Laptop');h.locator('#create').click();h.locator('#room').wait_for();h.locator('#qr img').wait_for()
   h.locator('#qr-toggle').click();assert not visible(h,'qr') and h.locator('#qr-toggle').get_attribute('aria-expanded')=='false'
   h.locator('#qr-toggle').click();assert visible(h,'qr') and h.locator('#qr-toggle').get_attribute('aria-expanded')=='true'
   assert not visible(h,'room-nav')
   assert box(h,'transfers-panel')['x'] > box(h,'send-panel')['x'] > box(h,'devices-panel')['x']
   assert no_x_overflow(h)
   h.locator('#copy-invite').click();link=h.evaluate('navigator.clipboard.readText()')
   p=make_page(b,390,844,True);p.goto(link);p.wait_for_function("document.getElementById('code').value.length===22");p.locator('#device').fill('Phone');join_room(p)
   h.locator('#requests .request').get_by_role('button',name='Approve',exact=True).click()
   p.locator('#room').wait_for()
   p.locator('#tab-devices').click();p.get_by_text('Encrypted relay ready').wait_for()
   assert visible(p,'room-nav') and visible(p,'devices-panel') and not visible(p,'send-panel') and not visible(p,'transfers-panel')
   p.locator('#tab-send').click()
   assert visible(p,'send-panel') and not visible(p,'devices-panel')
   assert no_x_overflow(p)
   p.locator('#workspace-mode').select_option('clipboard')
   assert visible(p,'send-text') and not visible(p,'dropzone') and not visible(p,'send-files')
   p.locator('#workspace-mode').select_option('normal');assert visible(p,'dropzone')
   h.locator('#text').fill('Demo link: hello from Laptop');h.locator('#send-text').click()
   p.locator('#transfers-panel').wait_for()
   p.locator('#inbox-jump').click()
   assert visible(p,'transfers-panel') and not visible(p,'send-panel')
   assert p.locator('#tab-transfers').get_attribute('aria-selected')=='true'
   p.get_by_text('Demo link: hello from Laptop').wait_for()
   assert not visible(p,'transfers-count')
   p.wait_for_timeout(250)
   p.screenshot(path=str(preview/'mobile-inbox.png'))
   p.locator('#tab-send').click();p.locator('#theme-toggle').click()
   assert p.evaluate('document.documentElement.dataset.theme')=='dark'
   assert no_x_overflow(p)
   p.wait_for_timeout(300)
   p.screenshot(path=str(preview/'mobile-send-dark.png'))
   h.locator('#files').set_input_files({'name':'demo-file.bin','mimeType':'application/octet-stream','buffer':b'demo'*4096})
   h.locator('#send-files').click()
   offer=p.locator('#transfers .transfer').filter(has_text='demo-file.bin')
   offer.get_by_role('button',name='Accept once').wait_for()
   assert visible(p,'transfers-panel') and not visible(p,'send-panel')
   offer.get_by_role('button',name='Always accept').wait_for()
   offer.get_by_role('button',name='Decline').wait_for()
   p.wait_for_timeout(200)
   p.screenshot(path=str(preview/'mobile-file-offer.png'))
   offer.get_by_role('button',name='Always accept').click()
   offer.get_by_text('Download file').wait_for()
   p.locator('#clear-finished').click()
   assert offer.get_by_text('Download file').is_visible(), 'Clearing finished items must preserve received files'
   assert not p.get_by_text('Demo link: hello from Laptop',exact=True).count()
   offer.get_by_role('button',name='Discard').click()
   p.locator('#clear-finished').click();assert not offer.count()

   p.locator('#tab-devices').click()
   p.get_by_role('button',name='Revoke auto-accept').wait_for()
   p.screenshot(path=str(preview/'mobile-trusted-device.png'))
   p.get_by_role('button',name='Revoke auto-accept').click()
   h.locator('#text').fill('Second message');h.locator('#send-text').click()
   h.locator('#transfers .transfer').first.wait_for()
   h.screenshot(path=str(preview/'desktop-1280.png'))
   h.set_viewport_size({'width':900,'height':840})
   h.locator('#tab-send').click()
   assert visible(h,'transfers-panel') and visible(h,'send-panel') and not visible(h,'devices-panel')
   assert box(h,'transfers-panel')['x']>box(h,'send-panel')['x']
   assert no_x_overflow(h)
   h.screenshot(path=str(preview/'desktop-900.png'),full_page=True)
   h.locator('#tab-devices').click();assert visible(h,'devices-panel') and visible(h,'transfers-panel') and not visible(h,'send-panel')
   h.locator('#inbox-jump').click();assert visible(h,'devices-panel') and visible(h,'transfers-panel')
   h.screenshot(path=str(preview/'desktop-900-devices.png'),full_page=True)
   p.locator('#tab-send').click()
   p.set_viewport_size({'width':320,'height':720})
   assert no_x_overflow(p)
   p.locator('#tab-devices').click();assert visible(p,'devices-panel') and no_x_overflow(p)
   p.locator('#leave').click();p.locator('#setup').wait_for()
   assert not visible(p,'room-nav')
   p.reload();assert p.locator('#device').input_value()=='Phone'
   print('Integrated V1.1 desktop 1280 & 900 right side, mobile 390/320 tabs and auto-opening inbox, receiver consent, trusted device revoke, theme and leave: PASS')
   h.locator('#leave').click()
   b.close()
 finally:proc.terminate();proc.wait()

if __name__ == "__main__":
 main()
