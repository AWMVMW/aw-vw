@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo ============================================
echo   VW Server
echo.
echo   Panel (this PC): http://localhost:8000
echo   LAN access    : http://^<your-LAN-IP^>:8000
echo   Find LAN IP   : run ipconfig, use IPv4 address
echo.
echo   Phone and PC must be on the same WiFi.
echo ============================================
call ".venv\Scripts\activate.bat"
".venv\Scripts\python.exe" run.py
pause
