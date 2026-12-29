@echo off
cd /d "%~dp0"
setlocal
where py >nul 2>&1
if errorlevel 1 (
  where python >nul 2>&1
  if errorlevel 1 (
    echo Python 3.11 or 3.12 is required. Install it from https://www.python.org/downloads/windows/
    pause
    exit /b 1
  )
  set "PYTHON=python"
) else (
  set "PYTHON=py -3"
)
if not exist ".desktop-venv\Scripts\python.exe" (
  %PYTHON% -m venv .desktop-venv
  if errorlevel 1 goto failed
)
".desktop-venv\Scripts\python.exe" -c "import aiohttp,webview,pystray,pyperclip,PIL,psutil,cryptography,win32crypt" >nul 2>&1
if errorlevel 1 (
  ".desktop-venv\Scripts\python.exe" -m pip install -r windows-requirements.txt
  if errorlevel 1 goto failed
)
".desktop-venv\Scripts\python.exe" -m desktop.main
if errorlevel 1 goto failed
exit /b 0
:failed
echo DropBridge desktop could not start. Review the error above.
pause
exit /b 1
