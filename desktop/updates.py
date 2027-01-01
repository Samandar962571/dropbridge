"""Official GitHub releases, signed update manifests and bounded downloads."""
import base64, hashlib, json, os, re
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import Request, build_opener, HTTPRedirectHandler
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from desktop.update_key import UPDATE_PUBLIC_KEY

REPO = "Samandar962571/dropbridge"
API = f"https://api.github.com/repos/{REPO}/releases/latest"
ASSET = "DropBridge-Setup-x64.exe"
MAX_SIZE = 300 * 1024 * 1024
HOSTS = {"api.github.com", "github.com", "release-assets.githubusercontent.com",
         "objects.githubusercontent.com", "github-releases.githubusercontent.com"}

def current_version():
    return json.loads((Path(__file__).resolve().parents[1]/"package.json").read_text(encoding="utf-8"))["version"]

def version_tuple(value):
    if not isinstance(value,str) or not re.fullmatch(r"v?\d{1,6}\.\d{1,3}\.\d{1,3}",value):
        raise ValueError("Invalid stable version")
    return tuple(map(int,value.lstrip("v").split(".")))

def safe_url(url):
    u=urlsplit(url)
    if u.scheme!="https" or u.hostname not in HOSTS or u.username or u.password or u.port not in (None,443):
        raise ValueError("Unexpected update URL")
    return url

class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        safe_url(newurl)
        return super().redirect_request(req,fp,code,msg,headers,newurl)

def request(url):
    req=Request(safe_url(url),headers={"User-Agent":"DropBridge-Updater","Accept":"application/vnd.github+json"})
    return build_opener(SafeRedirect()).open(req,timeout=30)

def small(url,limit=1024*1024):
    with request(url) as r:
        data=r.read(limit+1)
    if len(data)>limit:raise ValueError("Update metadata too large")
    return data

def asset_url(tag,name):
    version_tuple(tag)
    if name not in (ASSET,"update-manifest.json","update-manifest.sig"):
        raise ValueError("Unexpected update asset")
    return f"https://github.com/{REPO}/releases/download/{tag}/{name}"

def check_release(current):
    release=json.loads(small(API))
    if release.get("draft") or release.get("prerelease"):return None
    tag=release.get("tag_name","")
    if version_tuple(tag)<=version_tuple(current):return None
    names={a.get("name"):a for a in release.get("assets",[]) if isinstance(a,dict)}
    return {"version":tag.lstrip("v"),"tag":tag,"canInstall":bool(UPDATE_PUBLIC_KEY and
            all(n in names for n in (ASSET,"update-manifest.json","update-manifest.sig")))}

def verify_manifest(raw,signature,tag,public_key=UPDATE_PUBLIC_KEY):
    if not public_key:raise ValueError("Release update key is not configured")
    try:
        key=Ed25519PublicKey.from_public_bytes(base64.b64decode(public_key,validate=True))
        key.verify(base64.b64decode(signature.strip(),validate=True),raw)
        m=json.loads(raw)
    except Exception as exc:raise ValueError("Invalid signed update manifest") from exc
    if (m.get("version")!=tag.lstrip("v") or m.get("file")!=ASSET or
        not isinstance(m.get("size"),int) or isinstance(m["size"],bool) or not 0<m["size"]<=MAX_SIZE or
        not isinstance(m.get("sha256"),str) or not re.fullmatch(r"[a-f0-9]{64}",m["sha256"])):
        raise ValueError("Update manifest does not match release")
    return m

def stage_release(tag,directory,progress=lambda *_:None,public_key=UPDATE_PUBLIC_KEY):
    raw=small(asset_url(tag,"update-manifest.json"),16384)
    sig=small(asset_url(tag,"update-manifest.sig"),1024)
    manifest=verify_manifest(raw,sig,tag,public_key)
    directory=Path(directory);directory.mkdir(parents=True,exist_ok=True)
    tmp=directory/"download.part"; dest=directory/ASSET
    digest=hashlib.sha256();total=0
    try:
        with request(asset_url(tag,ASSET)) as src, tmp.open("wb") as out:
            while True:
                block=src.read(256*1024)
                if not block:break
                total+=len(block)
                if total>manifest["size"]:raise ValueError("Update size mismatch")
                out.write(block);digest.update(block);progress(total,manifest["size"])
        if total!=manifest["size"] or digest.hexdigest()!=manifest["sha256"]:
            raise ValueError("Update integrity check failed")
        os.replace(tmp,dest)
        # Keep the signed metadata next to the installer for re-verification.
        (directory/"manifest.json").write_bytes(raw);(directory/"manifest.sig").write_bytes(sig)
        return manifest
    finally:
        tmp.unlink(missing_ok=True)

def verified_installer(directory,current,public_key=UPDATE_PUBLIC_KEY):
    directory=Path(directory)
    raw=(directory/"manifest.json").read_bytes();sig=(directory/"manifest.sig").read_bytes()
    # The version is untrusted until signature verification succeeds.
    version=json.loads(raw).get("version","")
    tag="v"+version
    if version_tuple(tag)<=version_tuple(current):raise ValueError("Update is not newer")
    m=verify_manifest(raw,sig,tag,public_key)
    path=directory/ASSET
    if path.stat().st_size!=m["size"]:raise ValueError("Staged update size changed")
    h=hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda:f.read(256*1024),b""):h.update(block)
    if h.hexdigest()!=m["sha256"]:raise ValueError("Staged update was modified")
    return path
