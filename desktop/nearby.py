"""Private LAN discovery. Names are unauthenticated until room SAS confirms.

UDP discovery deliberately contains neither the room ID/secret nor PIN,
persistent ID, trusted handle, or clipboard. Offers are ephemeral tickets,
one use, 45 seconds, tied to requesting source IP and selected local host room.
No internet discovery service; only active, explicitly visible local hosts.
"""
import asyncio
import ipaddress
import json
import re
import secrets
import select
import socket
import time
from collections import deque
from desktop.lan import private_ipv4

PORT = 8767
TTL = 45
MAX_PACKET = 512
NONCE = re.compile(r"[A-Za-z0-9_-]{22}\Z")
TICKET = re.compile(r"[A-Za-z0-9_-]{43}\Z")


def network_for(address):
    import psutil
    if not private_ipv4(address):
        raise ValueError("Private interface required")
    stats = psutil.net_if_stats()
    for name, addrs in psutil.net_if_addrs().items():
        if name not in stats or not stats[name].isup:
            continue
        for a in addrs:
            if a.family == socket.AF_INET and a.address == address and a.netmask:
                n = ipaddress.IPv4Network((address, a.netmask), strict=False)
                if n.prefixlen >= 8:
                    return n
    raise ValueError("Active private adapter required")


def permitted(ip, network):
    return bool(private_ipv4(ip) and ipaddress.IPv4Address(ip) in network
                and ipaddress.IPv4Address(ip) not in (network.network_address, network.broadcast_address))


def clean_name(value):
    if not isinstance(value, str):
        return "Device"
    return "".join(c for c in value[:32] if c.isprintable()).strip() or "Device"


def wire(obj):
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def parse(data):
    if not isinstance(data,(bytes,bytearray)) or not 0 < len(data) <= MAX_PACKET:
        return None
    try:
        d = json.loads(data.decode("utf-8"))
        return d if isinstance(d, dict) else None
    except (ValueError, UnicodeError, RecursionError):
        return None


class NearbyBroker:
    """One local host's visibility + source-bound, single-use ticket table."""
    def __init__(self, address, room_lookup):
        self.address = address
        self.network = network_for(address)
        self.room_lookup = room_lookup
        self.room = None
        self.tickets = {}
        self.attempts = deque()
        self.transport = None
        self.reply = None

    def set_visible(self, visible, room=None):
        self.room = None
        self.tickets.clear()
        self.attempts.clear()
        if visible:
            if not isinstance(room, str) or not re.fullmatch(r"[a-f0-9]{64}", room):
                raise ValueError("An active local host room is required")
            if not self.room_lookup(room):
                raise ValueError("Start a local host room first")
            if self.transport is None:
                raise ValueError("UDP discovery unavailable; use QR/manual pairing")
            self.room = room
        return bool(self.room)

    def current(self):
        if self.room:
            r = self.room_lookup(self.room)
            if r:
                return r
            self.set_visible(False)
        return None

    def allowed(self, ip):
        return permitted(ip, self.network)

    def prune(self, now):
        self.tickets = {k:v for k,v in self.tickets.items() if v[1] > now}
        while self.attempts and self.attempts[0][0] < now - 10:
            self.attempts.popleft()

    def offer(self, data, source):
        ip, port = source[:2]
        if ip == self.address or not self.allowed(ip) or port < 1024:
            return None
        d = parse(data)
        if not d or set(d) != {"v","t","nonce"} or type(d.get("v")) is not int or d.get("v") != 1 or d.get("t") != "query" or not isinstance(d.get("nonce"), str) or not NONCE.fullmatch(d["nonce"]):
            return None
        r = self.current()
        if not r:
            return None
        n = time.monotonic()
        self.prune(n)
        if len(self.attempts) >= 96 or sum(1 for _,addr in self.attempts if addr == ip) >= 5 or len(self.tickets) >= 128:
            return None
        self.attempts.append((n, ip))
        ticket = secrets.token_urlsafe(32)
        self.tickets[ticket] = (ip, n+TTL, self.room)
        return wire({"v":1,"t":"offer","nonce":d["nonce"],"name":clean_name(r["members"][r["host"]]["name"]),"ticket":ticket})

    def consume(self, ticket, ip):
        if not isinstance(ticket, str) or not TICKET.fullmatch(ticket) or not self.allowed(ip):
            return None
        self.prune(time.monotonic())
        record = self.tickets.get(ticket)
        # Another LAN user cannot invalidate a ticket issued to this device.
        if not record or record[0] != ip:
            return None
        self.tickets.pop(ticket, None)
        room = self.current()
        return room if room and self.room == record[2] else None

    async def start(self):
        # Receive directed IPv4 broadcasts on wildcard UDP only; respond from
        # selected private IP. TCP room service remains bound to that IP.
        broker = self
        class Receiver(asyncio.DatagramProtocol):
            def datagram_received(self, data, addr):
                packet = broker.offer(data, addr)
                if packet and broker.reply:
                    try: broker.reply.sendto(packet, addr)
                    except OSError: pass
        try:
            self.reply = socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
            self.reply.bind((self.address,0))
            self.reply.setblocking(False)
            self.transport, _ = await asyncio.get_running_loop().create_datagram_endpoint(Receiver, local_addr=("0.0.0.0",PORT), allow_broadcast=True)
        except OSError:
            self.close()
        return self.transport is not None

    def close(self):
        self.set_visible(False)
        if self.transport:
            self.transport.close()
            self.transport = None
        if self.reply:
            self.reply.close()
            self.reply = None


def scan(timeout=2.2):
    """Bounded explicit LAN scan; no background scanning or subnet enumeration."""
    from desktop.lan import preferred_adapters
    sockets = {}
    found = {}
    seen = set()
    try:
        for name, address in preferred_adapters():
            if len(sockets)>=8 or address in seen:
                continue
            if any(s in name.lower() for s in ("virtual","vpn","tunnel","loopback","vmware","vethernet")):
                continue
            seen.add(address)
            s = None
            try:
                n = network_for(address)
                if n.prefixlen >= 31:
                    continue
                s = socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET,socket.SO_BROADCAST,1)
                s.bind((address,0))
                s.setblocking(False)
                nonce = secrets.token_urlsafe(16)
                s.sendto(wire({"v":1,"t":"query","nonce":nonce}), (str(n.broadcast_address),PORT))
                sockets[s]=(n,nonce,address)
            except (OSError,ValueError):
                if s: s.close()
        deadline=time.monotonic()+max(.2,min(timeout,3))
        while sockets and time.monotonic()<deadline and len(found)<32:
            ready,_,_=select.select(list(sockets),[],[],max(0,deadline-time.monotonic()))
            if not ready: break
            for s in ready:
                try: data, source = s.recvfrom(MAX_PACKET+1)
                except OSError: continue
                n, nonce, own = sockets[s];ip=source[0]
                if ip in seen or ip==own or not permitted(ip,n):
                    continue
                d=parse(data)
                if not d or set(d)!={"v","t","nonce","name","ticket"} or type(d.get("v")) is not int or d.get("v")!=1 or d.get("t")!="offer" or d.get("nonce")!=nonce or not isinstance(d.get("ticket"),str) or not TICKET.fullmatch(d["ticket"]):
                    continue
                found[ip]={"name":clean_name(d["name"]),"address":ip,"ticket":d["ticket"]}
                if len(found)>=32: break
        return sorted(found.values(),key=lambda d:(d["name"].casefold(),d["address"]))
    finally:
        for s in sockets: s.close()
