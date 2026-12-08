"""Клієнт сайту hoe.com.ua (АТ «Хмельницькобленерго»): пошук адреси та відключень."""
import html
import re
from datetime import datetime

import requests

BASE = "https://hoe.com.ua"
_AJAX = {
    "X-Requested-With": "XMLHttpRequest",
    "User-Agent": "Mozilla/5.0 (svitlo-bot)",
    "Referer": BASE + "/shutdown/new",
}
_s = requests.Session()
_s.headers.update(_AJAX)


def _q(term):
    return {"term": term, "_type": "query", "q": term}


def settlements(term):
    """[{id, text}] населених пунктів."""
    r = _s.get(f"{BASE}/settlements/", params=_q(term), timeout=20)
    r.raise_for_status()
    return r.json()


def streets(city_id, term):
    r = _s.get(f"{BASE}/streets/{city_id}", params=_q(term), timeout=20)
    r.raise_for_status()
    return r.json()


def houses(street_id):
    r = _s.get(f"{BASE}/houses/{street_id}", timeout=20)
    r.raise_for_status()
    return r.json()


def events_html(street_id, house):
    r = _s.post(f"{BASE}/shutdown-events", data={"streetId": street_id, "house": house}, timeout=20)
    r.raise_for_status()
    return r.text


def _clean(s):
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", s))).strip()


KEYS = ["kind", "type", "queue", "gav", "start", "end"]


def parse_events(page):
    """Повертає список подій: dict з kind, type, queue, gav, start, end."""
    body = re.search(r"<tbody[^>]*>(.*?)</tbody>", page, re.S | re.I)
    if not body:
        return []
    rows = []
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", body.group(1), re.S | re.I):
        cells = [_clean(c) for c in re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)]
        if not cells:
            continue
        cells += [""] * (len(KEYS) - len(cells))
        rows.append(dict(zip(KEYS, cells)))
    return rows


def events(street_id, house):
    return parse_events(events_html(street_id, house))


def pdate(s):
    m = re.search(r"(\d\d)\.(\d\d)\.(\d{4})\s+(\d\d):(\d\d)", s or "")
    if not m:
        return None
    d, mo, y, h, mi = map(int, m.groups())
    return datetime(y, mo, d, h, mi)


def status(rows, now):
    """(current_row або None, наступний старт або None)."""
    cur = None
    nxt = None
    for r in rows:
        a, b = pdate(r["start"]), pdate(r["end"])
        if a and b and a <= now < b:
            cur = r
        if a and a > now and (nxt is None or a < nxt):
            nxt = a
    return cur, nxt


def short_name(text):
    """'м. Хмельницький (Хмельницька громада)' -> 'хмельницький'."""
    t = text.split(" (")[0]
    t = re.sub(r"^(м\.|с\.|смт\.?|сщ\.|вул\.|пров\.|просп\.|бул\.|пл\.|туп\.|проїзд)\s*", "", t)
    return norm(t)


def norm(s):
    return re.sub(r"[’'ʼ`]", "", (s or "").lower()).strip()


# ---------- Черга адреси та графік черг (ГПВ) ----------

def queue_of(street_id, house):
    """Підчерга ГПВ і черга ГАВ для адреси, напр. ('2.2', '')."""
    r = _s.post(f"{BASE}/shutdown-queues", data={"streetId": street_id, "house": house}, timeout=20)
    r.raise_for_status()
    found = re.findall(r"<strong>(.*?)</strong>", r.text, re.S)
    gpv = _clean(found[0]) if found else ""
    gav = _clean(found[1]) if len(found) > 1 else ""
    return gpv, gav


SCHEDULE_URL = BASE + "/page/pogodinni-vidkljuchennja"


def schedule_html():
    r = _s.get(SCHEDULE_URL, timeout=20)
    r.raise_for_status()
    return r.text


def _lines(chunk):
    t = re.sub(r"<br\s*/?>|</p>|</li>|</h\d>", "\n", chunk, flags=re.I)
    return [x for x in (_clean(l) for l in t.split("\n")) if x]


def parse_schedule(page, limit=4):
    """Оголошення з графіками черг, найновіші першими:
    [{"title": str, "queues": {"2.2": "01:00-03:00; 08:00-11:00", ...}}]"""
    m = re.search(r'<div class="post">(.*?)</div>', page, re.S | re.I)
    if not m:
        return []
    blocks = []
    for chunk in re.split(r"<hr\s*/?>", m.group(1), flags=re.I):
        lines = _lines(chunk)
        queues = {}
        for l in lines:
            q = re.match(r"(?:Під)?черга\s*(\d+(?:\.\d+)?)\s*[–—-]\s*(.+?)\.?\s*$", l, re.I)
            if q:
                queues[q.group(1)] = q.group(2).strip()
        if queues:
            title = next((l for l in lines if not re.match(r"(?:Під)?черга", l, re.I)), "")
            extra = any("додатков" in l.lower() for l in lines)
            blocks.append({"title": title, "extra": extra, "queues": queues})
        if len(blocks) >= limit:
            break
    return blocks


def schedule():
    return parse_schedule(schedule_html())
