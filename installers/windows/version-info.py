"""Generate the PyInstaller PE VERSIONINFO resource from the canonical version."""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def version_resource(version: str) -> str:
    match = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?", version)
    if match is None:
        raise ValueError(f"Invalid package version: {version}")
    numbers = tuple(map(int, match.groups())) + (0,)
    if any(number > 65535 for number in numbers):
        raise ValueError("Windows version components must be 0-65535.")
    props = {
        "CompanyName": "DropBridge",
        "FileDescription": "DropBridge file sharing",
        "FileVersion": version,
        "InternalName": "DropBridge",
        "LegalCopyright": "Copyright (c) 2026 DropBridge contributors.",
        "OriginalFilename": "DropBridge.exe",
        "ProductName": "DropBridge",
        "ProductVersion": version,
    }
    strings = ",\n          ".join(f"StringStruct({key!r}, {value!r})" for key, value in props.items())
    return f"""VSVersionInfo(
  ffi=FixedFileInfo(
    filevers={numbers!r}, prodvers={numbers!r},
    mask=0x3f, flags=0x0, OS=0x40004, fileType=0x1, subtype=0x0, date=(0, 0)),
  kids=[
    StringFileInfo([
      StringTable('040904B0', [
          {strings}
      ])
    ]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])])
  ]
)
"""


if __name__ == "__main__":
    version = json.loads((ROOT / "package.json").read_text(encoding="utf-8"))["version"]
    path = ROOT / "build" / "installer" / "version-info.txt"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(version_resource(version), encoding="utf-8")
    print(f"Generated Windows version info for {version}.")
