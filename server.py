"""DropBridge signaling and bounded, ciphertext-only relay. No uploaded files."""
import asyncio, base64, hashlib, hmac, json, os, re, secrets, time
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.exceptions import InvalidSignature
from collections import deque
from pathlib import Path
from aiohttp import web, WSMsgType
from server_state import ServerState, client_address

ROOT = Path(__file__).parent / "web"
APP_VERSION = json.loads((Path(__file__).parent / "package.json").read_text(encoding="utf-8"))["version"]
ROOM_RE = re.compile(r"^[a-f0-9]{64}$")
PEER_RE = re.compile(rb"^[a-f0-9]{24}$")
BINARY_MIN = 24 + 21 + 12 + 16 + 1
BINARY_MAX = 24 + 21 + 12 + 16 + 48 * 1024
MAX_PEERS = 8
MAX_MESSAGE = 96 * 1024
ROOM_TTL = 3600 * 8
PENDING_TTL = 120
# Only approved clients that opted into this protocol reserve a guest slot.
# The credential is usable for five minutes after an unexpected disconnect.
RESUME_TTL = 300
RESUME_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
PEER_ID_RE = re.compile(r"^[a-f0-9]{24}$")
MAX_SOCKETS = 400
MAX_ROOMS = 100
# Limit data without silently discarding file chunks when a sender's budget
# runs out. Quotas pace the existing bounded stream; the server never queues a
# complete file. The shared rate also limits load across rooms.
MIB = 1024 * 1024
RELAY_GLOBAL_BURST = 8 * MIB

class BytePacer:
    """A token bucket with async pacing instead of lossy rate-limit rejection.

    Reservations are synchronous on the event loop; each websocket owns at
    most one pending frame, so even the shared bucket has a bounded backlog.
    Negative tokens represent reserved bandwidth, not buffered file bytes.
    """
    def __init__(self, bytes_per_minute, burst):
        self.rate = bytes_per_minute / 60
        self.burst = burst
        self.tokens = float(burst)
        self.updated = time.monotonic()

    def reserve(self, size, now):
        self.tokens = min(self.burst, self.tokens + max(0, now-self.updated)*self.rate)-size
        self.updated = now
        return max(0, -self.tokens/self.rate)

    async def pace(self, shared, size):
        now = time.monotonic()
        delay = max(self.reserve(size, now), shared.reserve(size, now))
        if delay > 0:
            await asyncio.sleep(delay)

RELAY_PACER = web.AppKey("relay_pacer", BytePacer)
LAN_BROKER = web.AppKey("lan_broker", object)
SHORT_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
SHORT_LENGTH = 4
SHORT_TTL = 120
SHORT_RE = re.compile(r"^[0-9A-HJKMNP-TV-Z]{4}$")
SHORT_PIN_RE = re.compile(r"^[0-9]{4}$")
RAW_P256_RE = re.compile(r"^[A-Za-z0-9_-]{87}$")
SHORT_GLOBAL_ATTEMPTS = 120
SHORT_IP_ATTEMPTS = 12
SHORT_CODE_ATTEMPTS = 12
TRUSTED_ROUTE_LIMIT = 100
TRUSTED_HANDLE_RE = re.compile(r"^[a-f0-9]{64}$")
TRUSTED_AUTH_ERROR = "Remembered host unavailable or PIN incorrect. Check the current PIN or ask for a new invitation."

SERVER_STATE = web.AppKey("server_state", ServerState)
# Compatibility for standalone helper callers; applications always get a fresh state.
DEFAULT_STATE = ServerState(lan_mode=False,stun_url="",relay_bytes_per_minute=120*MIB,
                             relay_global_bytes_per_minute=480*MIB,trusted_proxy_hops=0,rooms_per_client=5)
ROOMS, SOCKETS = DEFAULT_STATE.rooms, DEFAULT_STATE.sockets
SHORT_CODES, SHORT_ATTEMPTS = DEFAULT_STATE.short_codes, DEFAULT_STATE.short_attempts
TRUSTED_ROUTES, TRUSTED_ATTEMPTS = DEFAULT_STATE.trusted_routes, DEFAULT_STATE.trusted_attempts


def clean_name(val):
    return ''.join(ch for ch in str(val or "Device")[:32] if ch.isprintable()).strip() or "Device"

async def send_binary(ws, payload):
    if not ws.closed:
        try: await asyncio.wait_for(ws.send_bytes(payload), timeout=8)
        except (ConnectionError, RuntimeError, asyncio.TimeoutError): await ws.close()

async def send(ws, msg):
    if not ws.closed:
        try: await asyncio.wait_for(ws.send_json(msg), timeout=5)
        except (ConnectionError, RuntimeError, asyncio.TimeoutError): await ws.close()

def peers(room):
    return [{"id": x["id"], "name": x["name"], "host": x["id"] == room["host"]}
            for x in room["members"].values() if x["approved"]]

def prune_away(room, now=None):
    now = time.monotonic() if now is None else now
    away = room["away"]
    expired = [pid for pid,x in away.items() if x["expires"] <= now]
    for pid in expired: away.pop(pid,None)
    return bool(expired)

async def roster(room):
    prune_away(room)
    msg = {"t": "roster", "peers": peers(room)}
    # Reservations are not connected peers; only the host sees/revokes them.
    away = [{"id": pid,"name": x["name"]} for pid,x in room["away"].items()]
    await asyncio.gather(*(send(x["ws"], {**msg,"away": away} if x["id"] == room["host"] and away else msg)
                           for x in list(room["members"].values()) if x["approved"]))

def issue_resume(member):
    token = secrets.token_urlsafe(32)
    member["resume_hash"] = hashlib.sha256(token.encode("ascii")).digest()
    return {"resumeToken": token,"resumeGrace": RESUME_TTL}

def resume_match(member, token):
    return bool(member and member.get("resume_hash") and isinstance(token,str)
                and RESUME_RE.fullmatch(token)
                and hmac.compare_digest(member["resume_hash"], hashlib.sha256(token.encode("ascii")).digest()))

def guest_welcome(member):
    return {"t":"welcome","id":member["id"],"host":False,**(issue_resume(member) if member.get("resume_ok") else {})}


def drop_short_code(room, state=DEFAULT_STATE):
    SHORT_CODES = state.short_codes
    code = room.pop("short_code", None)
    if code:
        SHORT_CODES.pop(code, None)

def create_short_code(room, state=DEFAULT_STATE):
    SHORT_CODES = state.short_codes
    drop_short_code(room, state)
    while True:
        code = ''.join(secrets.choice(SHORT_ALPHABET) for _ in range(SHORT_LENGTH))
        pin = f"{secrets.randbelow(10000):04d}"
        pair = (code,pin)
        if pair not in SHORT_CODES: break
    room["short_code"] = pair
    SHORT_CODES[pair] = (room["id"], time.monotonic()+SHORT_TTL)
    return pair

def normalized_short_code(code):
    if not isinstance(code,str): return None
    code=code.upper().replace("-","").replace(" ","")
    return code if SHORT_RE.fullmatch(code) else None

def short_attempt(remote, code, now, state=DEFAULT_STATE):
    SHORT_ATTEMPTS = state.short_attempts
    while SHORT_ATTEMPTS and SHORT_ATTEMPTS[0][0] < now-60:
        SHORT_ATTEMPTS.popleft()
    # request.remote is the observed transport address; forwarded headers
    # supplied by clients are not treated as an identity. A per-room-code cap
    # also limits distributed PIN guessing against a visible room code.
    code=normalized_short_code(code)
    if (len(SHORT_ATTEMPTS) >= SHORT_GLOBAL_ATTEMPTS
        or sum(ip==remote for _,ip,_ in SHORT_ATTEMPTS) >= SHORT_IP_ATTEMPTS
        or (code is not None and sum(previous==code for _,_,previous in SHORT_ATTEMPTS) >= SHORT_CODE_ATTEMPTS)):
        return False
    SHORT_ATTEMPTS.append((now,remote,code))
    return True

def guest_public_key(value):
    # Receiver imports and validates the 65-byte P-256 public point.
    return value if isinstance(value,str) and RAW_P256_RE.fullmatch(value) else None

def resolve_short_code(code, pin, now, state=DEFAULT_STATE):
    SHORT_CODES, ROOMS = state.short_codes, state.rooms
    if not isinstance(pin,str) or not SHORT_PIN_RE.fullmatch(pin): return None
    code=normalized_short_code(code)
    if code is None: return None
    pair=(code,pin)
    entry=SHORT_CODES.get(pair)
    if not entry: return None
    rid,expires=entry
    room=ROOMS.get(rid)
    if room is None or room.get("short_code")!=pair or expires<=now:
        SHORT_CODES.pop(pair,None)
        if room is not None and room.get("short_code")==pair: room.pop("short_code",None)
        return None
    return room

def canonical_b64(value,pattern,length):
    if not isinstance(value,str) or not pattern.fullmatch(value): raise ValueError("invalid encoding")
    raw=base64.urlsafe_b64decode(value+"="*((4-len(value)%4)%4))
    if len(raw)!=length or base64.urlsafe_b64encode(raw).decode().rstrip("=")!=value: raise ValueError("invalid encoding")
    return raw

def verified_point(pub):
    return ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(),canonical_b64(pub,RAW_P256_RE,65))

def verify_trusted_challenge(pub,challenge,signature):
    try:
        sig=canonical_b64(signature,re.compile(r"^[A-Za-z0-9_-]{86}$"),64)
        text=("DropBridge/device/v1|"+challenge["room"]+"|"+challenge["guest"]+"|"+challenge["host"]+"|"+challenge["nonce"]+"|short|"+challenge["pair"]).encode()
        verified_point(pub).verify(encode_dss_signature(int.from_bytes(sig[:32],"big"),int.from_bytes(sig[32:],"big")),text,ec.ECDSA(hashes.SHA256()))
        return True
    except (ValueError,InvalidSignature,TypeError):return False

def trusted_attempt(remote,handle,now,state=DEFAULT_STATE):
    TRUSTED_ATTEMPTS = state.trusted_attempts
    while TRUSTED_ATTEMPTS and TRUSTED_ATTEMPTS[0][0]<now-60:TRUSTED_ATTEMPTS.popleft()
    if len(TRUSTED_ATTEMPTS)>=120 or sum(ip==remote for _,ip,_ in TRUSTED_ATTEMPTS)>=12 or sum(h==handle for _,_,h in TRUSTED_ATTEMPTS)>=8:return False
    TRUSTED_ATTEMPTS.append((now,remote,handle));return True

def drop_trusted_routes(room, state=DEFAULT_STATE):
    TRUSTED_ROUTES = state.trusted_routes
    for handle in room.pop("trusted_handles",set()):
        if TRUSTED_ROUTES.get(handle,{}).get("room")==room["id"]:TRUSTED_ROUTES.pop(handle,None)

def register_trusted_routes(room,payload,state=DEFAULT_STATE):
    TRUSTED_ROUTES = state.trusted_routes
    if not isinstance(payload,dict) or set(payload)!={"pairs"} or not isinstance(payload["pairs"],list) or len(payload["pairs"])>TRUSTED_ROUTE_LIMIT:return
    records={}
    for item in payload["pairs"]:
        if not isinstance(item,dict) or set(item)!={"handle","guestPub"}:return
        handle,pub=item["handle"],item["guestPub"]
        if not isinstance(handle,str) or not TRUSTED_HANDLE_RE.fullmatch(handle) or handle in records:return
        if guest_public_key(pub) is None:return
        occupied=TRUSTED_ROUTES.get(handle)
        if occupied and occupied["room"]!=room["id"]:continue
        records[handle]={"room":room["id"],"guest_pub":pub}
    drop_trusted_routes(room,state)
    room["trusted_handles"]=set(records)
    TRUSTED_ROUTES.update(records)

async def trusted_preflight(ws,data,remote,state=DEFAULT_STATE):
    TRUSTED_ROUTES, ROOMS = state.trusted_routes, state.rooms
    # Rate-limit before ECDSA or lookup. Every syntactically valid attempt
    # gets an indistinguishable challenge irrespective of room/PIN presence.
    handle,pin,guest_pub=data.get("handle"),data.get("pin"),data.get("pub")
    if not isinstance(handle,str) or not TRUSTED_HANDLE_RE.fullmatch(handle) or not isinstance(pin,str) or not SHORT_PIN_RE.fullmatch(pin) or not trusted_attempt(remote,handle,time.monotonic(),state):
        await send(ws,{"t":"error","message":TRUSTED_AUTH_ERROR});return None
    try:verified_point(guest_pub)
    except ValueError:
        await send(ws,{"t":"error","message":TRUSTED_AUTH_ERROR});return None
    challenge={"room":handle,"guest":secrets.token_hex(12),"host":secrets.token_hex(12),"nonce":secrets.token_urlsafe(16),"pair":guest_pub}
    await send(ws,{"t":"trusted-challenge","challenge":challenge})
    reply=await asyncio.wait_for(ws.receive(),timeout=12)
    try:auth=json.loads(reply.data) if reply.type==WSMsgType.TEXT else None
    except ValueError:auth=None
    if not isinstance(auth,dict) or set(auth)!={"t","signature"} or auth["t"]!="trusted-auth":
        await send(ws,{"t":"error","message":TRUSTED_AUTH_ERROR});return None
    record=TRUSTED_ROUTES.get(handle)
    room=ROOMS.get(record["room"]) if record else None
    # Perform the stable guest signature check even for an unknown handle.
    # No host room or status leaves this function until identity AND PIN pass.
    verified=verify_trusted_challenge(record["guest_pub"] if record else guest_pub,challenge,auth["signature"])
    current_pin=room.get("trusted_pin") if room else None
    valid=bool(verified and room and current_pin and hmac.compare_digest(current_pin,pin))
    if not valid:
        await send(ws,{"t":"error","message":TRUSTED_AUTH_ERROR});return None
    return room,handle,record["guest_pub"],guest_pub

async def remove(room, member, suspend=False, state=DEFAULT_STATE):
    ROOMS = state.rooms
    # A replaced connection's cleanup must not change the replacement.
    if room["members"].get(member["id"]) is not member: return
    room["members"].pop(member["id"],None)
    if suspend and member["id"] != room["host"] and member["approved"] and member.get("resume_hash"):
        room["away"][member["id"]] = {"name":member["name"],"resume_hash":member["resume_hash"],
                                         "device_pub":member.get("device_pub"),"expires":time.monotonic()+RESUME_TTL}
    if member["id"] == room["host"]:
        drop_short_code(room,state)
        drop_trusted_routes(room,state)
        ROOMS.pop(room["id"], None)
        others = list(room["members"].values())
        room["members"].clear()
        room["away"].clear()
        await asyncio.gather(*(send(x["ws"], {"t":"ended"}) for x in others))
        await asyncio.gather(*(x["ws"].close() for x in others))
    else:
        if room["members"].get(room["host"]):
            await send(room["members"][room["host"]]["ws"], {"t":"pending-gone","id":member["id"]})
        await roster(room)

async def cleanup_member(room,member,suspend=False,state=DEFAULT_STATE):
    # aiohttp may cancel the request task as soon as the transport disappears.
    # Complete the room mutation and roster update independently of that socket.
    task=asyncio.create_task(remove(room,member,suspend=suspend,state=state))
    try: await asyncio.shield(task)
    except asyncio.CancelledError:
        await task
        raise

async def expiry(app):
    state=app[SERVER_STATE]
    SHORT_CODES, ROOMS = state.short_codes, state.rooms
    while True:
        await asyncio.sleep(10)
        now = time.monotonic()
        for code,(rid,expires) in list(SHORT_CODES.items()):
            if expires <= now:
                SHORT_CODES.pop(code,None)
                r=ROOMS.get(rid)
                if r is not None and r.get("short_code")==code: r.pop("short_code",None)
        for room in list(ROOMS.values()):
            if prune_away(room, now): await roster(room)
            if now - room["created"] > ROOM_TTL and room["members"].get(room["host"]):
                await room["members"][room["host"]]["ws"].close()
            for member in list(room["members"].values()):
                if not member["approved"] and now-member["joined"] > PENDING_TTL:
                    await send(member["ws"], {"t":"error","message":"Approval expired. Join again."})
                    await member["ws"].close()

async def context(app):
    task=asyncio.create_task(expiry(app))
    yield
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)
    await asyncio.gather(*(ws.close() for ws in list(app[SERVER_STATE].sockets)), return_exceptions=True)

async def websocket(request):
    state=request.app[SERVER_STATE]
    ROOMS, SOCKETS = state.rooms, state.sockets
    SHORT_CODES = state.short_codes
    remote = client_address(request,state)
    # Browser-only same origin. HTTPS reverse proxy may rewrite scheme.
    origin=request.headers.get("Origin","")
    broker = request.app.get(LAN_BROKER)
    if broker is not None and not broker.allowed(request.remote):
        return web.Response(status=403,text="Private LAN subnet required")
    if origin not in {"http://"+request.host,"https://"+request.host}:
        return web.Response(status=403,text="Origin not allowed")
    if len(SOCKETS)>=MAX_SOCKETS: return web.Response(status=503,text="Server busy")
    ws=web.WebSocketResponse(heartbeat=25, timeout=1, max_msg_size=MAX_MESSAGE, compress=False)
    await ws.prepare(request); SOCKETS.add(ws)
    room=member=None
    suspend_ok=True
    recent=deque(); recent_binary=deque()
    relay_pacer=BytePacer(state.relay_bytes_per_minute, state.relay_sender_burst)
    shared_pacer=request.app[RELAY_PACER]
    try:
        first=await asyncio.wait_for(ws.receive(), timeout=12)
        if first.type!=WSMsgType.TEXT: return ws
        try: data=json.loads(first.data)
        except ValueError: return ws
        if not isinstance(data,dict): return ws
        kind=data.get("t"); rid=data.get("room")
        if not isinstance(kind,str):
            await send(ws,{"t":"error","message":"Invalid room"});return ws
        if type(data.get("v")) is not int or data.get("v") != 4:
            await send(ws,{"t":"error","message":"New DropBridge version available. Refresh this page."});return ws
        trusted=kind=="join-trusted"
        nearby=kind=="join-nearby"
        short = kind=="join-short" or trusted or nearby
        guest_pub=None
        quick_room=None
        trusted_handle=trusted_device_pub=None
        if trusted:
            result=await trusted_preflight(ws,data,remote,state)
            if result is None:return ws
            quick_room,trusted_handle,trusted_device_pub,guest_pub=result
            rid=quick_room["id"]
        elif nearby:
            guest_pub=guest_public_key(data.get("pub"))
            if guest_pub is not None:
                try: verified_point(guest_pub)
                except (ValueError,TypeError): guest_pub=None
            quick_room=broker.consume(data.get("ticket"),request.remote) if broker is not None and guest_pub is not None else None
            if quick_room is None:
                await send(ws,{"t":"error","message":"Nearby invitation unavailable or expired. Scan again."});return ws
            rid=quick_room["id"]
        elif short:
            now=time.monotonic()
            if not short_attempt(remote,data.get("code"),now,state):
                await send(ws,{"t":"error","message":"Too many quick joins. Wait a minute or use an invite link."});return ws
            guest_pub=guest_public_key(data.get("pub"))
            quick_room=resolve_short_code(data.get("code"),data.get("pin"),now,state)
            if guest_pub is None or quick_room is None:
                await send(ws,{"t":"error","message":"Quick room code or PIN invalid or expired. Ask the host for new details."});return ws
            rid=quick_room["id"]
        elif not isinstance(rid,str) or not ROOM_RE.fullmatch(rid) or kind not in {"create","join","resume","resume-cancel"}:
            await send(ws,{"t":"error","message":"Invalid room"});return ws
        pid=secrets.token_hex(12)
        member={"id":pid,"name":clean_name(data.get("name")),"ws":ws,"approved":kind=="create","joined":time.monotonic()}
        if kind in {"resume","resume-cancel"}:
            candidate=ROOMS.get(rid)
            previous=data.get("peer")
            token=data.get("token")
            if candidate and prune_away(candidate): await roster(candidate)
            if candidate is not ROOMS.get(rid): candidate=None
            active=candidate["members"].get(previous) if candidate and isinstance(previous,str) and PEER_ID_RE.fullmatch(previous) else None
            saved=candidate["away"].get(previous) if candidate and isinstance(previous,str) and PEER_ID_RE.fullmatch(previous) else None
            record=active or saved
            if not candidate or previous==candidate["host"] or (active and not active["approved"]) or not resume_match(record,token):
                await send(ws,{"t":"resume-rejected","message":"Previous room session unavailable. Ask the host for a new invitation."});return ws
            # Consume the old credential and seat synchronously. Reconnecting
            # uses a fresh peer ID and pairwise encryption handshake, rather
            # than reusing a potentially stale key or WebRTC channel.
            candidate["away"].pop(previous,None)
            if active: candidate["members"].pop(previous,None)
            if kind=="resume-cancel":
                if active:
                    await send(active["ws"],{"t":"ended"})
                    await active["ws"].close()
                await roster(candidate)
                return ws
            room=candidate
            member.update({"approved":True,"name":record["name"],"resume_ok":True,"device_pub":record.get("device_pub")})
            room["members"][pid]=member
            welcome=guest_welcome(member)
            if active:
                await send(active["ws"],{"t":"ended"})
                await active["ws"].close()
            await send(ws,welcome)
            await roster(room)
        elif kind=="create":
            if (broker is not None and (request.remote!=broker.address or ROOMS)) or rid in ROOMS or len(ROOMS)>=MAX_ROOMS or sum(r.get("owner_address")==remote for r in ROOMS.values())>=state.rooms_per_client:
                await send(ws,{"t":"error","message":"Unable to create room. Try again."});return ws
            room={"id":rid,"host":pid,"created":time.monotonic(),"owner_address":remote,"members":{pid:member},"away":{}}
            ROOMS[rid]=room
            await send(ws,{"t":"welcome","id":pid,"host":True})
            await roster(room)
        else:
            room=ROOMS.get(rid)
            if room: prune_away(room)
            if not room or len(room["members"])+len(room["away"])>=MAX_PEERS:
                room=None;await send(ws,{"t":"error","message":"Room unavailable or full."});return ws
            member["short"]=short
            member["resume_ok"]=data.get("resume") is True
            if short:member["short_pub"]=guest_pub
            member["device_pub"]=trusted_device_pub if trusted else guest_public_key(data.get("devicePub"))
            room["members"][pid]=member
            if short:
                # Only first-time short-code invitations are single-use. The
                # dedicated trusted PIN is valid throughout this host room.
                if not trusted and not nearby: drop_short_code(room,state)
                await send(ws,{"t":"pending","id":pid,"room":rid,"hostId":room["host"],"short":True,**({"trusted":True} if trusted else {}),**({"nearby":True} if nearby else {})})
                await send(room["members"][room["host"]]["ws"],{"t":"request","id":pid,"name":member["name"],"short":True,"pub":guest_pub,**({"devicePub":member["device_pub"]} if member["device_pub"] else {}),**({"trusted":True,"handle":trusted_handle} if trusted else {}),**({"nearby":True} if nearby else {})})
            else:
                await send(ws,{"t":"pending","id":pid})
                await send(room["members"][room["host"]]["ws"],{"t":"request","id":pid,"name":member["name"],**({"devicePub":member["device_pub"]} if member["device_pub"] else {})})
        async for msg in ws:
            if room["members"].get(pid) is not member: break
            now=time.monotonic()
            # LAN is configured per application (including the Windows host),
            # not necessarily through a process-wide environment variable.
            # Count ciphertext frames separately from control messages. At
            # 32 MiB/s, 48 KiB chunks plus the 4 MiB burst fit under 1000/s.
            binary = msg.type == WSMsgType.BINARY
            history = recent_binary if binary else recent
            limit = (1000 if state.lan_mode else 250) if binary else 250
            while history and history[0]<now-1: history.popleft()
            history.append(now)
            if len(history)>limit:
                suspend_ok=False; await send(ws,{"t":"error","message":"Message rate limit"});break
            if msg.type==WSMsgType.BINARY:
                # The server only routes ciphertext. The source ID is assigned here,
                # not trusted from the client. Both peers must already be approved.
                data=msg.data
                if not member["approved"] or not BINARY_MIN <= len(data) <= BINARY_MAX or not PEER_RE.fullmatch(data[:24]) or data[24]!=0xD2: continue
                target=data[:24].decode("ascii")
                dest=room["members"].get(target)
                if not dest or not dest["approved"] or target==pid: continue
                await relay_pacer.pace(shared_pacer, len(data))
                if room["members"].get(pid) is not member or room["members"].get(target) is not dest: continue
                await send_binary(dest["ws"],pid.encode("ascii")+data[24:])
                continue
            if msg.type!=WSMsgType.TEXT: break
            try: d=json.loads(msg.data)
            except ValueError: break
            if not isinstance(d,dict): break
            t=d.get("t")
            if not isinstance(t,str): break
            if t=="leave":
                await cleanup_member(room,member,state=state)
                break
            if t=="ping" and member["approved"]:
                await send(ws,{"t":"pong"});continue
            target=d.get("to")
            dest=room["members"].get(target) if isinstance(target,str) else None
            if t=="short-key" and member.get("short") and not member["approved"] and target==room["host"] and dest and dest["approved"]:
                payload=d.get("payload")
                if isinstance(payload,dict) and set(payload)=={"ready"} and isinstance(payload["ready"],str) and 0<len(payload["ready"])<=20000:
                    member["short_ready"]=True
                    await send(dest["ws"],{"t":"short-key","from":pid,"payload":payload})
                continue
            # Device proof is a bounded, host-to-pending-guest exchange.
            # It never grants admission itself: only the host can approve.
            if t=="trust-challenge" and pid==room["host"] and member["approved"] and dest and not dest["approved"] and dest.get("device_pub"):
                payload=d.get("payload")
                expected={"room","guest","host","nonce"}|({"pair"} if dest.get("short") else set())
                if isinstance(payload,dict) and set(payload)==expected and payload["room"]==room["id"] and payload["guest"]==target and payload["host"]==pid and payload.get("pair")==dest.get("short_pub") and isinstance(payload["nonce"],str) and re.fullmatch(r"[A-Za-z0-9_-]{22}",payload["nonce"]):
                    dest["device_challenge"]=payload
                    await send(dest["ws"],{"t":t,"from":pid,"payload":payload})
                continue
            if t=="trust-proof" and not member["approved"] and member.get("device_pub") and target==room["host"] and dest and dest["approved"]:
                payload=d.get("payload")
                if isinstance(payload,dict) and set(payload)=={"challenge","signature"} and payload["challenge"]==member.get("device_challenge") and isinstance(payload["signature"],str) and re.fullmatch(r"[A-Za-z0-9_-]{86}",payload["signature"]):
                    member.pop("device_challenge",None)
                    await send(dest["ws"],{"t":t,"from":pid,"payload":payload})
                continue
            if not member["approved"]: continue
            if t=="trusted-register" and pid==room["host"]:
                register_trusted_routes(room,d.get("payload"),state)
                if "trusted_pin" not in room:room["trusted_pin"]=f"{secrets.randbelow(10000):04d}"
                await send(ws,{"t":"trusted-pin","pin":room["trusted_pin"]})
                continue
            if t=="trusted-pin-rotate" and pid==room["host"]:
                old=room.get("trusted_pin")
                # Offset rather than a loop so rotation is guaranteed to change.
                room["trusted_pin"]=f"{(int(old)+1+secrets.randbelow(9999))%10000:04d}" if old else f"{secrets.randbelow(10000):04d}"
                await send(ws,{"t":"trusted-pin","pin":room["trusted_pin"]});continue
            if t=="short-create" and pid==room["host"]:
                existing=room.get("short_code")
                if existing in SHORT_CODES and now-member.get("short_created_at",-1000)<1:
                    code=existing
                    ttl=max(1,int(SHORT_CODES[code][1]-now))
                else:
                    member["short_created_at"]=now
                    code=create_short_code(room,state)
                    ttl=SHORT_TTL
                await send(ws,{"t":"short-code","code":code[0],"pin":code[1],"expiresIn":ttl});continue
            if t=="short-key" and pid==room["host"] and dest and dest.get("short") and not dest["approved"] and target!=pid:
                payload=d.get("payload")
                if isinstance(payload,dict) and len(msg.data.encode("utf-8"))<=24000:
                    await send(dest["ws"],{"t":"short-key","from":pid,"payload":payload})
                continue
            if t=="kick" and pid==room["host"] and isinstance(target,str) and target in room["away"]:
                room["away"].pop(target,None)
                await roster(room);continue
            if t in ("approve","deny","kick") and pid==room["host"] and dest and target!=pid:
                if t=="approve" and not dest["approved"]:
                    if dest.get("short") and not dest.get("short_ready"): continue
                    dest["approved"]=True
                    await send(dest["ws"],guest_welcome(dest))
                    await roster(room)
                elif t in ("deny","kick"):
                    await send(dest["ws"],{"t":"ended"})
                    await remove(room,dest,state=state)
                    await dest["ws"].close()
                continue
            if t not in ("key","signal","relay") or not dest or not dest["approved"] or target==pid: continue
            payload=d.get("payload")
            if t=="relay":
                if not isinstance(payload,str) or len(payload)>90000: continue
                await relay_pacer.pace(shared_pacer, len(msg.data.encode("utf-8")))
                if room["members"].get(pid) is not member or room["members"].get(target) is not dest: continue
            elif not isinstance(payload,dict) or len(msg.data.encode("utf-8"))>24000: continue
            await send(dest["ws"],{"t":t,"from":pid,"payload":payload})
    except (asyncio.TimeoutError, ConnectionError, RuntimeError):
        pass
    finally:
        SOCKETS.discard(ws)
        if room and member:
            await cleanup_member(room,member,suspend=suspend_ok,state=state)
        await ws.close()
    return ws

@web.middleware
async def security(request, handler):
    response=await handler(request)
    if not isinstance(response, web.WebSocketResponse):
        response.headers.update({"Cache-Control":"no-store","Referrer-Policy":"no-referrer",
          "X-Content-Type-Options":"nosniff","X-Frame-Options":"DENY",
          "Permissions-Policy":"camera=(), microphone=(), geolocation=()",
          "Content-Security-Policy":"default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self' ws: wss:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"})
        # API and direct static HTML aliases aren't public search landing pages.
        # Invite links use a browser fragment, not a server-side room URL.
        if request.path in {"/health", "/config", "/ws", "/assets/index.html", "/assets/guide.html", "/assets/robots.txt", "/assets/sitemap.xml"}:
            response.headers["X-Robots-Tag"] = "noindex"
    return response

async def index(request): return web.FileResponse(ROOT/"index.html")
async def guide(request): return web.FileResponse(ROOT/"guide.html")
async def robots(request): return web.FileResponse(ROOT/"robots.txt", headers={"Content-Type":"text/plain; charset=utf-8"})
async def sitemap(request): return web.FileResponse(ROOT/"sitemap.xml", headers={"Content-Type":"application/xml; charset=utf-8"})
async def health(request): return web.json_response({"ok":True,"version":APP_VERSION,"rooms":len(request.app[SERVER_STATE].rooms)})
async def config(request):
    state=request.app[SERVER_STATE]
    return web.json_response({"stun":state.stun_url,"relayFileLimit":state.relay_file_limit,"lanMode":state.lan_mode})
def make_app(*,nearby_broker=None,state=None,**settings):
    if state is not None and settings: raise ValueError("Specify state or configuration, not both")
    state = state if state is not None else ServerState(**settings)
    app=web.Application(middlewares=[security],client_max_size=MAX_MESSAGE)
    app[SERVER_STATE] = state
    if nearby_broker is not None:app[LAN_BROKER]=nearby_broker
    app[RELAY_PACER] = BytePacer(state.relay_global_bytes_per_minute, RELAY_GLOBAL_BURST)
    app.cleanup_ctx.append(context)
    app.router.add_get("/",index);app.router.add_get("/health",health)
    app.router.add_get("/guide",guide)
    app.router.add_get("/robots.txt",robots);app.router.add_get("/sitemap.xml",sitemap)
    app.router.add_get("/config",config);app.router.add_get("/ws",websocket)
    app.router.add_static("/assets",ROOT,show_index=False)
    return app
if __name__=="__main__":
    web.run_app(make_app(),host="0.0.0.0",port=int(os.getenv("PORT",8766)),access_log=None)
