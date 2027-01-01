import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import base64, hashlib, json, tempfile, unittest
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from desktop import updates

class UpdateSecurityTests(unittest.TestCase):
    def setUp(self):
        self.key=Ed25519PrivateKey.generate()
        self.pub=base64.b64encode(self.key.public_key().public_bytes(
            serialization.Encoding.Raw,serialization.PublicFormat.Raw)).decode()
        self.data=b"test installer content"
        self.manifest={"version":"2.3.0","file":updates.ASSET,"size":len(self.data),
                       "sha256":hashlib.sha256(self.data).hexdigest()}
    def signed(self,m):
        raw=json.dumps(m,sort_keys=True,separators=(",",":")).encode()
        return raw,base64.b64encode(self.key.sign(raw))
    def test_version_and_hosts(self):
        self.assertGreater(updates.version_tuple("v2.10.0"),updates.version_tuple("2.9.99"))
        for bad in ("2.3","v2.3.0-beta","../../2.3.0",None):
            with self.assertRaises(ValueError):updates.version_tuple(bad)
        for url in ("http://github.com/a","https://github.com.evil.test/a",
                    "https://user@github.com/a","file:///tmp/a"):
            with self.assertRaises(ValueError):updates.safe_url(url)
    def test_signature_and_binding(self):
        raw,sig=self.signed(self.manifest)
        self.assertEqual(updates.verify_manifest(raw,sig,"v2.3.0",self.pub),self.manifest)
        for args in ((raw+b" ",sig,"v2.3.0",self.pub),(raw,sig,"v2.4.0",self.pub),
                     (raw,sig,"v2.3.0","")):
            with self.assertRaises(ValueError):updates.verify_manifest(*args)
        for change in ({"file":"evil.exe"},{"size":-1},{"size":True},{"sha256":"x"}):
            raw,sig=self.signed(dict(self.manifest,**change))
            with self.assertRaises(ValueError):updates.verify_manifest(raw,sig,"v2.3.0",self.pub)
    def test_reverify_before_install_and_no_downgrade(self):
        raw,sig=self.signed(self.manifest)
        with tempfile.TemporaryDirectory() as tmp:
            d=Path(tmp);(d/"manifest.json").write_bytes(raw);(d/"manifest.sig").write_bytes(sig)
            (d/updates.ASSET).write_bytes(self.data)
            self.assertEqual(updates.verified_installer(d,"2.2.3",self.pub),d/updates.ASSET)
            with self.assertRaises(ValueError):updates.verified_installer(d,"2.3.0",self.pub)
            (d/updates.ASSET).write_bytes(b"x"*len(self.data))
            with self.assertRaises(ValueError):updates.verified_installer(d,"2.2.3",self.pub)


class DownloadTests(unittest.TestCase):
    setUp=UpdateSecurityTests.setUp
    signed=UpdateSecurityTests.signed
    def test_download_rejects_corruption_and_cleans_partial(self):
        from unittest.mock import patch
        import io
        raw,sig=self.signed(self.manifest)
        with tempfile.TemporaryDirectory() as tmp:
            def meta(url,limit):
                return raw if url.endswith(".json") else sig
            with patch.object(updates,"small",side_effect=meta),patch.object(updates,"request",return_value=io.BytesIO(b"x"*len(self.data))):
                with self.assertRaises(ValueError):updates.stage_release("v2.3.0",tmp,public_key=self.pub)
            self.assertFalse((Path(tmp)/"download.part").exists())
            self.assertFalse((Path(tmp)/updates.ASSET).exists())
    def test_download_verified(self):
        from unittest.mock import patch
        import io
        raw,sig=self.signed(self.manifest)
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(updates,"small",side_effect=lambda url,limit:raw if url.endswith(".json") else sig),patch.object(updates,"request",return_value=io.BytesIO(self.data)):
                result=updates.stage_release("v2.3.0",tmp,public_key=self.pub)
            self.assertEqual(result,self.manifest)
            self.assertEqual(updates.verified_installer(tmp,"2.2.3",self.pub).read_bytes(),self.data)

if __name__=="__main__":unittest.main()
