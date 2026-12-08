@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist .venv (
  py -3 -m venv .venv || python -m venv .venv
  .venv\Scripts\pip install -r requirements.txt
)
if "%BOT_TOKEN%"=="" set /p BOT_TOKEN=Вставте токен бота від @BotFather: 
.venv\Scripts\python -u bot.py
pause
