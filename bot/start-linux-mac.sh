#!/bin/sh
cd "$(dirname "$0")"
[ -d .venv ] || { python3 -m venv .venv && .venv/bin/pip install -r requirements.txt; }
[ -n "$BOT_TOKEN" ] || { printf 'Вставте токен бота від @BotFather: '; read BOT_TOKEN; export BOT_TOKEN; }
exec .venv/bin/python -u bot.py
