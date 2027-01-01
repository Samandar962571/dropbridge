"""Browser smoke of LAN-first negotiation and timed online fallback.
A stub intentionally never connects. This checks signaling/configuration,
not the actual LAN or physical transfer rate.
"""
from ui_helpers import open_join,join_room
import os, subprocess, sys, time, urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright
ROOT=Path(__file__).resolve().parents[1]
PORT=18946;URL=f'http://127.0.0.1:{PORT}'
proc=subprocess.Popen([sys.executable,'server.py'],cwd=ROOT,env=dict(os.environ,PORT=str(PORT),STUN_URL='stun:example.invalid:3478'),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
try:
 for _ in range(100):
  try: urllib.request.urlopen(URL+'/health',timeout=.5);break
  except Exception:time.sleep(.1)
 else: raise RuntimeError('Server unavailable')
 with sync_playwright() as pw:
  b=pw.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,headless=True,args=['--no-sandbox','--disable-dev-shm-usage'])
  context=b.new_context(permissions=['clipboard-read','clipboard-write'])
  context.add_init_script("""window.testRTC=[];
  window.RTCPeerConnection=class {
    constructor(options){testRTC.push(options.iceServers);this.connectionState='connecting';this.iceConnectionState='checking';}
    createDataChannel(){return {readyState:'connecting',close(){}};}
    async createOffer(){return {type:'offer',sdp:'test-offer'};}
    async createAnswer(){return {type:'answer',sdp:'test-answer'};}
    async setLocalDescription(d){this.localDescription={...d,toJSON(){return d}};}
    async setRemoteDescription(d){this.remoteDescription=d;}
    async addIceCandidate(){}
    close(){this.connectionState='closed';}
  };""")
  host=context.new_page();guest=context.new_page()
  host.goto(URL);host.locator('#device').fill('Laptop');host.locator('#create').click()
  host.locator('#copy-invite').click()
  guest.goto(host.evaluate('navigator.clipboard.readText()'))
  guest.locator('#device').fill('Phone');join_room(guest)
  host.locator('#requests').get_by_role('button',name='Approve',exact=True).click()
  def wait_attempts(page,n):
   for _ in range(200):
    if page.evaluate('window.testRTC.length')>=n:return
    page.wait_for_timeout(100)
   raise AssertionError('Negotiation attempt missing')
  for p in (host,guest):
   wait_attempts(p,1)
   assert p.evaluate('testRTC[0]')==[]
  for p in (host,guest):
   wait_attempts(p,2)
   assert p.evaluate('testRTC[1]')==[{'urls':'stun:example.invalid:3478'}]
   assert p.locator('#state').inner_text()=='Online relay'
  print('LAN-first → STUN fallback, no false local label: PASS')
  b.close()
finally:
 proc.terminate();proc.wait()
