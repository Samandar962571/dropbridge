"""Explicit private IPv4 LAN hosting/joining, no discovery or external dependency."""
import ipaddress
from pathlib import Path
PRIVATE_NETS=tuple(ipaddress.ip_network(x) for x in ("10.0.0.0/8","172.16.0.0/12","192.168.0.0/16","169.254.0.0/16"))
LAN_PORT=8766

def private_ipv4(address):
    try:ip=ipaddress.IPv4Address(address)
    except (ValueError,TypeError):return False
    return any(ip in net for net in PRIVATE_NETS)

def lan_url(address):
    if not private_ipv4(address):raise ValueError("Enter a private LAN IPv4 address, e.g. 192.168.1.10")
    return f"http://{address}:{LAN_PORT}"

def adapters():
    import psutil,socket
    result=[]
    try:state=psutil.net_if_stats();addresses=psutil.net_if_addrs()
    except OSError:return []
    for name,addrs in addresses.items():
        if name in state and not state[name].isup:continue
        for a in addrs:
            if a.family==socket.AF_INET and private_ipv4(a.address):result.append((name,a.address))
    return result

def preferred_adapters():
    """Prefer the interface used by the OS, then physical networks over VPNs."""
    import socket
    choices=adapters()
    route=None
    try:
        with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as sock:
            sock.connect(("1.1.1.1",443)) # route lookup only; no packet sent
            route=sock.getsockname()[0]
    except OSError:pass
    return sorted(choices,key=lambda x:(x[1]!=route,any(v in x[0].lower() for v in ("virtual","vethernet","vmware","virtualbox","vpn","tunnel","loopback"))))

async def select_recommended(online_url,choices,probe=None):
    """Online signaling supports phones, and WebRTC already tries LAN first."""
    if probe is None:
        from aiohttp import ClientSession,ClientTimeout
        async def probe():
            import asyncio,ssl
            from urllib.parse import urlsplit
            try:
                async with ClientSession(timeout=ClientTimeout(total=6,connect=4),trust_env=False) as session:
                    async with session.get(online_url+"/health",allow_redirects=False) as r:
                        return r.status in (200,502,503,504)
            except (asyncio.TimeoutError,OSError):
                # Render can be asleep even when the internet works. A
                # verified TLS connection to its edge means we should keep
                # phone-compatible online pairing rather than wrongly hide QR.
                host=urlsplit(online_url).hostname
                if not host:return False
                reader,writer=await asyncio.wait_for(asyncio.open_connection(host,443,ssl=ssl.create_default_context(),server_hostname=host),timeout=5)
                writer.close()
                try:await asyncio.wait_for(writer.wait_closed(),timeout=1)
                except Exception:pass
                return True
    try:
        if await probe():return "online",None,"Online available · local direct preferred per device"
    except Exception:pass
    if choices:return "host",choices[0][1],"Online unavailable · offline LAN selected"
    return "online",None,"No private network detected · retry online when connected"
