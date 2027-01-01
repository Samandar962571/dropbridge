"""Base64 raw Ed25519 public key for release update manifests.

Empty means in-app installation is disabled. Run tools/configure-update-key.py
once on a trusted machine, commit ONLY this public file, and store the private
key in the DROPBRIDGE_UPDATE_KEY_B64 GitHub Actions secret.
"""
UPDATE_PUBLIC_KEY = ""
