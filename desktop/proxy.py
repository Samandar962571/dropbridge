"""Loopback-only trusted UI proxy. The server relays already-encrypted WebSocket messages."""
import asyncio, hmac, html, secrets, socket
from pathlib import Path
from urllib.parse import urlsplit
from aiohttp import web, ClientSession, ClientTimeout, WSMsgType
from desktop.clipboard import Clipboard, MAX_TEXT, fingerprint
from desktop.lan import private_ipv4
PROJECT_URL="https://dropbridge-6oq8.onrender.com"
MAX_FRAME=96*1024
ROOT=Path(__file__).resolve().parents[1]/"web"
HOST=web.AppKey("host",str)
CLIENT=web.AppKey("client",ClientSession)

def create_app(clipboard,*,identity=None,upstream=PROJECT_URL,root=ROOT,mode_control=None,preferences=None):
    upstream=upstream.rstrip("/")
    parsed=urlsplit(upstream)
    if parsed.scheme!="https" and not (parsed.scheme=="http" and (parsed.hostname=="127.0.0.1" or private_ipv4(parsed.hostname))):
        raise ValueError("HTTPS upstream required")
    if parsed.path or parsed.query or parsed.fragment or parsed.username or parsed.password:raise ValueError("Invalid upstream")
    if preferences is None and identity is not None:
        from desktop.preferences import Preferences
        preferences=Preferences(identity.directory)
    token=secrets.token_urlsafe(32)
    active_sockets=0;switching=False
    @web.middleware
    async def security(request,handler):
        # A malicious website cannot send an authenticated cross-origin
        # clipboard request or use DNS rebinding to access this local service.
        if request.host != app[HOST]:raise web.HTTPForbidden()
        origin=request.headers.get("Origin")
        if origin and origin!="http://"+app[HOST]:raise web.HTTPForbidden()
        response=await handler(request)
        if not isinstance(response,web.WebSocketResponse):
            response.headers.update({"Cache-Control":"no-store","X-Content-Type-Options":"nosniff","Referrer-Policy":"no-referrer",
                "X-Frame-Options":"DENY","Content-Security-Policy":"default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self' ws:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"})
        return response
    app=web.Application(middlewares=[security],client_max_size=128*1024)
    app[HOST]=""
    async def context(a):
        a[CLIENT]=ClientSession(timeout=ClientTimeout(total=90),trust_env=False)
        yield
        await a[CLIENT].close()
        clipboard.pause()
    app.cleanup_ctx.append(context)
    async def index(request):
        body=(root/"index.html").read_text(encoding="utf-8")
        metas=f'<meta name="dropbridge-native-token" content="{html.escape(token)}"><meta name="dropbridge-native-base" content="{html.escape(upstream)}">'
        if mode_control:metas+=f'<meta name="dropbridge-native-mode" content="{html.escape(mode_control.mode)}">'
        if preferences:metas+=f'<meta name="dropbridge-native-theme" content="{preferences.theme}"><meta name="dropbridge-native-name" content="{html.escape(preferences.name)}">'
        body=body.replace("<head>","<head>"+metas,1).replace("· V2.1.0","· Windows V2.1.0")
        return web.Response(text=body,content_type="text/html")
    async def config(request):
        try:
            async with app[CLIENT].get(upstream+"/config",allow_redirects=False) as r:
                if r.status!=200:raise RuntimeError("Server unavailable")
                data=await r.json()
            return web.json_response(data)
        except Exception:raise web.HTTPServiceUnavailable(text="DropBridge is waking or offline. Retry.")
    async def native(request):
        nonlocal upstream,switching
        if not hmac.compare_digest(request.headers.get("X-DropBridge-Native",""),token):raise web.HTTPForbidden()
        try:
            data=await request.json()
            action=data.get("action");text=data.get("text")
            if action=="theme-set":
                if preferences is None:raise ValueError("Theme persistence unavailable")
                return web.json_response(preferences.set_theme(data.get("theme")))
            if action=="name-set":
                if preferences is None:raise ValueError("Name persistence unavailable")
                return web.json_response(preferences.set_name(data.get("name")))
            if action=="mode-info":
                if mode_control is None:raise ValueError("Mode controls unavailable")
                return web.json_response(mode_control.info())
            if action=="mode-set":
                if mode_control is None:raise ValueError("Mode controls unavailable")
                if switching or active_sockets:return web.json_response({"error":"Leave the current room and try again."},status=409)
                switching=True
                try:
                    upstream=await mode_control.change_mode(data.get("mode"),data.get("address"))
                    clipboard.pause()
                    return web.json_response(mode_control.info())
                except ValueError as e:return web.json_response({"error":str(e)},status=400)
                except Exception:return web.json_response({"error":"Could not change connection. Check adapter or local port."},status=503)
                finally:switching=False
            if action=="status":return web.json_response(clipboard.status())
            if action.startswith("device-"):
                if identity is None:raise ValueError("Device identity unavailable")
                if action=="device-info":return web.json_response(identity.info())
                if action=="device-sign":return web.json_response({"signature":identity.sign(data.get("challenge"))})
                if action=="device-check":return web.json_response(identity.check(data.get("pub"),data.get("challenge"),data.get("signature")))
                if action=="device-remember":return web.json_response({"id":identity.remember(data.get("pub"),data.get("challenge"),data.get("signature"),data.get("name","Device"))})
                if action=="device-list":return web.json_response({"devices":identity.list()})
                if action=="device-revoke":identity.revoke(data.get("id"));return web.json_response({"devices":identity.list()})
                raise ValueError()
            if action=="pause":clipboard.pause();return web.json_response(clipboard.status())
            if action=="configure":
                if not isinstance(data.get("send"),bool) or not isinstance(data.get("receive"),bool) or not isinstance(data.get("allowSingleWords",False),bool):raise ValueError()
                return web.json_response(clipboard.configure(data["send"],data["receive"],data.get("allowSingleWords",False)))
            if action=="poll":return web.json_response(clipboard.poll())
            if action=="paste":
                value=clipboard.backend.paste()
                return web.json_response({"text":value[:MAX_TEXT]})
            if action in ("copy","receive"):
                if not isinstance(text,str) or len(text)>MAX_TEXT:raise ValueError()
                if action=="receive":return web.json_response({"copied":clipboard.write_auto(text)})
                clipboard.backend.copy(text)
                # Manual copy within DropBridge is not a new outbound event.
                if clipboard.send:clipboard.last=fingerprint(text)
                return web.json_response({"copied":True})
            raise ValueError()
        except (TypeError,ValueError,AttributeError):raise web.HTTPBadRequest()
        except Exception:raise web.HTTPServiceUnavailable(text="Clipboard is busy or unavailable.")
    async def ws(request):
        nonlocal active_sockets
        if request.headers.get("Origin")!="http://"+app[HOST] or not hmac.compare_digest(request.query.get("native",""),token):raise web.HTTPForbidden()
        if switching:raise web.HTTPServiceUnavailable(text="Connection mode is changing")
        active_sockets+=1
        remote=None;local=web.WebSocketResponse(heartbeat=25,max_msg_size=MAX_FRAME,compress=False)
        try:
            # Establish upstream before local upgrade: if waking, browser remains connecting.
            remote=await app[CLIENT].ws_connect(upstream+"/ws",origin=upstream,heartbeat=25,max_msg_size=MAX_FRAME,compress=0)
            await local.prepare(request)
            async def pipe(src,dst):
                async for msg in src:
                    if msg.type==WSMsgType.TEXT:await dst.send_str(msg.data)
                    elif msg.type==WSMsgType.BINARY:await dst.send_bytes(msg.data)
                    else:break
            tasks=[asyncio.create_task(pipe(local,remote)),asyncio.create_task(pipe(remote,local))]
            done,pending=await asyncio.wait(tasks,return_when=asyncio.FIRST_COMPLETED)
            for t in pending:t.cancel()
            await asyncio.gather(*tasks,return_exceptions=True)
        except (Exception,asyncio.CancelledError):
            if not local.prepared:raise web.HTTPServiceUnavailable(text="Room server unavailable")
        finally:
            clipboard.pause()
            if remote is not None:await remote.close()
            if local.prepared:await local.close()
            active_sockets-=1
        return local
    async def guide(request):return web.FileResponse(root/"guide.html")
    app.router.add_get("/",index);app.router.add_get("/guide",guide)
    app.router.add_get("/config",config);app.router.add_post("/native/clipboard",native);app.router.add_get("/ws",ws)
    app.router.add_static("/assets",root,show_index=False)
    return app

async def bind(app):
    sock=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
    sock.bind(("127.0.0.1",0));sock.listen(128);sock.setblocking(False)
    app[HOST]=f"127.0.0.1:{sock.getsockname()[1]}"
    runner=web.AppRunner(app,access_log=None);await runner.setup()
    site=web.SockSite(runner,sock);await site.start()
    return runner,"http://"+app[HOST]
