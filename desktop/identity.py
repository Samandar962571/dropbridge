"""Persistent device identity and local remembered-device list.
The Windows key is encrypted for the current Windows user via DPAPI.
"""
import base64, hashlib, json, os, re, secrets
from pathlib import Path
from urllib.parse import urlsplit
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from cryptography.exceptions import InvalidSignature
PUB=re.compile(r"^[A-Za-z0-9_-]{87}$")
SIG=re.compile(r"^[A-Za-z0-9_-]{86}$")
ID=re.compile(r"^[a-f0-9]{64}$")
PEER=re.compile(r"^[a-f0-9]{24}$")
NONCE=re.compile(r"^[A-Za-z0-9_-]{22}$")
def b64(data):return base64.urlsafe_b64encode(data).decode().rstrip("=")
def unb64(text):return base64.urlsafe_b64decode(text+"="*((4-len(text)%4)%4))
def challenge_bytes(challenge):
    if not isinstance(challenge,dict) or set(challenge) not in ({"room","guest","host","nonce"},{"room","guest","host","nonce","pair"}):raise ValueError("Invalid challenge")
    room,guest,host,nonce=(challenge[k] for k in ("room","guest","host","nonce"))
    if not all(isinstance(x,str) for x in (room,guest,host,nonce)) or not ID.fullmatch(room) or not PEER.fullmatch(guest) or not PEER.fullmatch(host) or not NONCE.fullmatch(nonce) or guest==host:raise ValueError("Invalid challenge")
    pair=challenge.get("pair")
    if pair is not None:point(pair)
    return (f"DropBridge/device/v1|{room}|{guest}|{host}|{nonce}"+("|short|"+pair if pair is not None else "")).encode()
def point(pub):
    if not isinstance(pub,str) or not PUB.fullmatch(pub):raise ValueError("Invalid public key")
    data=unb64(pub)
    if b64(data)!=pub:raise ValueError("Invalid public key encoding")
    return ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(),data)
def pair_base(value):
    """Only the project's online origin or an exact local network endpoint."""
    if value in (None,""):return ""
    if not isinstance(value,str) or len(value)>200:raise ValueError("Invalid pair origin")
    if value=="https://dropbridge-6oq8.onrender.com":return value
    try:
        from desktop.lan import private_ipv4,LAN_PORT
        parts=urlsplit(value)
        if parts.scheme=="http" and not (parts.path or parts.query or parts.fragment or parts.username or parts.password):
            if private_ipv4(parts.hostname) and parts.port==LAN_PORT and value==f"http://{parts.hostname}:{LAN_PORT}":return value
            # Loopback-only development endpoints used by portable regression tests.
            if parts.hostname=="127.0.0.1" and parts.port and parts.port>=1024 and value==f"http://127.0.0.1:{parts.port}":return value
    except (ValueError,TypeError):pass
    raise ValueError("Invalid pair origin")

def fingerprint(pub):
    point(pub);return hashlib.sha256(unb64(pub)).hexdigest()
def verify(pub,challenge,sig):
    try:
        data=challenge_bytes(challenge)
        if not isinstance(sig,str) or not SIG.fullmatch(sig):return False
        raw=unb64(sig)
        if b64(raw)!=sig or len(raw)!=64:return False
        point(pub).verify(encode_dss_signature(int.from_bytes(raw[:32],"big"),int.from_bytes(raw[32:],"big")),data,ec.ECDSA(hashes.SHA256()))
        return True
    except (ValueError,InvalidSignature,TypeError):return False

class DPAPI:
    def protect(self,data):
        import win32crypt
        return win32crypt.CryptProtectData(data,"DropBridge device key",None,None,None,1)
    def unprotect(self,data):
        import win32crypt
        return win32crypt.CryptUnprotectData(data,None,None,None,1)[1]

def atomic(path,data):
    tmp=path.with_name(path.name+"."+secrets.token_hex(4)+".tmp")
    try:
        tmp.write_bytes(data);os.replace(tmp,path)
    finally:
        if tmp.exists():tmp.unlink()

class DeviceIdentity:
    def __init__(self,directory=None,protector=None):
        # Tests inject a temporary directory and protector; production always
        # uses DPAPI in the current Windows user's local app-data folder.
        self.directory=Path(directory) if directory is not None else Path(os.environ["LOCALAPPDATA"])/"DropBridge"
        self.directory.mkdir(parents=True,exist_ok=True)
        self.protector=protector or DPAPI()
        self.keyfile=self.directory/"device.dpapi"
        self.trustfile=self.directory/"trusted-devices.json"
        self.pairfile=self.directory/"trusted-pairs.dpapi"
        if self.keyfile.exists():
            key=serialization.load_der_private_key(self.protector.unprotect(self.keyfile.read_bytes()),password=None)
            if not isinstance(key,ec.EllipticCurvePrivateKey) or not isinstance(key.curve,ec.SECP256R1):raise ValueError("Invalid stored device key")
            self.key=key
        else:
            self.key=ec.generate_private_key(ec.SECP256R1())
            data=self.key.private_bytes(serialization.Encoding.DER,serialization.PrivateFormat.PKCS8,serialization.NoEncryption())
            atomic(self.keyfile,self.protector.protect(data))
        self.trusted={}
        if self.trustfile.exists():
            raw=json.loads(self.trustfile.read_text(encoding="utf-8"))
            if not isinstance(raw,dict):raise ValueError("Invalid trust store")
            self.trusted={k:v[:32] for k,v in raw.items() if ID.fullmatch(k) and isinstance(v,str)}
        self.pairs={}
        if self.pairfile.exists():
            raw=json.loads(self.protector.unprotect(self.pairfile.read_bytes()))
            if not isinstance(raw,list) or len(raw)>200:raise ValueError("Invalid pair store")
            for rec in raw:
                try:
                    fid=fingerprint(rec["pub"]);role=rec["role"];handle=rec["handle"]
                    if fid not in self.trusted or role not in ("host","guest") or not ID.fullmatch(handle):continue
                    if rec.get("id")!=fid:continue
                    self.pairs[(fid,role)]={"id":fid,"name":self.trusted[fid],"pub":rec["pub"],"handle":handle,"role":role,"base":pair_base(rec.get("base"))}
                except (ValueError,TypeError,KeyError,AttributeError):continue
    @property
    def pub(self):return b64(self.key.public_key().public_bytes(serialization.Encoding.X962,serialization.PublicFormat.UncompressedPoint))
    def info(self):return {"pub":self.pub,"id":fingerprint(self.pub)}
    def sign(self,challenge):
        sig=self.key.sign(challenge_bytes(challenge),ec.ECDSA(hashes.SHA256()))
        r,s=decode_dss_signature(sig)
        return b64(r.to_bytes(32,"big")+s.to_bytes(32,"big"))
    def check(self,pub,challenge,sig):
        if not verify(pub,challenge,sig):return {"valid":False}
        fid=fingerprint(pub);return {"valid":True,"id":fid,"trusted":fid in self.trusted}
    def remember(self,pub,challenge,sig,name):
        result=self.check(pub,challenge,sig)
        if not result.get("valid"):raise ValueError("Device proof not valid")
        if len(self.trusted)>=100 and result["id"] not in self.trusted:raise ValueError("Trust list full")
        self.trusted[result["id"]]=str(name)[:32]
        atomic(self.trustfile,json.dumps(self.trusted,ensure_ascii=False).encode())
        return result["id"]
    def save_pairs(self):
        atomic(self.pairfile,self.protector.protect(json.dumps(list(self.pairs.values()),ensure_ascii=False).encode()))
    def remember_pair(self,pub,challenge,sig,name,handle,role,base=None):
        if not isinstance(handle,str) or not ID.fullmatch(handle) or role not in ("host","guest"):
            raise ValueError("Invalid pair credential")
        base=pair_base(base)
        if not isinstance(name,str) or not name.strip() or len(name)>32 or not name.isprintable():raise ValueError("Invalid device name")
        if fingerprint(pub)==self.info()["id"]:raise ValueError("Cannot remember self")
        # Only persist a rendezvous handle when the remote stable identity has
        # just proven ownership; the trusted loopback UI owns user consent.
        fid=self.remember(pub,challenge,sig,name.strip())
        record={"id":fid,"name":name.strip(),"pub":pub,"handle":handle,"role":role,"base":base}
        self.pairs[(fid,role)]=record
        self.save_pairs()
        return record
    def list_pairs(self):
        return [dict(v,name=self.trusted[k[0]]) for k,v in self.pairs.items() if k[0] in self.trusted]
    def revoke(self,ident):
        if not isinstance(ident,str) or not ID.fullmatch(ident):raise ValueError("Invalid device ID")
        self.trusted.pop(ident,None);atomic(self.trustfile,json.dumps(self.trusted,ensure_ascii=False).encode())
        if any(k[0]==ident for k in self.pairs):
            self.pairs={k:v for k,v in self.pairs.items() if k[0]!=ident}
            self.save_pairs()
    def list(self):return [{"id":k,"name":v} for k,v in self.trusted.items()]
