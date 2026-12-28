@echo off
cd /d "%~dp0"
where python >nul 2>nul
if errorlevel 1 (
 echo Install Python from https://www.python.org/downloads/ then reopen this file.
 pause
 exit /b 1
)
python -m pip install -r requirements.txt
if errorlevel 1 (
 pause
 exit /b 1
)
echo Open http://localhost:8766
python server.py
pause
