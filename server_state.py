"""Per-application signaling state and explicit deployment configuration."""
import ipaddress
import os
from collections import deque

MIB = 1024 * 1024

class ServerState:
    """One independent room registry and configuration per aiohttp application."""
    def __init__(self, *, lan_mode=None, stun_url=None, relay_bytes_per_minute=None,
                 relay_global_bytes_per_minute=None, trusted_proxy_hops=None, rooms_per_client=None):
        self.lan_mode = os.getenv("DROPBRIDGE_LAN_MODE") == "1" if lan_mode is None else bool(lan_mode)
        self.stun_url = os.getenv("STUN_URL", "stun:stun.l.google.com:19302") if stun_url is None else stun_url
        self.relay_file_limit = (1024 if self.lan_mode else 50) * MIB
        self.relay_bytes_per_minute = max(1, int(relay_bytes_per_minute if relay_bytes_per_minute is not None else os.getenv("RELAY_BYTES_PER_MINUTE", (32*60 if self.lan_mode else 120)*MIB)))
        self.relay_global_bytes_per_minute = max(1, int(relay_global_bytes_per_minute if relay_global_bytes_per_minute is not None else os.getenv("RELAY_GLOBAL_BYTES_PER_MINUTE", (64*60 if self.lan_mode else 480)*MIB)))
        self.relay_sender_burst = (4 if self.lan_mode else 2) * MIB
        self.trusted_proxy_hops = max(0, min(10, int(trusted_proxy_hops if trusted_proxy_hops is not None else os.getenv("TRUSTED_PROXY_HOPS", "0"))))
        self.rooms_per_client = max(1, int(rooms_per_client if rooms_per_client is not None else os.getenv("ROOMS_PER_CLIENT", "5")))
        self.rooms = {}
        self.sockets = set()
        self.short_codes = {}
        self.short_attempts = deque()
        self.trusted_routes = {}
        self.trusted_attempts = deque()

def client_address(request, state):
    """Use only the configured hop from the right; the default ignores XFF."""
    remote = request.remote or "unknown"
    if not state.trusted_proxy_hops:
        return remote
    # Operator must only expose this service through the configured proxies.
    parts = request.headers.get("X-Forwarded-For", "").split(",")
    if len(parts) < state.trusted_proxy_hops or len(parts) > 32:
        return remote
    try:
        return str(ipaddress.ip_address(parts[-state.trusted_proxy_hops].strip()))
    except ValueError:
        return remote
