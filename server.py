"""DropBridge signaling and bounded, ciphertext-only relay. No uploaded files."""
import asyncio, json, os, re, secrets, time
from collections import defaultdict, deque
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
MAX_SOCKETS = 400
MAX_ROOMS = 100
RELAY_BYTES_PER_MINUTE = int(os.getenv("RELAY_BYTES_PER_MINUTE", str(60 * 1024 * 1024)))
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

async def roster(room):
    msg = {"t": "roster", "peers": peers(room)}
    await asyncio.gather(*(send(x["ws"], msg) for x in list(room["members"].values()) if x["approved"]))

async def remove(room, member):
    if room["members"].pop(member["id"], None) is None: return
    if member["id"] == room["host"]:
        ROOMS.pop(room["id"], None)
        others = list(room["members"].values())
        room["members"].clear()
        await asyncio.gather(*(send(x["ws"], {"t":"ended"}) for x in others))
        await asyncio.gather(*(x["ws"].close() for x in others))
    else:
        if room["members"].get(room["host"]):
            await send(room["members"][room["host"]]["ws"], {"t":"pending-gone","id":member["id"]})
        await roster(room)

async def expiry(app):
    while True:
        await asyncio.sleep(10)
        now = time.monotonic()
        for room in list(ROOMS.values()):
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
    recent=deque(); relay=deque(); relay_total=0
    try:
        first=await asyncio.wait_for(ws.receive(), timeout=12)
        if first.type!=WSMsgType.TEXT: return ws
        try: data=json.loads(first.data)
        except ValueError: return ws
        if not isinstance(data,dict): return ws
        kind=data.get("t"); rid=data.get("room")
        if data.get("v") != 3:
            await send(ws,{"t":"error","message":"New DropBridge version available. Refresh this page."});return ws
        if not isinstance(rid,str) or not ROOM_RE.fullmatch(rid) or kind not in {"create","join"}:
            await send(ws,{"t":"error","message":"Invalid room"});return ws
        pid=secrets.token_hex(12)
        member={"id":pid,"name":clean_name(data.get("name")),"ws":ws,"approved":kind=="create","joined":time.monotonic()}
        if kind=="create":
            if rid in ROOMS or len(ROOMS)>=MAX_ROOMS:
                await send(ws,{"t":"error","message":"Unable to create room. Try again."});return ws
            room={"id":rid,"host":pid,"created":time.monotonic(),"members":{pid:member}}
            ROOMS[rid]=room
            await send(ws,{"t":"welcome","id":pid,"host":True})
            await roster(room)
        else:
            room=ROOMS.get(rid)
            if not room or len(room["members"])>=MAX_PEERS:
                room=None;await send(ws,{"t":"error","message":"Room unavailable or full."});return ws
            room["members"][pid]=member
            await send(ws,{"t":"pending","id":pid})
            await send(room["members"][room["host"]]["ws"],{"t":"request","id":pid,"name":member["name"]})
        async for msg in ws:
            now=time.monotonic()
            while recent and recent[0]<now-1: recent.popleft()
            recent.append(now)
            if len(recent)>250: await send(ws,{"t":"error","message":"Message rate limit"});break
            if msg.type==WSMsgType.BINARY:
                # The server only routes ciphertext. The source ID is assigned here,
                # not trusted from the client. Both peers must already be approved.
                data=msg.data
                if not member["approved"] or not BINARY_MIN <= len(data) <= BINARY_MAX or not PEER_RE.fullmatch(data[:24]) or data[24]!=0xD2: continue
                target=data[:24].decode("ascii")
                dest=room["members"].get(target)
                if not dest or not dest["approved"] or target==pid: continue
                n=len(data)
                while relay and relay[0][0]<now-60: relay_total-=relay.popleft()[1]
                if relay_total+n>RELAY_BYTES_PER_MINUTE:
                    await send(ws,{"t":"limited","to":target});continue
                relay.append((now,n));relay_total+=n
                await send_binary(dest["ws"],pid.encode("ascii")+data[24:])
                continue
            if msg.type!=WSMsgType.TEXT: break
            try: d=json.loads(msg.data)
            except ValueError: break
            if not isinstance(d,dict): break
            t=d.get("t")
            if t=="leave":
                await remove(room,member)
                break
            if not member["approved"]: continue
            target=d.get("to")
            dest=room["members"].get(target) if isinstance(target,str) else None
            if t in ("approve","deny","kick") and pid==room["host"] and dest and target!=pid:
                if t=="approve" and not dest["approved"]:
                    dest["approved"]=True
                    await send(dest["ws"],{"t":"welcome","id":target,"host":False})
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
                n=len(payload)
                while relay and relay[0][0]<now-60: relay_total-=relay.popleft()[1]
                if relay_total+n>RELAY_BYTES_PER_MINUTE:
                    await send(ws,{"t":"limited","to":target});continue
                relay.append((now,n));relay_total+=n
            elif not isinstance(payload,dict) or len(json.dumps(payload))>20000: continue
            await send(dest["ws"],{"t":t,"from":pid,"payload":payload})
    except (asyncio.TimeoutError, ConnectionError, RuntimeError):
        pass
    finally:
        SOCKETS.discard(ws)
        if room and member:
            await remove(room,member)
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
    return response

async def index(request): return web.FileResponse(ROOT/"index.html")
async def health(request): return web.json_response({"ok":True,"version":"1.2.0","rooms":len(ROOMS)})
async def config(request): return web.json_response({"stun":os.getenv("STUN_URL","stun:stun.l.google.com:19302"),"relayFileLimit":10*1024*1024})
def make_app():
    app=web.Application(middlewares=[security],client_max_size=MAX_MESSAGE)
    app.cleanup_ctx.append(context)
    app.router.add_get("/",index);app.router.add_get("/health",health)
    app.router.add_get("/config",config);app.router.add_get("/ws",websocket)
    app.router.add_static("/assets",ROOT,show_index=False)
    return app
if __name__=="__main__":
    web.run_app(make_app(),host="0.0.0.0",port=int(os.getenv("PORT",8766)),access_log=None)
