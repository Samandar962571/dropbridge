"""Non-sensitive device appearance and pairing preferences, local to Windows."""
import json, socket
from pathlib import Path
from desktop.identity import atomic

class Preferences:
    THEMES=("light","dark","indigo","mint","sunset","mono")
    PAIR_FIELDS=("remember","shareIdentity","autoApprove")
    def __init__(self,directory):
        self.file=Path(directory)/"preferences.json"
        self.file.parent.mkdir(parents=True,exist_ok=True)
        self.theme="light"
        self.name="".join(c for c in socket.gethostname() if c.isprintable()).strip()[:32] or "My computer"
        self.pair={field:True for field in self.PAIR_FIELDS}
        self.workspace={"mode":"normal","autoFiles":True,"autoSend":False,"autoTransfers":True,"lanFirst":True,"connectionChoice":"auto"}
        try:
            data=json.loads(self.file.read_text(encoding="utf-8"))
            value=data.get("theme")
            if value in self.THEMES:self.theme=value
            name=data.get("name")
            if isinstance(name,str) and 0<len(name)<=32 and name.isprintable():self.name=name
            for field in self.PAIR_FIELDS:
                value=data.get("pair",{}).get(field)
                if isinstance(value,bool):self.pair[field]=value
            saved=data.get("workspace",{})
            if saved.get("mode") in ("normal","chat","clipboard"):self.workspace["mode"]=saved["mode"]
            for field in ("autoFiles","autoSend","autoTransfers","lanFirst"):
                if isinstance(saved.get(field),bool):self.workspace[field]=saved[field]
            choice=saved.get("connectionChoice")
            self.workspace["connectionChoice"]=choice if choice in ("auto","online","host","join") else ("auto" if self.workspace["lanFirst"] else "online")
        except (OSError,ValueError,TypeError,AttributeError):pass

    def _save(self,theme=None,name=None,pair=None,workspace=None):
        atomic(self.file,json.dumps({"theme":self.theme if theme is None else theme,
                                     "name":self.name if name is None else name,
                                     "pair":self.pair if pair is None else pair,
                                     "workspace":self.workspace if workspace is None else workspace},ensure_ascii=False).encode())
    def set_theme(self,theme):
        if theme not in self.THEMES:raise ValueError("Invalid theme")
        self._save(theme=theme)
        self.theme=theme
        return {"theme":theme}

    def set_name(self,name):
        if not isinstance(name,str) or not name.strip() or len(name)>32 or not name.isprintable():raise ValueError("Invalid device name")
        name=name.strip()
        self._save(name=name)
        self.name=name
        return {"name":name}

    def pair_preferences(self):
        return dict(self.pair)
    def set_pair_preferences(self,data):
        values={field:data[field] for field in self.PAIR_FIELDS if field in data}
        if not values or any(not isinstance(v,bool) for v in values.values()):raise ValueError("Invalid pairing preferences")
        updated={**self.pair,**values}
        self._save(pair=updated)
        self.pair=updated
        return dict(updated)

    def workspace_preferences(self):
        return dict(self.workspace)

    def set_workspace_preferences(self,data):
        values={field:data[field] for field in ("mode","autoFiles","autoSend","autoTransfers","lanFirst","connectionChoice") if field in data}
        if not values or ("mode" in values and values["mode"] not in ("normal","chat","clipboard")) or any(field in values and not isinstance(values[field],bool) for field in ("autoFiles","autoSend","autoTransfers","lanFirst")):
            raise ValueError("Invalid workspace preferences")
        if "connectionChoice" in values and values["connectionChoice"] not in ("auto","online","host","join"):
            raise ValueError("Invalid connection preference")
        if "connectionChoice" in values:
            values["lanFirst"]=values["connectionChoice"]!="online"
        elif "lanFirst" in values:
            values["connectionChoice"]="auto" if values["lanFirst"] else "online"
        updated={**self.workspace,**values}
        self._save(workspace=updated)
        self.workspace=updated
        return dict(updated)
