"""Non-sensitive native display preferences, local to the Windows user."""
import json
from pathlib import Path
from desktop.identity import atomic

class Preferences:
    def __init__(self,directory):
        self.file=Path(directory)/"preferences.json"
        self.file.parent.mkdir(parents=True,exist_ok=True)
        self.theme="light"
        try:
            value=json.loads(self.file.read_text(encoding="utf-8")).get("theme")
            if value in ("dark","light"):self.theme=value
        except (OSError,ValueError,TypeError,AttributeError):pass

    def set_theme(self,theme):
        if theme not in ("dark","light"):raise ValueError("Invalid theme")
        atomic(self.file,json.dumps({"theme":theme}).encode())
        self.theme=theme
        return {"theme":theme}
