"""Room-scoped clipboard state. Never persist clipboard content or send by default."""
import re, hashlib
from urllib.parse import urlsplit, parse_qsl

MAX_TEXT=16000
SENSITIVE=re.compile(r"(?i)\b(?:password|passphrase|secret|api[_ -]?key|access[_ -]?token|authorization|otp|one[- ]time code|verification code|recovery phrase|seed phrase)\b")
TOKEN=re.compile(r"[A-Za-z0-9_+/=-]{32,}")
NUMERIC=re.compile(r"\d{4,12}")
def safe_auto_text(text,allow_single_words=False):
    if not isinstance(text,str) or not text.strip() or len(text)>MAX_TEXT: return False
    text=text.strip()
    if SENSITIVE.search(text) or "-----BEGIN " in text or NUMERIC.fullmatch(text.replace(" ","")): return False
    if re.match(r"(?i)^https?://",text):
        try:
            url=urlsplit(text)
            if not url.hostname or url.username or url.password or url.fragment.startswith("join="):return False
            if any(re.search(r"(?i)token|secret|pass|key|auth|code|signature|session|credential",k) for k,v in parse_qsl(url.query)):return False
            if any(TOKEN.fullmatch(v) for k,v in parse_qsl(url.query)):return False
            if TOKEN.search(url.path) or TOKEN.search(url.fragment):return False
            return True
        except ValueError:return False
    # Short ordinary words or sentences OK; opaque strings and dense tokens
    # require explicit manual send. No heuristic can recognize every secret.
    if TOKEN.search(text):return False
    if not re.search(r"\s",text):
        # Explicit per-room opt-in: only short alphabetic words, no digits,
        # symbols or dense tokens. A simple password can still look ordinary.
        return bool(allow_single_words and len(text)<=24 and text.isalpha())
    return True

def fingerprint(text):
    return hashlib.sha256(text.encode("utf-8","surrogatepass")).digest() if isinstance(text,str) else None

class Clipboard:
    def __init__(self, backend):
        self.backend=backend;self.send=False;self.receive=False;self.single_words=False;self.last=None
    def pause(self):
        self.send=self.receive=self.single_words=False;self.last=None
    def status(self):
        return {"send":self.send,"receive":self.receive}
    def configure(self,send,receive,single_words=False):
        if send and not self.send:
            self.last=fingerprint(self.backend.paste()) # do not retain or transmit old clipboard
        if not send:self.last=None
        self.send=bool(send);self.receive=bool(receive);self.single_words=bool(single_words and (send or receive))
        return self.status()
    def poll(self):
        if not self.send:return {"text":None,**self.status()}
        value=self.backend.paste()
        if fingerprint(value)==self.last:return {"text":None,**self.status()}
        self.last=fingerprint(value)
        allowed=safe_auto_text(value,self.single_words)
        return {"text":value if allowed else None,"skipped":not allowed,**self.status()}
    def write_auto(self,text):
        if not self.receive or not safe_auto_text(text,self.single_words):return False
        self.backend.copy(text)
        if self.send:self.last=fingerprint(text)
        return True
