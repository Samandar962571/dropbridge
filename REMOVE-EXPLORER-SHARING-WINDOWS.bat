@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0ENABLE-EXPLORER-SHARING-WINDOWS.ps1" -Remove
if errorlevel 1 echo Local-test shortcut could not be removed.
pause
