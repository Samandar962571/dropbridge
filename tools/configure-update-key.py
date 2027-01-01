"""Run once on a trusted machine. Never commit the private key."""
import argparse, base64, os
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
p=argparse.ArgumentParser();p.add_argument("--private-key-file",required=True)
args=p.parse_args()
root=Path(__file__).resolve().parents[1];dest=Path(args.private_key_file).resolve()
if dest.is_relative_to(root):raise SystemExit("Private key must be outside the repository")
if dest.exists():raise SystemExit("Refusing to overwrite existing key")
key=Ed25519PrivateKey.generate()
raw=key.private_bytes(serialization.Encoding.Raw,serialization.PrivateFormat.Raw,serialization.NoEncryption())
pub=key.public_key().public_bytes(serialization.Encoding.Raw,serialization.PublicFormat.Raw)
fd=os.open(dest,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
with os.fdopen(fd,"wb") as f:f.write(base64.b64encode(raw)+b"\n")
(root/"desktop/update_key.py").write_text('"""Pinned release update public key."""\nUPDATE_PUBLIC_KEY = '+repr(base64.b64encode(pub).decode())+'\n')
print("Public key written to desktop/update_key.py. Back up the private file securely and set DROPBRIDGE_UPDATE_KEY_B64 to its contents in GitHub Actions secrets.")
