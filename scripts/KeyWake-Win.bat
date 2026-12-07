@echo off
chcp 65001 >nul
title KeyWake - 正在唤醒你的专属 Pad...
set "ROOT=%~dp0"
set "BIN=%ROOT%.keywake\keywake-win-amd64.exe"
set "KEY=%ROOT%.keywake\key.json"
if not exist "%BIN%" (
  echo [KeyWake] 未找到核心程序: %BIN%
  pause
  exit /b 1
)
"%BIN%" -key "%KEY%" -usb "%ROOT%"
