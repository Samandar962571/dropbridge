"""User-selected Windows save destinations. Never accept filesystem paths from JS."""
import os
import secrets
import tempfile
import threading
from pathlib import Path
from desktop.identity import atomic

MAX_SIZE = 1024**3
MAX_CHUNK = 1024 * 1024


def safe_name(name):
    if not isinstance(name, str):
        raise ValueError("Invalid filename")
    name = ''.join('_' if c in '<>:"/\\|?*' or ord(c) < 32 else c for c in name).strip(' .')[:180] or 'download'
    if name.split('.')[0].upper() in {'CON','PRN','AUX','NUL',*(f'COM{i}' for i in range(1,10)),*(f'LPT{i}' for i in range(1,10))}:
        name = '_' + name
    return name


def publish_unique(staged, folder, name):
    """Publish a complete file without replacing an existing destination.

    Windows rename is no-replace. On POSIX, link is atomic and no-replace.
    Fail closed on filesystems without the required operation.
    """
    for n in range(1000):
        candidate = folder / (name if n == 0 else f'{Path(name).stem} ({n}){Path(name).suffix}')
        try:
            if os.name == 'nt':
                os.rename(staged, candidate)
            else:
                os.link(staged, candidate)
            return candidate
        except FileExistsError:
            continue
    raise ValueError('Too many files with the same name')


class SaveLocations:
    def __init__(self, directory):
        self.file = Path(directory) / 'save-location.json'
        self.mode = 'ask'
        self.folder = self.dialog = None
        self.open_files = {}
        self.lock = threading.Lock()
        try:
            import json
            data = json.loads(self.file.read_text(encoding='utf-8'))
            folder = Path(data.get('folder', ''))
            if data.get('mode') == 'custom' and folder.is_absolute() and folder.is_dir():
                self.mode, self.folder = 'custom', folder
        except (OSError, ValueError, TypeError):
            pass
        if os.name == 'nt':
            try:
                import winreg
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r'Software\DropBridge', 0,
                                    winreg.KEY_READ | winreg.KEY_SET_VALUE | winreg.KEY_WOW64_64KEY) as key:
                    value, _ = winreg.QueryValueEx(key, 'InitialSaveFolder')
                    if value and Path(value).is_absolute() and Path(value).is_dir():
                        self.mode, self.folder = 'custom', Path(value)
                    else:
                        self.mode, self.folder = 'ask', None
                    self._save()
                    winreg.DeleteValue(key, 'InitialSaveFolder')
            except (OSError, ValueError, TypeError):
                pass

    def info(self):
        return {'mode': self.mode, 'folder': str(self.folder) if self.folder else ''}

    def _save(self):
        import json
        atomic(self.file, json.dumps(self.info()).encode())

    def choose_folder(self):
        if not self.dialog:
            raise ValueError('Folder picker unavailable')
        selected = self.dialog('folder', '')
        if not selected:
            return self.info()
        folder = Path(selected).resolve()
        if not folder.is_dir():
            raise ValueError('Folder unavailable')
        old = self.mode, self.folder
        self.mode, self.folder = 'custom', folder
        try:
            self._save()
        except OSError:
            self.mode, self.folder = old
            raise
        return self.info()

    def ask(self):
        old = self.mode, self.folder
        self.mode, self.folder = 'ask', None
        try:
            self._save()
        except OSError:
            self.mode, self.folder = old
            raise
        return self.info()

    def begin(self, name, size):
        if not isinstance(size, int) or isinstance(size, bool) or not 0 <= size <= MAX_SIZE:
            raise ValueError('Invalid file size')
        name = safe_name(name)
        custom = self.mode == 'custom'
        if custom:
            if not self.folder or not self.folder.is_dir():
                raise ValueError('Custom folder unavailable. Choose a new folder.')
            final = self.folder.resolve() / name
        else:
            if not self.dialog:
                raise ValueError('Save picker unavailable')
            selected = self.dialog('save', name)
            if not selected:
                raise ValueError('Save cancelled')
            final = Path(selected).absolute()
        # Stage on the destination filesystem. No completed name is visible
        # until the complete, flushed file can be published.
        with self.lock:
            if len(self.open_files) >= 8:
                raise ValueError('Too many active saves')
            fd, tmp = tempfile.mkstemp(prefix='.dropbridge-', suffix='.part', dir=final.parent)
            stream = os.fdopen(fd, 'wb')
            token = secrets.token_urlsafe(24)
            self.open_files[token] = [stream, Path(tmp), final, size, 0, custom]
        return token

    def write(self, token, data):
        with self.lock:
            item = self.open_files.get(token) if isinstance(token, str) else None
            if not item or len(data) > MAX_CHUNK or item[4] + len(data) > item[3]:
                raise ValueError('Invalid save chunk')
            written = item[0].write(data)
            if written != len(data):
                raise OSError('Incomplete disk write')
            item[4] += written

    def end(self, token, commit):
        with self.lock:
            item = self.open_files.pop(token, None) if isinstance(token, str) else None
        if not item:
            if commit:
                raise ValueError('Unknown or expired save token')
            return
        stream, staged, final, size, written, custom = item
        if not commit or written != size:
            try:
                stream.close()
            finally:
                staged.unlink(missing_ok=True)
            if commit:
                raise ValueError('Incomplete file')
            return
        try:
            stream.flush()
            os.fsync(stream.fileno())
        finally:
            stream.close()
        # Keep the completed staging file if publication fails. Never delete
        # a pre-existing user file. In Ask mode the OS dialog confirmed overwrite.
        if custom:
            publish_unique(staged, final.parent, final.name)
            try:
                staged.unlink(missing_ok=True)
            except OSError:
                pass  # The final file is already committed.
        else:
            os.replace(staged, final)

    def close(self):
        with self.lock:
            tokens = list(self.open_files)
        for token in tokens:
            self.end(token, False)
