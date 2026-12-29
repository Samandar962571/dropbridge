"""DropBridge signaling and bounded, ciphertext-only relay. No uploaded files."""
import asyncio, hashlib, hmac, json, os, re, secrets, time
from collections import deque
from pathlib import Path
from aiohttp import web, WSMsgType

ROOT = Path(__file__).parent / "web"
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
RELAY_FILE_LIMIT = (256 if os.getenv("DROPBRIDGE_LAN_MODE")=="1" else 50) * MIB
RELAY_BYTES_PER_MINUTE = max(1, int(os.getenv("RELAY_BYTES_PER_MINUTE", str(120 * MIB))))
RELAY_GLOBAL_BYTES_PER_MINUTE = max(1, int(os.getenv("RELAY_GLOBAL_BYTES_PER_MINUTE", str(480 * MIB))))
RELAY_SENDER_BURST = 2 * MIB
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
SHORT_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
SHORT_LENGTH = 4
SHORT_TTL = 120
SHORT_RE = re.compile(r"^[0-9A-HJKMNP-TV-Z]{4}$")
SHORT_PIN_RE = re.compile(r"^[0-9]{4}$")
RAW_P256_RE = re.compile(r"^[A-Za-z0-9_-]{87}$")
SHORT_GLOBAL_ATTEMPTS = 120
SHORT_IP_ATTEMPTS = 12
SHORT_CODE_ATTEMPTS = 12
SHORT_CODES = {}
SHORT_ATTEMPTS = deque()
ROOMS = {}
SOCKETS = set()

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


def drop_short_code(room):
    code = room.pop("short_code", None)
    if code:
        SHORT_CODES.pop(code, None)

def create_short_code(room):
    drop_short_code(room)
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

def short_attempt(remote, code, now):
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

def resolve_short_code(code, pin, now):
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

async def remove(room, member, suspend=False):
    # A replaced connection's cleanup must not change the replacement.
    if room["members"].get(member["id"]) is not member: return
    room["members"].pop(member["id"],None)
    if suspend and member["id"] != room["host"] and member["approved"] and member.get("resume_hash"):
        room["away"][member["id"]] = {"name":member["name"],"resume_hash":member["resume_hash"],
                                         "device_pub":member.get("device_pub"),"expires":time.monotonic()+RESUME_TTL}
    if member["id"] == room["host"]:
        drop_short_code(room)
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

async def cleanup_member(room,member,suspend=False):
    # aiohttp may cancel the request task as soon as the transport disappears.
    # Complete the room mutation and roster update independently of that socket.
    task=asyncio.create_task(remove(room,member,suspend=suspend))
    try: await asyncio.shield(task)
    except asyncio.CancelledError:
        await task
        raise

async def expiry(app):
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
    await asyncio.gather(*(ws.close() for ws in list(SOCKETS)), return_exceptions=True)

async def websocket(request):
    # Browser-only same origin. HTTPS reverse proxy may rewrite scheme.
    origin=request.headers.get("Origin","")
    if origin not in {"http://"+request.host,"https://"+request.host}:
        return web.Response(status=403,text="Origin not allowed")
    if len(SOCKETS)>=MAX_SOCKETS: return web.Response(status=503,text="Server busy")
    ws=web.WebSocketResponse(heartbeat=25, timeout=1, max_msg_size=MAX_MESSAGE, compress=False)
    await ws.prepare(request); SOCKETS.add(ws)
    room=member=None
    suspend_ok=True
    recent=deque()
    relay_pacer=BytePacer(RELAY_BYTES_PER_MINUTE, RELAY_SENDER_BURST)
    shared_pacer=request.app[RELAY_PACER]
    try:
        first=await asyncio.wait_for(ws.receive(), timeout=12)
        if first.type!=WSMsgType.TEXT: return ws
        try: data=json.loads(first.data)
        except ValueError: return ws
        if not isinstance(data,dict): return ws
        kind=data.get("t"); rid=data.get("room")
        if data.get("v") != 4:
            await send(ws,{"t":"error","message":"New DropBridge version available. Refresh this page."});return ws
        short = kind=="join-short"
        guest_pub=None
        quick_room=None
        if short:
            now=time.monotonic()
            if not short_attempt(request.remote or "unknown",data.get("code"),now):
                await send(ws,{"t":"error","message":"Too many quick joins. Wait a minute or use an invite link."});return ws
            guest_pub=guest_public_key(data.get("pub"))
            quick_room=resolve_short_code(data.get("code"),data.get("pin"),now)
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
            if rid in ROOMS or len(ROOMS)>=MAX_ROOMS:
                await send(ws,{"t":"error","message":"Unable to create room. Try again."});return ws
            room={"id":rid,"host":pid,"created":time.monotonic(),"members":{pid:member},"away":{}}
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
            member["device_pub"]=guest_public_key(data.get("devicePub"))
            room["members"][pid]=member
            if short:
                # Consume after admission, not after an incorrect lookup.
                drop_short_code(room)
                await send(ws,{"t":"pending","id":pid,"room":rid,"hostId":room["host"],"short":True})
                await send(room["members"][room["host"]]["ws"],{"t":"request","id":pid,"name":member["name"],"short":True,"pub":guest_pub,**({"devicePub":member["device_pub"]} if member["device_pub"] else {})})
            else:
                await send(ws,{"t":"pending","id":pid})
                await send(room["members"][room["host"]]["ws"],{"t":"request","id":pid,"name":member["name"],**({"devicePub":member["device_pub"]} if member["device_pub"] else {})})
        async for msg in ws:
            if room["members"].get(pid) is not member: break
            now=time.monotonic()
            while recent and recent[0]<now-1: recent.popleft()
            recent.append(now)
            if len(recent)>250:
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
            if t=="leave":
                await cleanup_member(room,member)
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
            if t=="short-create" and pid==room["host"]:
                existing=room.get("short_code")
                if existing in SHORT_CODES and now-member.get("short_created_at",-1000)<1:
                    code=existing
                    ttl=max(1,int(SHORT_CODES[code][1]-now))
                else:
                    member["short_created_at"]=now
                    code=create_short_code(room)
                    ttl=SHORT_TTL
                await send(ws,{"t":"short-code","code":code[0],"pin":code[1],"expiresIn":ttl});continue
            if t=="short-key" and pid==room["host"] and dest and dest.get("short") and not dest["approved"] and target!=pid:
                payload=d.get("payload")
                if isinstance(payload,dict) and len(json.dumps(payload))<=20000:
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
                    await remove(room,dest)
                    await dest["ws"].close()
                continue
            if t not in ("key","signal","relay") or not dest or not dest["approved"] or target==pid: continue
            payload=d.get("payload")
            if t=="relay":
                if not isinstance(payload,str) or len(payload)>90000: continue
                await relay_pacer.pace(shared_pacer, len(msg.data.encode("utf-8")))
                if room["members"].get(pid) is not member or room["members"].get(target) is not dest: continue
            elif not isinstance(payload,dict) or len(json.dumps(payload))>20000: continue
            await send(dest["ws"],{"t":t,"from":pid,"payload":payload})
    except (asyncio.TimeoutError, ConnectionError, RuntimeError):
        pass
    finally:
        SOCKETS.discard(ws)
        if room and member:
            await cleanup_member(room,member,suspend=suspend_ok)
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
async def health(request): return web.json_response({"ok":True,"version":"2.1.0","rooms":len(ROOMS)})
async def config(request): return web.json_response({"stun":os.getenv("STUN_URL","stun:stun.l.google.com:19302"),"relayFileLimit":RELAY_FILE_LIMIT,"lanMode":os.getenv("DROPBRIDGE_LAN_MODE")=="1"})
def make_app():
    app=web.Application(middlewares=[security],client_max_size=MAX_MESSAGE)
    app[RELAY_PACER] = BytePacer(RELAY_GLOBAL_BYTES_PER_MINUTE, RELAY_GLOBAL_BURST)
    app.cleanup_ctx.append(context)
    app.router.add_get("/",index);app.router.add_get("/health",health)
    app.router.add_get("/guide",guide)
    app.router.add_get("/robots.txt",robots);app.router.add_get("/sitemap.xml",sitemap)
    app.router.add_get("/config",config);app.router.add_get("/ws",websocket)
    app.router.add_static("/assets",ROOT,show_index=False)
    return app
if __name__=="__main__":
    web.run_app(make_app(),host="0.0.0.0",port=int(os.getenv("PORT",8766)),access_log=None)
