#!/usr/bin/env python3
"""Notiert abgeschlossene Auktionen, solange die Hauptinstanz nicht erreichbar ist.

Läuft als GitHub Action alle 10 Minuten. Ist die Hauptinstanz erreichbar (PRIMARY_HEALTH),
endet der Lauf nach wenigen Sekunden. Sonst hört er LISTEN_SECONDS lang den öffentlichen
Auktions-Stream mit und schreibt jeden Verkauf als Zeile nach data/JJJJ-MM.ndjson:

  {"u": uid, "t": ms, "e": "i"|"s", "p": preis, "item": {material, amount, displayName, lore, enchantments}}

e = "i" Sofortkauf (auction.instant_bought), "s" Ablauf mit Gebot (auction.sold).
"""
import datetime
import json
import os
import pathlib
import socket
import sys
import time
import urllib.request

STREAM = "https://api.opsucht.net/auctions/stream"
PRIMARY = os.environ.get("PRIMARY_HEALTH", "").strip()
LISTEN = int(os.environ.get("LISTEN_SECONDS", "540"))
DATA = pathlib.Path(os.environ.get("DATA_DIR", "data"))
UA = "daily-ledger"


def log(msg):
    print(msg, flush=True)


def primary_up():
    if not PRIMARY:
        return False
    for attempt in range(3):
        try:
            req = urllib.request.Request(PRIMARY, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=10) as r:
                if r.status == 200:
                    return True
        except Exception as e:  # noqa: BLE001 - jede Störung zählt als "nicht erreichbar"
            log(f"Hauptinstanz Versuch {attempt + 1}: {e}")
        time.sleep(5)
    return False


def heartbeat():
    """Ein Commit pro Tag, damit GitHub den Zeitplan nicht wegen Inaktivität abschaltet."""
    DATA.mkdir(exist_ok=True)
    f = DATA / "heartbeat.txt"
    today = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")
    if not f.exists() or f.read_text().strip() != today:
        f.write_text(today + "\n")


def to_row(event, a):
    item = a.get("item")
    if not isinstance(item, dict) or not item.get("material"):
        return None
    price = float(a.get("currentBid") or 0)
    if event == "auction.instant_bought":
        if price <= 0:
            price = float(a.get("instantBuyPrice") or 0)
        kind = "i"
    else:
        if not a.get("highestBidder"):
            return None
        kind = "s"
    if price <= 0:
        return None
    return {
        "u": a["uid"],
        "t": int(time.time() * 1000),
        "e": kind,
        "p": price,
        "item": {k: item.get(k) for k in ("material", "amount", "displayName", "lore", "enchantments")},
    }


def listen(seconds):
    """Liest den SSE-Stream bis zur Frist; bei Abbruch wird neu verbunden."""
    deadline = time.time() + seconds
    rows = []
    while time.time() < deadline:
        try:
            req = urllib.request.Request(STREAM, headers={"User-Agent": UA, "Accept": "text/event-stream"})
            with urllib.request.urlopen(req, timeout=60) as r:
                event = None
                data = []
                while time.time() < deadline:
                    raw = r.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    if line == "":
                        if event in ("auction.sold", "auction.instant_bought") and data:
                            try:
                                row = to_row(event, json.loads("\n".join(data)))
                                if row:
                                    rows.append(row)
                            except (ValueError, KeyError) as e:
                                log(f"Ereignis nicht lesbar: {e}")
                        event, data = None, []
                    elif line.startswith("event:"):
                        event = line[6:].strip()
                    elif line.startswith("data:"):
                        data.append(line[5:].lstrip())
        except (OSError, socket.timeout) as e:
            log(f"Stream unterbrochen: {e}")
            time.sleep(5)
    return rows


def store(rows):
    DATA.mkdir(exist_ok=True)
    by_file = {}
    for row in rows:
        month = datetime.datetime.fromtimestamp(row["t"] / 1000, datetime.timezone.utc).strftime("%Y-%m")
        by_file.setdefault(DATA / f"{month}.ndjson", []).append(row)
    added = 0
    for f, new in by_file.items():
        seen = set()
        if f.exists():
            for line in f.read_text(encoding="utf-8").splitlines():
                try:
                    seen.add(json.loads(line)["u"])
                except (ValueError, KeyError):
                    pass
        with f.open("a", encoding="utf-8") as out:
            for row in new:
                if row["u"] not in seen:
                    out.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
                    seen.add(row["u"])
                    added += 1
    return added


def main():
    heartbeat()
    if primary_up():
        log("Hauptinstanz erreichbar, nichts zu tun.")
        return 0
    log(f"Hauptinstanz nicht erreichbar, höre {LISTEN} s mit …")
    rows = listen(LISTEN)
    log(f"{len(rows)} Verkäufe gesehen, {store(rows)} neu gespeichert.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
