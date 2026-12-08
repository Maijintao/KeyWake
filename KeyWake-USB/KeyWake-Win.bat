@echo off
title KeyWake v1.1
taskkill /F /IM keywake-win-amd64.exe >nul 2>&1
taskkill /F /IM cloudflared-win-amd64.exe >nul 2>&1
set "EXE=%~dp0bin\keywake-win-amd64.exe"
set "KEY=%~dp0bin\key.json"
set "CF=%~dp0bin\cloudflared-win-amd64.exe"
set "LOG=%~dp0keywake-win.log"
if not exist "%EXE%" (
  echo [KeyWake] Missing binary: "%EXE%"
  pause
  exit /b 1
)
"%EXE%" -key "%KEY%" -usb "%~dp0.." -cf "%CF%" -log "%LOG%"
if errorlevel 1 pause
