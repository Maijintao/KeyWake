@echo off
title KeyWake v0.2
taskkill /F /IM keywake-win-amd64.exe >nul 2>&1
set "EXE=%~dp0bin\keywake-win-amd64.exe"
set "KEY=%~dp0bin\key.json"
if not exist "%EXE%" (
  echo [KeyWake] Missing binary: "%EXE%"
  pause
  exit /b 1
)
"%EXE%" -key "%KEY%" -usb "%~dp0.."
pause
