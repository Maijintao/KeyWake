@echo off
chcp 65001 >nul
title KeyWake - 正在唤醒你的专属 Pad...
set "DIR=%~dp0"
for %%I in ("%DIR%..") do set "USB_ROOT=%%~fI"
set "BIN=%DIR%bin\keywake-win-amd64.exe"
set "KEY=%DIR%bin\key.json"
if not exist "%BIN%" (
  echo [KeyWake] 未找到核心程序: %BIN%
  pause
  exit /b 1
)
"%BIN%" -key "%KEY%" -usb "%USB_ROOT%"
