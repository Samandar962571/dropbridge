"""User-selected Windows save destinations. No filesystem paths accepted from JS."""
import os, secrets, threading
from pathlib import Path
from desktop.identity import atomic

MAX_SIZE=1024**3
MAX_CHUNK=1024*1024

def safe_name(name):
    if not isinstance(name,str):raise ValueError("Invalid filename")
    name=''.join('_' if c in '<>:"/\\|?*' or ord(c)<32 else c for c in name).strip(' .')[:180] or 'download'
    if name.split('.')[0].upper() in {'CON','PRN','AUX','NUL',*(f'COM{i}' for i in range(1,10)),*(f'LPT{i}' for i in range(1,10))}:name='_'+name
    return name

class SaveLocations:
    def __init__(self, directory):
        self.file=Path(directory)/'save-location.json'
        self.mode='ask';self.folder=None;self.dialog=None;self.open_files={};self.lock=threading.Lock()
        try:
            import json
            data=json.loads(self.file.read_text(encoding='utf-8'))
            folder=Path(data.get('folder',''))
            if data.get('mode')=='custom' and folder.is_absolute() and folder.is_dir():
                self.mode='custom';self.folder=folder
        except (OSError,ValueError,TypeError):pass
        # Installer handoff is consumed once; no registry value is accepted
        # from the web UI. Existing settings remain intact unless setup chose
        # a new destination.
        if os.name=='nt':
            try:
                import winreg
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER,r'Software\DropBridge',0,winreg.KEY_READ|winreg.KEY_SET_VALUE|winreg.KEY_WOW64_64KEY) as key:
                    value,_=winreg.QueryValueEx(key,'InitialSaveFolder')
                    if value and Path(value).is_absolute() and Path(value).is_dir():
                        self.mode,self.folder='custom',Path(value)
                    else:self.mode,self.folder='ask',None
                    self._save()
                    winreg.DeleteValue(key,'InitialSaveFolder')
            except (OSError,ValueError,TypeError):pass
    def info(self):
        return {'mode':self.mode,'folder':str(self.folder) if self.folder else ''}
    def _save(self):
        import json
        atomic(self.file,json.dumps(self.info()).encode())
    def choose_folder(self):
        if not self.dialog:raise ValueError('Folder picker unavailable')
        selected=self.dialog('folder','')
        if not selected:return self.info()
        folder=Path(selected).resolve()
        if not folder.is_dir():raise ValueError('Folder unavailable')
        old=self.mode,self.folder
        self.mode,self.folder='custom',folder
        try:self._save()
        except OSError:self.mode,self.folder=old;raise
        return self.info()
    def ask(self):
        old=self.mode,self.folder
        self.mode,self.folder='ask',None
        try:self._save()
        except OSError:self.mode,self.folder=old;raise
        return self.info()
    def begin(self,name,size):
        if not isinstance(size,int) or isinstance(size,bool) or not 0<=size<=MAX_SIZE:raise ValueError('Invalid file size')
        name=safe_name(name)
        mode=self.mode
        if mode=='custom':
            if not self.folder or not self.folder.is_dir():raise ValueError('Custom folder unavailable. Choose a new folder.')
            # Exclusive creation prevents overwriting existing files or following links.
            base=self.folder.resolve()
            for n in range(1000):
                path=base/(name if n==0 else f'{Path(name).stem} ({n}){Path(name).suffix}')
                try:stream=path.open('xb');break
                except FileExistsError:continue
            else:raise ValueError('Too many files with the same name')
        else:
            if not self.dialog:raise ValueError('Save picker unavailable')
            selected=self.dialog('save',name)
            if not selected:raise ValueError('Save cancelled')
            path=Path(selected)
            # The OS save dialog confirms overwrite. Stage first so failure
            # cannot truncate a previously existing file.
            import tempfile
            fd,tmp=tempfile.mkstemp(prefix='.dropbridge-',suffix='.part',dir=path.parent)
            stream=os.fdopen(fd,'wb');path=Path(tmp)
            final=Path(selected)
        if mode=='custom':final=path
        token=secrets.token_urlsafe(24)
        with self.lock:
            if len(self.open_files)>=8:
                stream.close();path.unlink(missing_ok=True);raise ValueError('Too many active saves')
            self.open_files[token]=[stream,path,final,size,0]
        return token
    def write(self,token,data):
        with self.lock:
            item=self.open_files.get(token)
            if not item or len(data)>MAX_CHUNK or item[4]+len(data)>item[3]:raise ValueError('Invalid save chunk')
            item[0].write(data);item[4]+=len(data)
    def end(self,token,commit):
        with self.lock:item=self.open_files.pop(token,None)
        if not item:return
        stream,path,final,size,written=item
        try:
            stream.close()
            if commit and written==size:
                if path!=final:os.replace(path,final)
                return
            if commit:raise ValueError('Incomplete file')
        finally:
            if path!=final or not commit or written!=size:
                try:path.unlink(missing_ok=True)
                except OSError:pass
    def close(self):
        for token in list(self.open_files):self.end(token,False)
