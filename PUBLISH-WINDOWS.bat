@echo off
setlocal
cd /d "%~dp0"
where git >nul 2>nul || (echo Git not found. Install from https://git-scm.com/download/win & pause & exit /b 1)
where gh >nul 2>nul || (echo GitHub CLI not found. Install from https://cli.github.com/ & pause & exit /b 1)
gh auth status -h github.com || (echo Run gh auth login -h github.com -p https -w -s workflow first. & pause & exit /b 1)
for /f "delims=" %%U in ('gh api user --jq .login') do set "OWNER=%%U"
if not defined OWNER (echo Unable to identify GitHub account. & pause & exit /b 1)
echo This creates PUBLIC %OWNER%/dropbridge and pushes the source files.
echo No existing repository will be overwritten.
set /p "CONFIRM=Type YES to continue: "
if /i not "%CONFIRM%"=="YES" exit /b 0
gh repo view %OWNER%/dropbridge >nul 2>nul
if not errorlevel 1 (echo Repository already exists. Stopping. & pause & exit /b 1)
if exist .git (echo Existing Git repository detected. Stopping. & pause & exit /b 1)
git init -b main || exit /b 1
git config user.name "%OWNER%"
for /f "delims=" %%I in ('gh api user --jq .id') do set "USERID=%%I"
if not defined USERID exit /b 1
git config user.email "%USERID%+%OWNER%@users.noreply.github.com"
git add . || exit /b 1
git commit -m "Initial DropBridge V1 web release" || exit /b 1
gh repo create %OWNER%/dropbridge --public --description "Private cross-device file, link and clipboard sharing" --source=. --remote=origin --push || (echo Publish failed. Review the error above. & pause & exit /b 1)
echo Open https://github.com/%OWNER%/dropbridge
pause
