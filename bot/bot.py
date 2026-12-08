"""Telegram-бот: відключення світла за адресою (hoe.com.ua), перевірка щохвилини.

Запуск:  BOT_TOKEN=123:abc python bot.py
"""
import hashlib
import json
import logging
import os
import sqlite3
import threading
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

import requests

import hoe

TOKEN = os.environ.get("BOT_TOKEN", "").strip()
INTERVAL = int(os.environ.get("CHECK_INTERVAL", "60"))
WARN_MIN = int(os.environ.get("WARN_MINUTES", "15"))
DB_PATH = os.environ.get("DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "svitlo.db"))
TZ = ZoneInfo("Europe/Kyiv")
API = f"https://api.telegram.org/bot{TOKEN}/"

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("svitlo")

db_lock = threading.Lock()
db = sqlite3.connect(DB_PATH, check_same_thread=False)
db.executescript(
    """
CREATE TABLE IF NOT EXISTS users(
  chat_id INTEGER PRIMARY KEY,
  step TEXT, city_id INTEGER, city TEXT, street_id INTEGER, street TEXT, house TEXT,
  active INTEGER DEFAULT 1
);
CREATE TABLE IF NOT EXISTS state(
  chat_id INTEGER PRIMARY KEY, hash TEXT, off INTEGER, warned TEXT
);
"""
)
for _col in ("queue TEXT", "qhash TEXT", "queue_at REAL"):
    try:
        db.execute(f"ALTER TABLE users ADD COLUMN {_col}")
    except sqlite3.OperationalError:
        pass
SCHEDULE = {"blocks": [], "at": 0.0}


def q(sql, args=(), one=False):
    with db_lock:
        cur = db.execute(sql, args)
        db.commit()
        rows = cur.fetchall()
    return (rows[0] if rows else None) if one else rows


def tg(method, **data):
    for k, v in list(data.items()):
        if isinstance(v, (dict, list)):
            data[k] = json.dumps(v, ensure_ascii=False)
    try:
        r = requests.post(API + method, data=data, timeout=60)
        j = r.json()
        if not j.get("ok"):
            log.warning("tg %s: %s", method, j)
            if j.get("error_code") == 403 and "chat_id" in data:  # бот заблоковано
                q("UPDATE users SET active=0 WHERE chat_id=?", (int(data["chat_id"]),))
        return j
    except Exception as e:  # noqa: BLE001
        log.warning("tg %s failed: %s", method, e)
        return {}


def send(chat, text, kb=None):
    extra = {"reply_markup": kb} if kb else {}
    return tg("sendMessage", chat_id=chat, text=text, **extra)


MENU = {
    "keyboard": [[{"text": "💡 Стан зараз"}, {"text": "📊 Графік черг"}], [{"text": "📍 Змінити адресу"}, {"text": "🔕 Вимкнути"}]],
    "resize_keyboard": True,
}


def hm(d):
    return d.strftime("%H:%M")


def queue_lines(queue, blocks):
    out = []
    for b in blocks:
        if queue in b["queues"]:
            tag = "➕ додатково " if b.get("extra") else ""
            out.append(f"• {tag}{b['queues'][queue]}\n  {b['title'][:140]}")
    return out


def render(u, rows, now):
    addr = f"{u['city']}, {u['street']}, {u['house']}"
    cur, nxt = hoe.status(rows, now)
    if cur:
        head = f"🔴 Світла немає — увімкнуть о {hm(hoe.pdate(cur['end']))}"
    elif nxt:
        head = f"🟢 Світло є. Наступне вимкнення о {hm(nxt)}" + ("" if nxt.date() == now.date() else nxt.strftime(" (%d.%m)"))
    else:
        head = "🟢 Світло є. Відключень не заплановано"
    lines = [head, addr, ""]
    future = [r for r in rows if not hoe.pdate(r["end"]) or hoe.pdate(r["end"]) > now]
    for r in future:
        lines.append(f"• {r['start']} – {r['end'][-5:] if r['end'][:10] == r['start'][:10] else r['end']}")
        extra = [r["type"], ("черга " + r["queue"]) if r["queue"] not in ("", "-") else "",
                 ("ГАВ " + r["gav"]) if r["gav"] not in ("", "-") else "", r["kind"]]
        lines.append("  " + " · ".join(x for x in extra if x))
    qu = u.get("queue")
    if qu:
        ql = queue_lines(qu, SCHEDULE["blocks"])
        lines.append(f"\n📊 Графік для підчерги {qu}:")
        lines += ql or ["  у свіжих оголошеннях вашої підчерги немає"]
    lines.append(f"\nПеревірено о {hm(now)} · hoe.com.ua")
    return "\n".join(lines)


def user(chat):
    cols = ["chat_id", "step", "city_id", "city", "street_id", "street", "house", "active", "queue", "qhash", "queue_at"]
    r = q(f"SELECT {','.join(cols)} FROM users WHERE chat_id=?", (chat,), one=True)
    return dict(zip(cols, r)) if r else None


def refresh_queue(u, force=False):
    """Підчерга адреси; оновлюється раз на 6 годин."""
    if not force and u.get("queue") and time.time() - (u.get("queue_at") or 0) < 6 * 3600:
        return u["queue"]
    try:
        gpv, _ = hoe.queue_of(u["street_id"], u["house"])
    except Exception as e:  # noqa: BLE001
        log.warning("queue %s: %s", u["chat_id"], e)
        return u.get("queue")
    q("UPDATE users SET queue=?, queue_at=? WHERE chat_id=?", (gpv, time.time(), u["chat_id"]))
    u["queue"], u["queue_at"] = gpv, time.time()
    return gpv


def refresh_schedule():
    try:
        SCHEDULE["blocks"] = hoe.schedule()
        SCHEDULE["at"] = time.time()
    except Exception as e:  # noqa: BLE001
        log.warning("schedule: %s", e)


def all_queues_text():
    if not SCHEDULE["blocks"]:
        refresh_schedule()
    if not SCHEDULE["blocks"]:
        return "Не вдалося отримати графік черг з hoe.com.ua."
    out = []
    for b in SCHEDULE["blocks"][:2]:
        out.append(("➕ " if b.get("extra") else "📊 ") + b["title"])
        out += [f"{k} — {v}" for k, v in b["queues"].items()]
        out.append("")
    return "\n".join(out) + "Джерело: " + hoe.SCHEDULE_URL


def ask_city(chat):
    q("INSERT INTO users(chat_id,step) VALUES(?, 'city') ON CONFLICT(chat_id) DO UPDATE SET step='city'", (chat,))
    send(chat, "Напишіть населений пункт (наприклад: Хмельницький).", {"remove_keyboard": True})


def choose_kb(items, prefix):
    return {"inline_keyboard": [[{"text": i["text"][:60], "callback_data": f"{prefix}:{i['id']}"}] for i in items[:8]]}


def show_status(chat):
    u = user(chat)
    if not u or not u["house"]:
        return ask_city(chat)
    try:
        rows = hoe.events(u["street_id"], u["house"])
    except Exception as e:  # noqa: BLE001
        return send(chat, f"Сайт hoe.com.ua не відповідає ({e.__class__.__name__}). Спробуйте пізніше.", MENU)
    refresh_queue(u)
    if not SCHEDULE["blocks"]:
        refresh_schedule()
    send(chat, render(u, rows, datetime.now(TZ).replace(tzinfo=None)), MENU)


def on_text(chat, text):
    text = text.strip()
    u = user(chat)
    if text in ("/start", "/address", "📍 Змінити адресу") or not u:
        if text == "/start":
            send(chat, "Привіт! Я щохвилини перевіряю відключення світла та графік черг на hoe.com.ua для вашої адреси і пишу, коли щось змінюється.")
        return ask_city(chat)
    if text in ("/status", "💡 Стан зараз"):
        return show_status(chat)
    if text in ("/grafik", "📊 Графік черг"):
        return send(chat, all_queues_text(), MENU)
    if text in ("/stop", "🔕 Вимкнути"):
        q("UPDATE users SET active=0 WHERE chat_id=?", (chat,))
        return send(chat, "Сповіщення вимкнено. Щоб увімкнути знову — /start.", {"remove_keyboard": True})
    step = u["step"]
    try:
        if step == "city":
            items = hoe.settlements(text)
            if not items:
                return send(chat, "Не знайшов такий населений пункт. Спробуйте ще раз.")
            exact = [i for i in items if hoe.short_name(i["text"]) == hoe.norm(text)]
            if len(exact) == 1 or len(items) == 1:
                return pick_city(chat, (exact or items)[0])
            return send(chat, "Оберіть населений пункт:", choose_kb(items, "c"))
        if step == "street":
            items = hoe.streets(u["city_id"], text)
            if not items:
                return send(chat, "Не знайшов таку вулицю. Напишіть частину назви, напр. «Паркова».")
            exact = [i for i in items if hoe.short_name(i["text"]) == hoe.norm(text)]
            if len(exact) == 1 or len(items) == 1:
                return pick_street(chat, (exact or items)[0])
            return send(chat, "Оберіть вулицю:", choose_kb(items, "s"))
        if step == "house":
            hs = hoe.houses(u["street_id"])
            match = [h for h in hs if hoe.norm(h) == hoe.norm(text)]
            if not match:
                near = [h for h in hs if hoe.norm(h).startswith(hoe.norm(text)[:1])][:30]
                return send(chat, "Такого будинку немає в базі. Є: " + ", ".join(near or hs[:30]))
            q("UPDATE users SET house=?, step='done', active=1, queue=NULL, qhash=NULL, queue_at=NULL WHERE chat_id=?", (match[0], chat))
            q("DELETE FROM state WHERE chat_id=?", (chat,))
            send(chat, f"Готово! Стежу за адресою: {u['city']}, {u['street']}, {match[0]}.\nПишу, коли змінюється графік, коли вимикають і вмикають світло, та за {WARN_MIN} хв до вимкнення.", MENU)
            return show_status(chat)
    except Exception as e:  # noqa: BLE001
        log.exception("step %s", step)
        return send(chat, f"Сайт hoe.com.ua не відповідає ({e.__class__.__name__}). Спробуйте ще раз за хвилину.")
    send(chat, "Оберіть дію на клавіатурі нижче.", MENU)


def pick_city(chat, item):
    q("UPDATE users SET city_id=?, city=?, step='street' WHERE chat_id=?", (item["id"], item["text"].split(" (")[0], chat))
    send(chat, f"{item['text']}\nТепер напишіть назву вулиці.")


def pick_street(chat, item):
    q("UPDATE users SET street_id=?, street=?, step='house' WHERE chat_id=?", (item["id"], item["text"], chat))
    send(chat, f"{item['text']}\nНапишіть номер будинку (наприклад: 2/2).")


def on_callback(cb):
    chat = cb["message"]["chat"]["id"]
    tg("answerCallbackQuery", callback_query_id=cb["id"])
    kind, _, id_ = cb.get("data", "").partition(":")
    text = next((b[0]["text"] for b in cb["message"].get("reply_markup", {}).get("inline_keyboard", [])
                 if b[0]["callback_data"] == cb["data"]), "")
    if kind == "c":
        pick_city(chat, {"id": int(id_), "text": text})
    elif kind == "s":
        pick_street(chat, {"id": int(id_), "text": text})


def poll_loop():
    offset = 0
    while True:
        j = tg("getUpdates", offset=offset, timeout=50, allowed_updates=["message", "callback_query"])
        for upd in j.get("result", []):
            offset = upd["update_id"] + 1
            try:
                if "message" in upd and "text" in upd["message"]:
                    on_text(upd["message"]["chat"]["id"], upd["message"]["text"])
                elif "callback_query" in upd:
                    on_callback(upd["callback_query"])
            except Exception:  # noqa: BLE001
                log.exception("update failed")
        if not j:
            time.sleep(5)


def check_all():
    now = datetime.now(TZ).replace(tzinfo=None)
    refresh_schedule()
    users = q("SELECT chat_id FROM users WHERE active=1 AND step='done'")
    cache = {}
    for (chat,) in users:
        u = user(chat)
        key = (u["street_id"], u["house"])
        if key not in cache:
            try:
                cache[key] = hoe.events(*key)
            except Exception as e:  # noqa: BLE001
                log.warning("events %s: %s", key, e)
                cache[key] = None
        rows = cache[key]
        if rows is None:
            continue
        h = hashlib.sha1(json.dumps(rows, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
        cur, nxt = hoe.status(rows, now)
        st = q("SELECT hash, off, warned FROM state WHERE chat_id=?", (chat,), one=True)
        msgs = []
        qu = refresh_queue(u)
        if qu and SCHEDULE["blocks"]:
            qh = hashlib.sha1("\n".join(queue_lines(qu, SCHEDULE["blocks"])).encode()).hexdigest()
            if u.get("qhash") and u["qhash"] != qh:
                msgs.append(f"📊 Оновлено графік для підчерги {qu}.")
            if u.get("qhash") != qh:
                q("UPDATE users SET qhash=? WHERE chat_id=?", (qh, chat))
        if st is None:
            pass  # перший запуск: запам'ятати без сповіщення
        else:
            old_hash, old_off, warned = st
            if old_hash != h:
                msgs.append("📅 Графік для вашої адреси змінився.")
            if bool(old_off) != bool(cur):
                msgs.append("🔴 Світло вимкнули." if cur else "🟢 Світло мало з'явитися.")
            if nxt and not cur and nxt - now <= timedelta(minutes=WARN_MIN) and warned != nxt.isoformat():
                msgs.append(f"⏰ Через {max(1, int((nxt - now).total_seconds() // 60))} хв вимкнення світла (о {hm(nxt)}).")
                q("UPDATE state SET warned=? WHERE chat_id=?", (nxt.isoformat(), chat))
        q("INSERT INTO state(chat_id,hash,off,warned) VALUES(?,?,?,NULL) "
          "ON CONFLICT(chat_id) DO UPDATE SET hash=excluded.hash, off=excluded.off", (chat, h, 1 if cur else 0))
        if msgs:
            send(chat, "\n".join(msgs) + "\n\n" + render(u, rows, now), MENU)


def check_loop():
    while True:
        t = time.time()
        try:
            check_all()
        except Exception:  # noqa: BLE001
            log.exception("check failed")
        time.sleep(max(5, INTERVAL - (time.time() - t)))


if __name__ == "__main__":
    if not TOKEN:
        raise SystemExit("Вкажіть токен бота: BOT_TOKEN=... python bot.py")
    tg("setMyCommands", commands=[
        {"command": "status", "description": "Стан світла зараз"},
        {"command": "grafik", "description": "Графік усіх черг"},
        {"command": "address", "description": "Змінити адресу"},
        {"command": "stop", "description": "Вимкнути сповіщення"},
    ])
    threading.Thread(target=check_loop, daemon=True).start()
    log.info("Бот запущено, перевірка кожні %s с", INTERVAL)
    poll_loop()
