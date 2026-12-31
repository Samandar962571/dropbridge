"""Ephemeral, explicit Explorer shares and same-user Windows named-pipe handoff.

Only a user-initiated local launch accepts paths. A loopback UI receives opaque
IDs and bounded byte ranges; it cannot submit paths or enumerate directories.
"""
import json
import os
import re
import secrets
import stat
import tempfile
import zipfile
import threading
import time
from pathlib import Path

MAX_FILES = 20
MAX_FILE = 1024**3
MAX_TOTAL = 4 * MAX_FILE
MAX_RANGE = 96 * 1024
IDLE_SECONDS = 30 * 60
MAX_PACKET = 64 * 1024
MAX_FOLDER_ENTRIES = 4096
MAX_FOLDER_DEPTH = 32
MAX_ARCHIVE_NAME = 1024
FILE_ID = re.compile(r'^[A-Za-z0-9_-]{32}$')


def valid_local_path(value):
    if not isinstance(value, str) or not value or len(value) > 32767 or '\x00' in value:
        return False
    # Do not resolve or access UNC paths, raw device namespaces, or NTFS
    # alternate streams. A literal absolute local path is all we accept.
    if os.name == 'nt':
        return bool(re.match(r'^[A-Za-z]:[\\/]', value) and ':' not in value[2:])
    return Path(value).is_absolute()


def file_signature(st):
    return (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns)


def is_reparse(st):
    return bool(getattr(st, 'st_file_attributes', 0) & getattr(stat, 'FILE_ATTRIBUTE_REPARSE_POINT', 0x400))


def ordinary_file(st):
    return stat.S_ISREG(st.st_mode) and not is_reparse(st)


def ordinary_directory(st):
    return stat.S_ISDIR(st.st_mode) and not is_reparse(st)


def entry_lstat(entry, path, *, windows):
    """Use full file IDs for comparisons with fstat/lstat on Windows.

    Windows DirEntry.stat() returns zero st_dev/st_ino/st_nlink, even
    for normal files. Comparing that cached result to a handle's real
    identity rejects every nested entry. lstat keeps links un-followed.
    """
    return path.lstat() if windows else entry.stat(follow_symlinks=False)


def safe_zip_component(name):
    # Relative portable names only; a ZIP made on POSIX may be extracted on
    # Windows. Reject rather than silently merge/rename an unsafe component.
    if (not name or name in ('.', '..') or name.endswith(('.', ' '))
            or any(ord(c) < 32 or c in '<>:"/\\|?*' for c in name)
            or re.match(r'^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\.|$)', name, re.I)):
        raise ValueError('Unsafe archive name')
    return name


def local_dos_path(value):
    """Normalize a Windows local DOS path, never accept UNC/device paths."""
    import ntpath
    value = os.fspath(value)
    if value.startswith('\\\\?\\'):
        value = value[4:]
    if not re.match(r'^[A-Za-z]:[\\/]', value):
        raise ValueError('Handle path format invalid')
    return ntpath.normcase(ntpath.normpath(value))


def verified_windows_handle_path(fd, path, expected):
    # Compare the opened handle to the resolved local DOS path, rather than
    # comparing a normalized handle path to the original spelling. Windows
    # may expand short names or drive aliases in the handle's final name.
    import ctypes
    from ctypes import wintypes
    import msvcrt
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    get_name = kernel.GetFinalPathNameByHandleW
    get_name.argtypes = (wintypes.HANDLE, wintypes.LPWSTR, wintypes.DWORD, wintypes.DWORD)
    get_name.restype = wintypes.DWORD
    buf = ctypes.create_unicode_buffer(32768)
    size = get_name(msvcrt.get_osfhandle(fd), buf, len(buf), 0)
    if not size:
        raise OSError(ctypes.get_last_error(), 'Cannot resolve file handle')
    if size >= len(buf):
        raise ValueError('Handle path format invalid')
    resolved = os.path.realpath(os.fspath(path), strict=True)
    if local_dos_path(buf.value) != local_dos_path(resolved):
        raise ValueError('Handle path mismatch')
    after = path.lstat()
    if not ordinary_file(after) or file_signature(after) != file_signature(expected):
        raise ValueError('File changed')


def open_verified_file(path, expected, parent_fd=None, *, strict_path=False):
    flags = os.O_RDONLY | getattr(os, 'O_BINARY', 0) | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0)
    fd = os.open(path.name if parent_fd is not None else path, flags, **({'dir_fd':parent_fd} if parent_fd is not None else {}))
    try:
        current = os.fstat(fd)
        if not ordinary_file(current) or file_signature(current) != file_signature(expected):
            raise ValueError('File changed')
        if os.name == 'nt' and strict_path:
            verified_windows_handle_path(fd, path, expected)
        return os.fdopen(fd, 'rb')
    except BaseException:
        os.close(fd)
        raise


def archive_folder(path, expected, limit):
    """Create a bounded private, store-only ZIP snapshot of the selection.

    On POSIX directory handles anchor traversal and O_NOFOLLOW rejects links.
    On Windows, reject all reparse points and verify the canonical file handle
    and directory identities before reading. No archive contains absolute paths.
    """
    top = safe_zip_component(path.name)
    archive = tempfile.TemporaryFile(mode='w+b')
    count = 0
    names = set()
    payload_bytes = 0
    anchors = []
    root_fd = None

    def verify_anchors():
        # Windows has no os.open(dir_fd) equivalent. Reject changed path
        # components immediately, including the selected directory itself.
        for directory, signature in anchors:
            current = directory.lstat()
            if not ordinary_directory(current) or file_signature(current)[:len(signature)] != signature:
                raise ValueError('Folder changed')

    def add_entry(name):
        nonlocal count
        count += 1
        folded = name.rstrip('/').casefold()
        if count > MAX_FOLDER_ENTRIES or len(name.encode('utf-8')) > MAX_ARCHIVE_NAME or folded in names:
            raise ValueError('Folder exceeds archive limits')
        names.add(folded)

    def walk(z, directory, relative, snapshot, depth, fd=None):
        nonlocal payload_bytes
        if depth > MAX_FOLDER_DEPTH:
            raise ValueError('Folder too deep')
        if fd is None:
            anchors.append((directory,file_signature(snapshot)))
            verify_anchors()
        try:
            add_entry(relative + '/')
            z.writestr(relative + '/', b'')
            if archive.tell() > limit:
                raise ValueError('Folder exceeds archive limit')
            with os.scandir(fd if fd is not None else directory) as listing:
                for entry in listing:
                    component = safe_zip_component(entry.name)
                    child = directory / component
                    name = relative + '/' + component
                    before = entry_lstat(entry, child, windows=os.name == 'nt')
                    if ordinary_directory(before):
                        child_fd = None
                        if fd is not None:
                            flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
                            child_fd = os.open(component, flags, dir_fd=fd)
                        try:
                            actual = os.fstat(child_fd) if child_fd is not None else child.lstat()
                            if not ordinary_directory(actual) or file_signature(actual) != file_signature(before):
                                raise ValueError('Folder changed')
                            walk(z, child, name, actual, depth+1, child_fd)
                        finally:
                            if child_fd is not None:
                                os.close(child_fd)
                    elif ordinary_file(before):
                        add_entry(name)
                        payload_bytes += before.st_size
                        if payload_bytes > limit or archive.tell() + before.st_size > limit:
                            raise ValueError('Folder exceeds archive limit')
                        if fd is None:
                            verify_anchors()
                        with open_verified_file(child, before, fd, strict_path=True) as f, z.open(name, 'w') as dest:
                            if fd is None:
                                verify_anchors()
                            remaining = before.st_size
                            while remaining:
                                chunk = f.read(min(256 * 1024, remaining))
                                if not chunk:
                                    raise ValueError('File changed')
                                dest.write(chunk)
                                remaining -= len(chunk)
                            if f.read(1) or file_signature(os.fstat(f.fileno())) != file_signature(before):
                                raise ValueError('File changed')
                        if archive.tell() > limit:
                            raise ValueError('Folder exceeds archive limit')
                    else:
                        # No links, junctions, pipes, devices, or partial ZIPs.
                        raise ValueError('Folder contains unsupported entries')
            if fd is not None and file_signature(os.fstat(fd)) != file_signature(snapshot):
                raise ValueError('Folder changed')
            if fd is None:
                verify_anchors()
        finally:
            if fd is None:
                anchors.pop()

    try:
        if limit <= 0 or not path.is_absolute() or '..' in path.parts:
            raise ValueError('Invalid folder')
        if os.name == 'nt':
            # Verify all existing parent components without following links.
            # A root directory is deliberately not a valid folder selection.
            for parent in reversed(path.parents):
                st = parent.lstat()
                if not ordinary_directory(st):
                    raise ValueError('Folder redirected')
                anchors.append((parent,file_signature(st)[:2]))
        else:
            # Starting at the filesystem root avoids following a link in
            # any ancestor of the selection, not only its final component.
            root_fd = os.open(path.anchor, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            for component in path.parts[1:]:
                child_fd = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=root_fd)
                os.close(root_fd)
                root_fd = child_fd
            if file_signature(os.fstat(root_fd)) != file_signature(expected):
                raise ValueError('Folder changed')
        with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_STORED, allowZip64=False) as z:
            walk(z, path, top, expected, 0, root_fd)
        if archive.tell() > limit:
            raise ValueError('Folder exceeds archive limit')
        archive.flush()
        archive.seek(0)
        return archive
    except BaseException:
        archive.close()
        raise
    finally:
        if root_fd is not None:
            os.close(root_fd)


_SAFE_REJECTION_REASONS = frozenset({
    'Unsafe archive name', 'File changed', 'File redirected', 'Folder changed',
    'Handle path format invalid', 'Handle path mismatch',
    'Folder exceeds archive limits', 'Folder exceeds archive limit', 'Folder too deep',
    'Folder contains unsupported entries', 'Invalid folder', 'Folder redirected',
})


def safe_rejection_reason(exc):
    # Do not log selected paths, file names, or arbitrary OS error text.
    if isinstance(exc, OSError):
        return f"OS error (errno={exc.errno}, winerror={getattr(exc, 'winerror', None)})"
    if type(exc) is ValueError and len(exc.args) == 1 and isinstance(exc.args[0], str) and exc.args[0] in _SAFE_REJECTION_REASONS:
        return exc.args[0]
    return type(exc).__name__


class PendingShares:
    """Open file handles and temporary folder ZIP snapshots; no path disclosure."""
    def __init__(self, *, max_files=MAX_FILES, max_file=MAX_FILE, max_total=MAX_TOTAL, ttl=IDLE_SECONDS, clock=time.monotonic, diagnostics=False):
        self.diagnostics = diagnostics
        self.last_rejection = None
        self.max_files, self.max_file, self.max_total, self.ttl = max_files, max_file, max_total, ttl
        self.clock = clock
        self._entries = {}
        self._rejected = 0
        self._lock = threading.RLock()
        self._closed = False

    def _remove(self, key):
        entry = self._entries.pop(key, None)
        if entry:
            entry['file'].close()
        return bool(entry)

    def _prune(self):
        now = self.clock()
        for key, entry in list(self._entries.items()):
            if now - entry['touched'] >= self.ttl:
                self._remove(key)

    def enqueue(self, values):
        """Accept explicit local files or bounded folder ZIP snapshots."""
        if not isinstance(values, list):
            return {'accepted': 0, 'rejected': 1}
        rejected = max(0, len(values) - MAX_FILES)
        accepted = 0
        with self._lock:
            if self._closed:
                return {'accepted': 0, 'rejected': len(values)}
            self._prune()
            for value in values[:MAX_FILES]:
                opened = None
                try:
                    if not valid_local_path(value) or len(self._entries) >= self.max_files:
                        raise ValueError()
                    path = Path(value)
                    before = path.lstat()
                    source_sig = file_signature(before)
                    if any(e['source_signature'] == source_sig for e in self._entries.values()):
                        raise ValueError()
                    remaining = min(self.max_file, self.max_total - sum(e['size'] for e in self._entries.values()))
                    if remaining < 0:
                        raise ValueError()
                    if ordinary_directory(before):
                        opened = archive_folder(path, before, remaining)
                        display = path.name[:176] + '.zip'
                    elif ordinary_file(before) and before.st_size <= remaining:
                        opened = open_verified_file(path,before)
                        display = ''.join(c if ord(c) >= 32 else '_' for c in path.name)[:180] or 'file'
                    else:
                        raise ValueError()
                    st = os.fstat(opened.fileno())
                    sig = file_signature(st)
                    if not ordinary_file(st) or st.st_size > remaining:
                        raise ValueError()
                    key = secrets.token_urlsafe(24)
                    self._entries[key] = {'file': opened, 'name': display, 'size': st.st_size,
                                          'signature': sig, 'source_signature': source_sig, 'touched': self.clock()}
                    opened = None
                    accepted += 1
                except (OSError, ValueError, zipfile.LargeZipFile, UnicodeError) as exc:
                    if self.diagnostics:
                        self.last_rejection = safe_rejection_reason(exc)
                    rejected += 1
                finally:
                    if opened is not None:
                        opened.close()
            self._rejected = min(1000, self._rejected + rejected)
        return {'accepted': accepted, 'rejected': rejected}

    def list(self):
        with self._lock:
            self._prune()
            return {'files': [{'id': key, 'name': ent['name'], 'size': ent['size']}
                              for key, ent in self._entries.items()], 'rejected': self._rejected}

    def discard(self, key):
        if not isinstance(key, str) or not FILE_ID.fullmatch(key):
            return False
        with self._lock:
            self._prune()
            return self._remove(key)

    def clear_rejected(self):
        with self._lock:
            self._rejected = 0

    def read_range(self, key, start, end):
        """Return (data, file_size) for one inclusive range only.

        Handles pin the original selected file. Size/mtime changes invalidate
        the share rather than sending content modified after review.
        """
        if not isinstance(key, str) or not FILE_ID.fullmatch(key):
            raise KeyError()
        with self._lock:
            self._prune()
            entry = self._entries.get(key)
            if not entry:
                raise KeyError()
            if not (isinstance(start, int) and isinstance(end, int) and 0 <= start <= end < entry['size'] and end-start+1 <= MAX_RANGE):
                raise ValueError('Invalid range')
            f = entry['file']
            try:
                if file_signature(os.fstat(f.fileno())) != entry['signature']:
                    raise OSError('File changed')
                f.seek(start)
                data = f.read(end-start+1)
                if len(data) != end-start+1 or file_signature(os.fstat(f.fileno())) != entry['signature']:
                    raise OSError('File changed')
            except OSError:
                self._remove(key)
                raise
            entry['touched'] = self.clock()
            return data, entry['size']

    def expire(self):
        with self._lock:self._prune()

    def close(self):
        with self._lock:
            self._closed = True
            for key in list(self._entries):
                self._remove(key)


def _pipe_security():
    """Per-user and per-session name; no remote named-pipe clients."""
    import ctypes
    import pywintypes
    import win32api
    import win32con
    import win32security
    process = win32api.GetCurrentProcess()
    token = win32security.OpenProcessToken(process, win32con.TOKEN_QUERY)
    try:
        sid = win32security.GetTokenInformation(token, win32security.TokenUser)[0]
    finally:
        token.Close()
    session = ctypes.c_uint()
    if not ctypes.windll.kernel32.ProcessIdToSessionId(os.getpid(), ctypes.byref(session)):
        raise OSError('Cannot resolve interactive Windows session')
    sid_name = win32security.ConvertSidToStringSid(sid)
    name = r'\\.\pipe\DropBridge-ExternalShare-v2-' + sid_name + '-' + str(session.value)
    acl = win32security.ACL()
    acl.AddAccessAllowedAce(win32security.ACL_REVISION, 0x1F01FF, sid)  # FILE_ALL_ACCESS, current user only
    sd = win32security.SECURITY_DESCRIPTOR()
    sd.SetSecurityDescriptorOwner(sid, False)
    sd.SetSecurityDescriptorDacl(True, acl, False)
    attrs = pywintypes.SECURITY_ATTRIBUTES()
    attrs.SECURITY_DESCRIPTOR = sd
    attrs.bInheritHandle = False
    return name, attrs


def handoff_windows(paths, timeout=18):
    """Forward explicit Explorer launch arguments to the existing tray app."""
    import win32pipe
    name, _ = _pipe_security()
    payload = json.dumps(paths[:MAX_FILES], ensure_ascii=False, separators=(',', ':')).encode('utf-8')
    if len(payload) > MAX_PACKET:
        raise OSError('Selected paths exceed launch limit')
    deadline = time.monotonic() + timeout
    while True:
        try:
            reply = win32pipe.CallNamedPipe(name, payload, 1024, 500)
            summary = json.loads(reply)
            if not isinstance(summary, dict) or not isinstance(summary.get('accepted'), int) or not isinstance(summary.get('rejected'), int):
                raise OSError('Invalid share acknowledgement')
            summary['rejected'] += max(0, len(paths)-MAX_FILES)
            return summary
        except Exception as exc:
            # Retry only if another process has not created/listens on its
            # pipe yet. Never resend after a write/read ambiguous failure.
            if getattr(exc, 'winerror', None) not in (2, 121, 231) or time.monotonic() >= deadline:
                raise OSError('Existing DropBridge did not accept the share. Try opening it first.') from exc
            time.sleep(.15)


class WindowsShareListener:
    def __init__(self, shares, notify):
        self.shares, self.notify = shares, notify
        self.stop_event = threading.Event()
        self.ready = threading.Event()
        self.error = None
        self.thread = threading.Thread(target=self._listen, name='DropBridge local share', daemon=True)

    def start(self):
        self.thread.start()
        if not self.ready.wait(5) or self.error is not None:
            raise OSError('Could not create local sharing pipe') from self.error

    def stop(self):
        self.stop_event.set()
        self.thread.join(3)

    def _listen(self):
        import win32pipe
        import win32file
        handle = None
        try:
            name, attrs = _pipe_security()
            # FILE_FLAG_FIRST_PIPE_INSTANCE rejects a previously squatted
            # name. PIPE_REJECT_REMOTE_CLIENTS is supported on Windows 10/11.
            handle = win32pipe.CreateNamedPipe(name, win32pipe.PIPE_ACCESS_DUPLEX | 0x00080000,
                win32pipe.PIPE_TYPE_MESSAGE | win32pipe.PIPE_READMODE_MESSAGE | win32pipe.PIPE_NOWAIT | 0x8,
                1, 1024, MAX_PACKET, 500, attrs)
            self.ready.set()
            while not self.stop_event.is_set():
                try:
                    result = win32pipe.ConnectNamedPipe(handle, None)
                    if result == 536:  # ERROR_PIPE_LISTENING
                        self.stop_event.wait(.05)
                        continue
                    # PIPE_NOWAIT's initial call can succeed merely because
                    # the instance entered listening state, not because a
                    # client connected. Confirm a client before reading.
                    try:win32pipe.GetNamedPipeClientProcessId(handle)
                    except Exception:
                        self.stop_event.wait(.05)
                        continue
                except Exception as exc:
                    error = getattr(exc, 'winerror', None)
                    if error == 536:
                        self.stop_event.wait(.05)
                        continue
                    if error == 232:  # client disappeared before we read
                        win32pipe.DisconnectNamedPipe(handle)
                        continue
                    if error != 535:  # ERROR_PIPE_CONNECTED is a valid connection
                        raise
                try:
                    payload = None
                    deadline = time.monotonic() + 2
                    while time.monotonic() < deadline and not self.stop_event.is_set():
                        try:
                            code, data = win32file.ReadFile(handle, MAX_PACKET)
                            if code == 234:  # ERROR_MORE_DATA: packet too large
                                break
                            if code == 0 and data:
                                payload = data
                                break
                        except Exception as exc:
                            if getattr(exc, 'winerror', None) not in (232, 536):
                                break
                        self.stop_event.wait(.025)
                    result = {'accepted': 0, 'rejected': 1}
                    if payload:
                        try:
                            values = json.loads(payload.decode('utf-8'))
                            result = self.shares.enqueue(values)
                            self.notify()
                        except (UnicodeError, ValueError):
                            pass
                    try:
                        win32file.WriteFile(handle, json.dumps(result).encode('ascii'))
                        # DisconnectNamedPipe discards unread data. Give the
                        # client a bounded interval to read/close; a stuck
                        # same-user client must not block the listener forever.
                        deadline = time.monotonic() + 1
                        while time.monotonic() < deadline and not self.stop_event.is_set():
                            try:
                                win32pipe.PeekNamedPipe(handle, 0)
                            except Exception:
                                break
                            self.stop_event.wait(.025)
                    except Exception:
                        pass
                finally:
                    try:
                        win32pipe.DisconnectNamedPipe(handle)
                    except Exception:
                        pass
        except Exception as exc:
            self.error = exc
            self.ready.set()
        finally:
            if handle is not None:
                handle.Close()
