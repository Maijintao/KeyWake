@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -STA -File "%~dp0bin\setup-win.ps1" -KwDir "%~dp0."
