"""Bounded LAN discovery: ticket validation and real loopback UDP→WebSocket.
Loopback test overrides the private-subnet adapter check solely in its fixture;
production never accepts loopback or public addresses for discovery.
"""
import asyncio
import ipaddress
import json
import socket
import sys
import time
import unittest
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from aiohttp import ClientSession, TCPConnector
from aiohttp.test_utils import TestClient, TestServer
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives import serialization
import base64
from desktop.nearby import NearbyBroker, PORT, TICKET, wire, parse, permitted
from server import make_app, ServerState

ROOM = "b"*64
NONCE = "x"*22
QUERY = wire({"v":1,"t":"query","nonce":NONCE})

def public_key():
    key=ec.generate_private_key(ec.SECP256R1()).public_key()
    raw=key.public_bytes(serialization.Encoding.X962,serialization.PublicFormat.UncompressedPoint)
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


class BrokerTests(unittest.TestCase):
    def setUp(self):
        self.rooms={ROOM:{"id":ROOM,"host":"host","members":{"host":{"name":"Laptop"}}}}
        with patch("desktop.nearby.network_for",return_value=ipaddress.IPv4Network("192.168.3.0/24")):
            self.broker=NearbyBroker("192.168.3.8",self.rooms.get)
        self.broker.transport=object()

    def offer(self, address="192.168.3.9"):
        return parse(self.broker.offer(QUERY,(address,40200)))

    def test_visibility_tickets_bound_and_single_use(self):
        self.assertIsNone(self.broker.offer(QUERY,("192.168.3.9",40200)))
        self.assertTrue(self.broker.set_visible(True,ROOM))
        d=self.offer()
        self.assertEqual(set(d),{"v","t","nonce","name","ticket"})
        self.assertEqual(d["name"],"Laptop")
        self.assertEqual(d["nonce"],NONCE)
        self.assertRegex(d["ticket"],TICKET)
        self.assertNotIn(ROOM,str(d))
        self.assertIsNone(self.broker.consume(d["ticket"],"192.168.3.10"))
        self.assertIsNone(self.broker.consume(d["ticket"],"8.8.8.8"))
        self.assertEqual(self.broker.consume(d["ticket"],"192.168.3.9"),self.rooms[ROOM])
        self.assertIsNone(self.broker.consume(d["ticket"],"192.168.3.9"))

    def test_reject_non_private_wrong_subnet_query_and_rate_limit(self):
        self.broker.set_visible(True,ROOM)
        for bad in [b"",b"x"*513,b'{"t":"query"}',wire({"v":1,"t":"query","nonce":NONCE,"redirect":"8.8.8.8"}),wire({"v":1,"t":"query","nonce":"bad"})]:
            self.assertIsNone(self.broker.offer(bad,("192.168.3.9",40200)))
        for bad in ["8.8.8.8","192.168.4.9","127.0.0.1","192.168.3.0","192.168.3.255","192.168.3.8"]:
            self.assertIsNone(self.broker.offer(QUERY,(bad,40200)))
        self.assertIsNone(self.broker.offer(QUERY,("192.168.3.9",53)))
        for _ in range(5):self.assertIsNotNone(self.offer())
        self.assertIsNone(self.broker.offer(QUERY,("192.168.3.9",40200)))

    def test_expiration_and_closed_room(self):
        self.broker.set_visible(True,ROOM)
        d=self.offer()
        old=self.broker.tickets[d["ticket"]]
        self.broker.tickets[d["ticket"]]=(old[0],time.monotonic()-1,old[2])
        self.assertIsNone(self.broker.consume(d["ticket"],old[0]))
        d=self.offer()
        self.broker.set_visible(False)
        self.assertIsNone(self.broker.consume(d["ticket"],"192.168.3.9"))
        self.broker.set_visible(True,ROOM)
        d=self.offer()
        self.rooms.clear()
        self.assertIsNone(self.broker.consume(d["ticket"],"192.168.3.9"))
        self.assertFalse(self.broker.tickets)


class WireTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        state=ServerState()
        with patch("desktop.nearby.network_for",return_value=ipaddress.IPv4Network("127.0.0.0/8")):
            self.broker=NearbyBroker("127.0.0.1",state.rooms.get)
        # Test-only simulated local private network using two loopback sources.
        self.broker.allowed=lambda ip:ip in ("127.0.0.1","127.0.0.2")
        self.server=TestServer(make_app(nearby_broker=self.broker,state=state))
        self.host_client=TestClient(self.server)
        await self.host_client.start_server()
        self.origin=str(self.host_client.make_url("/")).rstrip("/")
        self.guest_client=ClientSession(connector=TCPConnector(local_addr=("127.0.0.2",0)))
        self.websockets=[]
        self.assertTrue(await self.broker.start())

    async def asyncTearDown(self):
        self.broker.close()
        for ws in self.websockets:await ws.close()
        await self.guest_client.close()
        await self.host_client.close()

    async def guest(self):
        ws=await self.guest_client.ws_connect(self.origin+"/ws",headers={"Origin":self.origin})
        self.websockets.append(ws)
        return ws

    async def query(self, timeout=1):
        sock=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
        try:
            sock.bind(("127.0.0.2",0));sock.setblocking(False)
            loop=asyncio.get_running_loop()
            await loop.sock_sendto(sock,QUERY,("127.0.0.1",PORT))
            data,src=await asyncio.wait_for(loop.sock_recvfrom(sock,513),timeout)
            self.assertEqual(src[0],"127.0.0.1")
            return parse(data)
        finally:sock.close()

    async def message(self,ws,kind):
        for _ in range(8):
            msg=await ws.receive_json(timeout=2)
            if msg["t"]==kind:return msg
        self.fail("Missing "+kind)

    async def test_nearby_join_requires_accept_and_ready(self):
        rogue=await self.guest()
        await rogue.send_json({"t":"create","room":"a"*64,"name":"Rogue","v":4})
        self.assertEqual((await self.message(rogue,"error"))["message"],"Unable to create room. Try again.")
        host=await self.host_client.ws_connect("/ws",headers={"Origin":self.origin})
        self.websockets.append(host)
        await host.send_json({"t":"create","room":ROOM,"name":"My laptop","v":4})
        hid=(await self.message(host,"welcome"))["id"]
        await self.message(host,"roster")
        with self.assertRaises(asyncio.TimeoutError):await self.query(.1)
        self.broker.set_visible(True,ROOM)
        offer=await self.query()
        self.assertEqual(offer["name"],"My laptop")
        hello={"t":"join-nearby","ticket":offer["ticket"],"pub":public_key(),"name":"Phone","v":4,"resume":True}
        for invalid in ("invalid","B"+"a"*86):
            bad=await self.guest()
            await bad.send_json({**hello,"pub":invalid})
            self.assertIn("expired",(await self.message(bad,"error"))["message"])
        guest=await self.guest()
        await guest.send_json(hello)
        p=await self.message(guest,"pending");gid=p["id"]
        self.assertTrue(p["nearby"]);self.assertTrue(p["short"])
        req=await self.message(host,"request")
        self.assertTrue(req["nearby"]);self.assertEqual(req["pub"],hello["pub"])
        replay=await self.guest();await replay.send_json(hello)
        self.assertIn("expired",(await self.message(replay,"error"))["message"])
        # Early approval and unapproved peer relay remain blocked, just as
        # for normal short pairing. SAS and encrypted ready happen in clients.
        await guest.send_json({"t":"relay","to":hid,"payload":"bad"})
        await host.send_json({"t":"approve","to":gid})
        with self.assertRaises(asyncio.TimeoutError):await guest.receive(timeout=.1)
        with self.assertRaises(asyncio.TimeoutError):await host.receive(timeout=.1)
        await host.send_json({"t":"short-key","to":gid,"payload":{"pub":public_key()}})
        await self.message(guest,"short-key")
        await host.send_json({"t":"short-key","to":gid,"payload":{"wrapped":"opaque-test-envelope"}})
        await self.message(guest,"short-key")
        await guest.send_json({"t":"short-key","to":hid,"payload":{"ready":"opaque-test-ready"}})
        await self.message(host,"short-key")
        await host.send_json({"t":"approve","to":gid})
        self.assertEqual((await self.message(guest,"welcome"))["id"],gid)
        await self.message(guest,"roster");await self.message(host,"roster")
        await guest.send_json({"t":"relay","to":hid,"payload":"encrypted-data"})
        self.assertEqual((await self.message(host,"relay"))["payload"],"encrypted-data")
        self.broker.set_visible(False)
        with self.assertRaises(asyncio.TimeoutError):await self.query(.1)

    async def test_public_server_rejects_nearby_ticket(self):
        async with TestClient(TestServer(make_app())) as public:
            origin=str(public.make_url("/")).rstrip("/")
            ws=await public.ws_connect("/ws",headers={"Origin":origin})
            await ws.send_json({"t":"join-nearby","ticket":"x"*43,"pub":public_key(),"v":4})
            self.assertIn("expired",(await self.message(ws,"error"))["message"])
            await ws.close()


if __name__=="__main__":
    unittest.main()
