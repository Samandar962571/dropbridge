"""Non-sensitive native display preferences, local to the Windows user."""
import json
from pathlib import Path
from desktop.identity import atomic

class Preferences:
    def __init__(self,directory):
        self.file=Path(directory)/"preferences.json"
        self.file.parent.mkdir(parents=True,exist_ok=True)
        self.theme="light";self.name=""
        try:
            data=json.loads(self.file.read_text(encoding="utf-8"))
            value=data.get("theme")
            if value in ("dark","light"):self.theme=value
            name=data.get("name")
            if isinstance(name,str) and 0<len(name)<=32 and name.isprintable():self.name=name
        except (OSError,ValueError,TypeError,AttributeError):pass

    def set_theme(self,theme):
        if theme not in ("dark","light"):raise ValueError("Invalid theme")
        atomic(self.file,json.dumps({"theme":theme,"name":self.name}).encode())
        self.theme=theme
        return {"theme":theme}

    def set_name(self,name):
        if not isinstance(name,str) or not name.strip() or len(name)>32 or not name.isprintable():raise ValueError("Invalid device name")
        name=name.strip()
        atomic(self.file,json.dumps({"theme":self.theme,"name":name}).encode())
        self.name=name
        return {"name":name}
