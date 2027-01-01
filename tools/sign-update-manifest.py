"""CI-only signing of the Windows installer manifest; never print key material."""
import base64, hashlib, json, os, sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from desktop.update_key import UPDATE_PUBLIC_KEY
from desktop.updates import ASSET,version_tuple
version=os.environ["VERSION"];version_tuple(version)
private=Ed25519PrivateKey.from_private_bytes(base64.b64decode(os.environ["DROPBRIDGE_UPDATE_KEY_B64"].strip(),validate=True))
pub=base64.b64encode(private.public_key().public_bytes(serialization.Encoding.Raw,serialization.PublicFormat.Raw)).decode()
if not UPDATE_PUBLIC_KEY or pub!=UPDATE_PUBLIC_KEY:raise SystemExit("Update signing key does not match pinned public key")
folder=Path(sys.argv[1]);file=folder/ASSET
h=hashlib.sha256()
with file.open("rb") as f:
    for chunk in iter(lambda:f.read(1024*1024),b""):h.update(chunk)
manifest=json.dumps({"version":version.lstrip("v"),"file":ASSET,"size":file.stat().st_size,"sha256":h.hexdigest()},sort_keys=True,separators=(",",":")).encode()
(folder/"update-manifest.json").write_bytes(manifest)
(folder/"update-manifest.sig").write_bytes(base64.b64encode(private.sign(manifest)))
