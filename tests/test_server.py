import asyncio, json, hashlib, unittest, sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from aiohttp.test_utils import TestClient, TestServer
from aiohttp import WSServerHandshakeError, WSMsgType
from server import make_app, ROOMS

class RoomTests(unittest.IsolatedAsyncioTestCase):
 async def asyncSetUp(self):
  self.client=TestClient(TestServer(make_app()));await self.client.start_server()
  self.origin=str(self.client.make_url('/')).rstrip('/')
  self.sockets=[]
 async def asyncTearDown(self):
  for s in self.sockets:await s.close()
  await self.client.close()
 async def socket(self,kind,room,name):
  s=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(s)
  await s.send_json({'t':kind,'room':room,'name':name,'v':2});return s
 async def message(self,s,kind):
  for _ in range(10):
   m=await s.receive(timeout=2)
   self.assertEqual(m.type,WSMsgType.TEXT)
   d=json.loads(m.data)
   if d['t']==kind:return d
  self.fail(f'No {kind}')
 async def test_approval_and_target_isolation(self):
  room='a'*64;h=await self.socket('create',room,'Host')
  hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  a=await self.socket('join',room,'Guest A');aid=(await self.message(a,'pending'))['id'];await self.message(h,'request')
  # An unapproved peer cannot inject data, approve itself, or discover member list.
  await a.send_json({'t':'relay','to':hid,'payload':'unapproved'})
  await a.send_bytes(hid.encode()+bytes([0xD2])+b'x'*50)
  await a.send_json({'t':'approve','to':aid})
  with self.assertRaises(asyncio.TimeoutError):await h.receive(timeout=.15)
  await h.send_json({'t':'approve','to':aid});await self.message(a,'welcome')
  await self.message(a,'roster');await self.message(h,'roster')
  b=await self.socket('join',room,'Guest B');bid=(await self.message(b,'pending'))['id'];await self.message(h,'request')
  await h.send_json({'t':'approve','to':bid});await self.message(b,'welcome');await self.message(b,'roster');await self.message(a,'roster');await self.message(h,'roster')
  await h.send_json({'t':'relay','to':aid,'payload':'ciphertext-only'})
  d=await self.message(a,'relay');self.assertEqual(d,{'t':'relay','from':hid,'payload':'ciphertext-only'})
  ciphertext=bytes([0xD2])+b'x'*100
  await h.send_bytes(aid.encode()+ciphertext)
  frame=await a.receive(timeout=2);self.assertEqual(frame.type, WSMsgType.BINARY);self.assertEqual(frame.data,hid.encode()+ciphertext)
  with self.assertRaises(asyncio.TimeoutError):await b.receive(timeout=.15)
  z=await self.socket('create','b'*64,'Other room');zid=(await self.message(z,'welcome'))['id'];await self.message(z,'roster')
  await a.send_json({'t':'relay','to':zid,'payload':'cross-room'})
  await a.send_bytes(zid.encode()+ciphertext)
  with self.assertRaises(asyncio.TimeoutError):await z.receive(timeout=.15)
  await a.send_json({'t':'kick','to':hid})
  await h.send_json({'t':'kick','to':aid});await self.message(a,'ended');await a.close()
  await self.message(b,'roster')
  await h.send_json({'t':'leave'});await self.message(b,'ended')
 async def test_bad_origin_invalid_room_and_health(self):
  with self.assertRaises(WSServerHandshakeError):await self.client.ws_connect('/ws',headers={'Origin':'https://untrusted.example'})
  s=await self.socket('join','invalid','test')
  self.assertEqual((await self.message(s,'error'))['message'],'Invalid room')
  old=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(old)
  await old.send_json({'t':'create','room':'e'*64,'name':'old'})
  self.assertIn('Refresh',(await self.message(old,'error'))['message'])
  r=await self.client.get('/health');self.assertEqual((await r.json())['version'],'1.1.0')
  r=await self.client.get('/');self.assertIn("frame-ancestors 'none'",r.headers['Content-Security-Policy'])
  self.assertEqual(r.headers['Cache-Control'],'no-store')

if __name__=='__main__':unittest.main()
