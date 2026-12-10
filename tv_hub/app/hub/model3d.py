"""3D-modell: en fristående webbsida (en HTML-fil) som laddas upp i webbadminen och visas på boxarna och i webbappen.

Filen sparas bara i tilläggets datamapp (/data/model3d), aldrig i koden. Förra versionen sparas så att den går att
återställa. Rutans namn väljs i webbadminen. Sidan hämtas alltid med enhetens nyckel.
"""
import base64
import json
import os
import secrets
import threading
import time

from .config import CFG

MAX_SIZE = 5 * 1024 * 1024
DEFAULT_TITLE = "3D-modell"
_lock = threading.Lock()


class ModelError(Exception):
    pass


def _dir():
    return os.path.join(CFG["data_dir"], "model3d")


def _path(name):
    return os.path.join(_dir(), name)


def _read_meta():
    try:
        with open(_path("meta.json"), encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def _write_meta(meta):
    os.makedirs(_dir(), exist_ok=True)
    tmp = _path("meta.json.tmp")
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False)
    os.replace(tmp, _path("meta.json"))


def _check(body):
    if not body:
        raise ModelError("Filen är tom.")
    if len(body) > MAX_SIZE:
        raise ModelError(f"Filen är för stor (högst {MAX_SIZE // (1024 * 1024)} MB).")
    head = body[:64].lstrip(b"\xef\xbb\xbf \t\r\n").lower()
    if not head.startswith(b"<!doctype html"):
        raise ModelError("Filen måste vara en HTML-sida som börjar med <!DOCTYPE html>.")
    try:
        body.decode("utf-8")
    except UnicodeDecodeError:
        raise ModelError("Filen måste vara sparad som UTF-8.")


def _file_info(meta, key):
    f = meta.get(key)
    if not f or not os.path.isfile(_path(key + ".html")):
        return None
    return {"filename": f.get("filename") or "", "size": f.get("size") or 0, "uploaded": f.get("uploaded") or 0}


def title():
    return (_read_meta().get("title") or DEFAULT_TITLE).strip() or DEFAULT_TITLE


def status():
    """För webbadminen."""
    meta = _read_meta()
    cur = _file_info(meta, "current")
    return {"title": title(), "current": cur, "previous": _file_info(meta, "previous"),
            "version": str(meta["current"].get("version")) if cur else "", "max_mb": MAX_SIZE // (1024 * 1024)}


def public_info():
    """För appen och webbappen: om rutan ska visas, vad den heter och vilken version som gäller."""
    meta = _read_meta()
    cur = _file_info(meta, "current")
    if not cur:
        return {"available": False}
    return {"available": True, "title": title(), "version": str(meta["current"].get("version") or ""), "size": cur["size"]}


def save(data_b64, filename):
    try:
        body = base64.b64decode(data_b64 or "", validate=False)
    except (ValueError, TypeError):
        raise ModelError("Filen kunde inte läsas.")
    _check(body)
    name = os.path.basename(str(filename or "modell.html"))[:120] or "modell.html"
    with _lock:
        os.makedirs(_dir(), exist_ok=True)
        meta = _read_meta()
        tmp = _path("upload.tmp")
        with open(tmp, "wb") as fh:
            fh.write(body)
        if os.path.isfile(_path("current.html")):
            os.replace(_path("current.html"), _path("previous.html"))
            meta["previous"] = meta.get("current")
        now = int(time.time())
        os.replace(tmp, _path("current.html"))
        meta["current"] = {"filename": name, "size": len(body), "uploaded": now, "version": f"{now}{len(body) % 1000:03d}"}
        _write_meta(meta)
    return status()


def restore_previous():
    with _lock:
        meta = _read_meta()
        if not _file_info(meta, "previous"):
            raise ModelError("Det finns ingen tidigare version.")
        cur_exists = os.path.isfile(_path("current.html"))
        tmp = _path("swap.tmp")
        os.replace(_path("previous.html"), tmp)
        if cur_exists:
            os.replace(_path("current.html"), _path("previous.html"))
        os.replace(tmp, _path("current.html"))
        meta["current"], meta["previous"] = meta.get("previous"), (meta.get("current") if cur_exists else None)
        # Ny version så att boxarna inte visar något gammalt.
        meta["current"]["version"] = f"{int(time.time())}{meta['current'].get('size', 0) % 1000:03d}"
        _write_meta(meta)
    return status()


def remove():
    """Tar bort den aktuella versionen. Rutan döljs. Förra versionen finns kvar och kan återställas."""
    with _lock:
        meta = _read_meta()
        if os.path.isfile(_path("current.html")):
            if os.path.isfile(_path("previous.html")):
                os.remove(_path("previous.html"))
            os.replace(_path("current.html"), _path("previous.html"))
            meta["previous"] = meta.get("current")
        meta["current"] = None
        _write_meta(meta)
    return status()


def set_title(value):
    value = " ".join(str(value or "").split())[:30]
    with _lock:
        meta = _read_meta()
        meta["title"] = value or DEFAULT_TITLE
        _write_meta(meta)
    return status()


def html():
    """Sidans innehåll, eller None om ingen modell är uppladdad."""
    meta = _read_meta()
    if not _file_info(meta, "current"):
        return None
    with open(_path("current.html"), "rb") as fh:
        return fh.read()


# ----- Webbappen: en kortlivad länk, så att sidan kan visas i en ram utan att få webbappens nyckel -----
TICKET_SECONDS = 15 * 60
_tickets = {}


def new_ticket():
    now = time.time()
    with _lock:
        for k in [k for k, exp in _tickets.items() if exp < now]:
            _tickets.pop(k, None)
        t = secrets.token_hex(16)
        _tickets[t] = now + TICKET_SECONDS
    return t


def ticket_ok(t):
    exp = _tickets.get(t)
    return bool(exp and exp >= time.time())
