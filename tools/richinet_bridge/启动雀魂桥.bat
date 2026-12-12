@echo off
title Majsoul Bridge - riichi_arise
cd /d "%~dp0"
python mahjong_bridge.py --verbose --dump ms.jsonl %*
echo.
echo ===== Bridge exited. Press any key to close =====
pause >nul
