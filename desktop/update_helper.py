"""Frozen, short-lived update handoff. Never accepts a caller-supplied path."""
import ctypes, os, subprocess, sys
from pathlib import Path
from desktop.updates import verified_installer,current_version

def apply(parent):
    if os.name!="nt" or not getattr(sys,"frozen",False) or not str(parent).isdigit():return 2
    kernel=ctypes.WinDLL("kernel32",use_last_error=True)
    kernel.OpenProcess.restype=ctypes.c_void_p
    kernel.OpenProcess.argtypes=(ctypes.c_uint32,ctypes.c_int,ctypes.c_uint32)
    kernel.WaitForSingleObject.argtypes=(ctypes.c_void_p,ctypes.c_uint32)
    kernel.CloseHandle.argtypes=(ctypes.c_void_p,)
    handle=kernel.OpenProcess(0x00100000,False,int(parent)) # SYNCHRONIZE
    if handle:
        try:
            if kernel.WaitForSingleObject(handle,60000)!=0:return 3
        finally:kernel.CloseHandle(handle)
    elif ctypes.get_last_error()!=87: # ERROR_INVALID_PARAMETER means process already exited
        return 3
    directory=Path(os.environ["LOCALAPPDATA"])/"DropBridge"/"updates"
    try:
        installer=verified_installer(directory,current_version())
        subprocess.Popen([str(installer),"/CLOSEAPPLICATIONS","/DROPBRIDGERESTART=1"],close_fds=True)
        return 0
    except Exception:return 4
