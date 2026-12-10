@echo off
cd /d "%~dp0"
python server\app.py --port 8080 --open
pause
