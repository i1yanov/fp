#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Диафильмы — домашний помощник: улучшает кадры выбранного диафильма по просьбе телевизора.

Телевизор присылает кадры, помощник обрабатывает фильмы по одному отдельным процессом worker.py
с низким приоритетом. На сайт диафильмов помощник не ходит: исходящих запросов в коде нет.
Состояние целиком лежит на диске (data/<id>/meta.json, src/, out/), поэтому после
перезапуска работа продолжается с первого неготового кадра. Описание запросов — API.md.
"""
import argparse
import ipaddress
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "1.0"
HERE = os.path.dirname(os.path.abspath(__file__))
MAX_FRAME = 20 * 1024 * 1024
MAX_FRAMES = 500
MIN_FREE = 1024 ** 3
CRASH_LIMIT = 3               # столько сбоев подряд на одном кадре — и фильм помечается ошибкой
CRASH_PAUSE = 60
DEFAULT_SEC = 18.0            # секунд на кадр, пока нет своего замера

DATA = ""
LOCK = threading.RLock()
WAKE = threading.Condition(LOCK)
CURRENT = {"id": None, "proc": None}
SPEED = [DEFAULT_SEC]


def log(*a):
    print(*a, flush=True)


class ApiError(Exception):
    def __init__(self, code, message):
        Exception.__init__(self, message)
        self.code = code


def write_file(path, data):
    tmp = "%s.%d.tmp" % (path, threading.get_ident())
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


# ---------------------------------------------------------------- фильмы на диске

def film_dir(fid):
    return os.path.join(DATA, fid)


def read_meta(fid):
    try:
        with open(os.path.join(film_dir(fid), "meta.json"), encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def write_meta(fid, meta):
    write_file(os.path.join(film_dir(fid), "meta.json"), json.dumps(meta, ensure_ascii=False, indent=1).encode("utf-8"))


def numbers(fid, sub, ext):
    try:
        return {int(f[:-len(ext)]) for f in os.listdir(os.path.join(film_dir(fid), sub)) if re.match(r"\d+\%s$" % ext, f)}
    except OSError:
        return set()


def state_of(fid, meta):
    """(состояние, принятые кадры, готовые кадры)"""
    done = numbers(fid, "out", ".jpg")
    got = numbers(fid, "src", ".img") | done
    if meta.get("error"):
        st = "error"
    elif meta.get("finishedAt"):
        st = "done"
    elif len(got) < meta["total"]:
        st = "uploading"
    else:
        st = "processing" if CURRENT["id"] == fid else "queued"
    return st, got, done


def all_films():
    out = []
    for fid in os.listdir(DATA):
        meta = read_meta(fid) if fid.isdigit() else None
        if meta:
            out.append((fid, meta) + state_of(fid, meta))
    return out


def queue(films):
    q = [f for f in films if f[2] in ("queued", "processing")]
    q.sort(key=lambda f: (f[2] != "processing", f[1].get("queuedAt") or f[1]["createdAt"], int(f[0])))
    return q


def describe(film, q):
    fid, meta, st, got, done = film
    r = {"id": fid, "title": meta.get("title", ""), "state": st, "total": meta["total"],
         "received": len(got), "done": len(done), "createdAt": meta["createdAt"], "finishedAt": meta.get("finishedAt"),
         "info": meta.get("info"), "error": meta.get("error"), "position": None, "etaSec": None}
    left = 0
    for i, f in enumerate(q):
        left += f[1]["total"] - len(f[4])
        if f[0] == fid:
            r["position"] = i          # 0 — обрабатывается сейчас или следующий
            r["etaSec"] = int(left * SPEED[0])
    return r


def one_film(fid):
    films = all_films()
    for f in films:
        if f[0] == fid:
            r = describe(f, queue(films))
            r["missing"] = sorted(set(range(1, f[1]["total"] + 1)) - f[3])
            r["ready"] = sorted(f[4])
            return r
    raise ApiError(404, "Такого фильма на сервере нет")


def create_film(fid, body):
    total = body.get("total")
    if type(total) is not int or not 1 <= total <= MAX_FRAMES:
        raise ApiError(400, "total — число кадров от 1 до %d" % MAX_FRAMES)
    title = body.get("title") or ""
    info = body.get("info")
    if not isinstance(title, str) or len(json.dumps(info)) > 65536:
        raise ApiError(400, "Неверные title или info")
    with LOCK:
        meta = read_meta(fid)
        if meta and meta["total"] != total:
            raise ApiError(409, "Этот фильм уже есть с другим числом кадров (%d). Сначала удалите его" % meta["total"])
        if meta:
            if meta.pop("error", None):        # повтор после ошибки: готовые кадры остаются
                bad = meta.pop("badFrame", None)
                if bad:
                    try:
                        os.unlink(os.path.join(film_dir(fid), "src", "%03d.img" % bad))
                    except OSError:
                        pass
                write_meta(fid, meta)
                WAKE.notify_all()
            return one_film(fid)
        if shutil.disk_usage(DATA).free < MIN_FREE:
            raise ApiError(507, "На сервере мало места на диске")
        os.makedirs(os.path.join(film_dir(fid), "src"), exist_ok=True)
        os.makedirs(os.path.join(film_dir(fid), "out"), exist_ok=True)
        write_meta(fid, {"title": title[:300], "total": total, "info": info, "createdAt": int(time.time() * 1000)})
        log("фильм %s «%s»: ожидаю %d кадров" % (fid, title[:300], total))
        return one_film(fid)


def is_image(b):
    return b[:3] == b"\xff\xd8\xff" or b[:8] == b"\x89PNG\r\n\x1a\n" or b[:4] == b"GIF8" or (b[:4] == b"RIFF" and b[8:12] == b"WEBP")


def put_frame(fid, n, data):
    if not is_image(data):
        raise ApiError(415, "Это не картинка JPEG, PNG, GIF или WebP")
    with LOCK:
        meta = read_meta(fid)
        if not meta:
            raise ApiError(404, "Такого фильма на сервере нет")
        if not 1 <= n <= meta["total"]:
            raise ApiError(400, "Номер кадра — от 1 до %d" % meta["total"])
        if shutil.disk_usage(DATA).free < MIN_FREE:
            raise ApiError(507, "На сервере мало места на диске")
        st, got, done = state_of(fid, meta)
        if n not in got:                       # повторная отправка принятого кадра ничего не меняет
            write_file(os.path.join(film_dir(fid), "src", "%03d.img" % n), data)
            got.add(n)
            if len(got) == meta["total"]:
                meta["queuedAt"] = int(time.time() * 1000)
                write_meta(fid, meta)
                log("фильм %s: все кадры приняты, в очереди" % fid)
                WAKE.notify_all()
        return {"ok": True, "received": len(got), "total": meta["total"]}


def delete_film(fid):
    with LOCK:
        if not read_meta(fid):
            return False
        # сначала переименовать: фильм исчезает сразу, даже если удаление файлов прервётся
        trash = os.path.join(DATA, ".trash-%s-%d" % (fid, time.time_ns()))
        os.rename(film_dir(fid), trash)
        if CURRENT["id"] == fid and CURRENT["proc"]:
            CURRENT["proc"].kill()
        WAKE.notify_all()
    shutil.rmtree(trash, ignore_errors=True)
    log("фильм %s удалён" % fid)
    return True


# ---------------------------------------------------------------- обработка

def run_worker(fid):
    """Возвращает (код, последняя строка вывода)."""
    cmd = ["nice", "-n", "15", "ionice", "-c3", sys.executable, os.path.join(HERE, "worker.py"), film_dir(fid)]
    with LOCK:
        if not read_meta(fid):
            return 0, ""
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                             env=dict(os.environ, PYTHONUNBUFFERED="1", PYTHONIOENCODING="utf-8"))
        CURRENT["proc"] = p
    last = ""
    for line in p.stdout:
        last = line.decode("utf-8", "replace").strip() or last
        m = re.match(r"кадр .* ([\d.]+) с$", last)
        if m:
            SPEED[0] = SPEED[0] * .8 + float(m.group(1)) * .2
        log("  %s: %s" % (fid, last))
    return p.wait(), last


def processor():
    crashes, crash_key = 0, None
    while True:
        with LOCK:
            q = queue(all_films())
            if not q:
                WAKE.wait()
                continue
            fid, meta, _, _, before = q[0]
            CURRENT["id"] = fid
        log("фильм %s: обработка, готово %d из %d" % (fid, len(before), meta["total"]))
        try:
            code, last = run_worker(fid)
        except OSError as e:
            code, last = -1, str(e)
        with LOCK:
            CURRENT["id"] = CURRENT["proc"] = None
            now = read_meta(fid)
            if not now or now["createdAt"] != meta["createdAt"]:   # удалён (или прислан заново) во время работы
                continue
            meta = now
            done = numbers(fid, "out", ".jpg")
            if len(done) >= meta["total"]:
                meta["finishedAt"] = int(time.time() * 1000)
                write_meta(fid, meta)
                shutil.rmtree(os.path.join(film_dir(fid), "src"), ignore_errors=True)
                log("фильм %s готов" % fid)
                continue
            if code == 2:
                m = re.search(r"Кадр (\d+)", last)
                meta["error"] = last
                meta["badFrame"] = int(m.group(1)) if m else None
                write_meta(fid, meta)
                log("фильм %s: %s" % (fid, last))
                continue
            key = (fid, len(done))
            crashes = crashes + 1 if key == crash_key else 1
            crash_key = key
            log("фильм %s: обработка прервалась (код %s), попытка %d из %d" % (fid, code, crashes, CRASH_LIMIT))
            if crashes >= CRASH_LIMIT:
                crashes, crash_key = 0, None
                meta["error"] = ("Серверу не хватает памяти для обработки" if code in (-9, 137) else "Сбой обработки: %s" % last[:200])
                write_meta(fid, meta)
                continue
        time.sleep(CRASH_PAUSE)


# ---------------------------------------------------------------- HTTP

def local_address(host):
    try:
        ip = ipaddress.ip_address(host)
        return ip.is_private or ip.is_loopback
    except ValueError:
        return host == "localhost"


def origin_allowed(origin):
    """Приложение на телевизоре открыто из файлов (null или file://). Сайты из интернета в браузере дома — не пускаем."""
    if not origin or origin == "null" or origin.startswith("file:"):
        return True
    return local_address(urllib.parse.urlsplit(origin).hostname or "")


class Handler(BaseHTTPRequestHandler):
    server_version = "Diafilmy/" + VERSION
    protocol_version = "HTTP/1.1"
    timeout = 60

    def log_message(self, fmt, *args):
        pass

    def _head(self, code, ctype, size):
        self.send_response(code)
        origin = self.headers.get("Origin")
        if origin and origin_allowed(origin):
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "no-store")
        if self.close_connection:
            self.send_header("Connection", "close")
        self.end_headers()

    def _json(self, obj, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self._head(code, "application/json; charset=utf-8", len(data))
        if self.command != "HEAD":
            self.wfile.write(data)

    def _body(self, limit):
        try:
            n = int(self.headers.get("Content-Length") or "")
        except ValueError:
            raise ApiError(411, "Нужен заголовок Content-Length")
        if not 0 <= n <= limit:
            raise ApiError(413, "Слишком большой запрос (предел %d МБ)" % (limit // 1048576))
        data = self.rfile.read(n)
        if len(data) != n:
            raise ApiError(400, "Данные пришли не полностью")
        self.unread = False
        return data

    def _handle(self):
        self.unread = self.command in ("POST", "PUT") or bool(self.headers.get("Content-Length") or self.headers.get("Transfer-Encoding"))
        try:
            if not local_address(self.client_address[0]) or not origin_allowed(self.headers.get("Origin")):
                raise ApiError(403, "Помощник отвечает только домашней сети")
            self._route()
        except ApiError as e:
            if self.unread:                    # непрочитанное тело испортило бы следующий запрос в этом соединении
                self.close_connection = True
            self._json({"ok": False, "error": str(e)}, e.code)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except Exception as e:
            log("ошибка %s %s: %r" % (self.command, self.path, e))
            self.close_connection = True
            self._json({"ok": False, "error": "Внутренняя ошибка помощника"}, 500)

    do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = do_OPTIONS = _handle

    def _route(self):
        method = "GET" if self.command == "HEAD" else self.command
        path = urllib.parse.urlsplit(self.path).path.rstrip("/")
        if method == "OPTIONS":
            return self._json({"ok": True})
        if method == "GET" and path in ("", "/api/status"):
            with LOCK:
                q = queue(all_films())
                cur = describe(q[0], q) if q and q[0][2] == "processing" else None
            return self._json({"ok": True, "app": "Диафильмы", "version": VERSION, "queue": len(q), "current": cur,
                               "freeMb": shutil.disk_usage(DATA).free // 1048576})
        if method == "GET" and path == "/api/films":
            with LOCK:
                films = all_films()
                q = queue(films)
                items = [describe(f, q) for f in sorted(films, key=lambda f: -f[1]["createdAt"])]
            return self._json({"ok": True, "films": items})
        m = re.match(r"/api/films/([1-9]\d{0,11})(?:/frames/(\d{1,3}))?$", path)
        if not m:
            raise ApiError(404, "Нет такого адреса")
        fid, n = m.group(1), m.group(2)
        if n is None:
            if method == "GET":
                with LOCK:
                    film = one_film(fid)
                return self._json(dict(film, ok=True))
            if method == "POST":
                try:
                    body = json.loads(self._body(1048576).decode("utf-8"))
                except ValueError:
                    raise ApiError(400, "Тело запроса — не JSON")
                if not isinstance(body, dict):
                    raise ApiError(400, "Тело запроса — не объект JSON")
                return self._json(dict(create_film(fid, body), ok=True))
            if method == "DELETE":
                return self._json({"ok": True, "deleted": delete_film(fid)})
        else:
            if method == "PUT":
                return self._json(put_frame(fid, int(n), self._body(MAX_FRAME)))
            if method == "GET":
                try:
                    with open(os.path.join(film_dir(fid), "out", "%03d.jpg" % int(n)), "rb") as f:
                        data = f.read()
                except OSError:
                    raise ApiError(404, "Кадр ещё не готов")
                self._head(200, "image/jpeg", len(data))
                if self.command != "HEAD":
                    self.wfile.write(data)
                return
        raise ApiError(405, "Такой запрос здесь не поддерживается")


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 32


def main():
    global DATA
    ap = argparse.ArgumentParser(description="Диафильмы — домашний помощник")
    ap.add_argument("--data", default=os.path.join(HERE, "data"))
    ap.add_argument("--port", type=int, default=8766)
    a = ap.parse_args()
    DATA = os.path.abspath(a.data)
    os.makedirs(DATA, exist_ok=True)
    srv = Server(("0.0.0.0", a.port), Handler)
    for d in os.listdir(DATA):
        if d.startswith(".trash-"):
            shutil.rmtree(os.path.join(DATA, d), ignore_errors=True)
    signal.signal(signal.SIGTERM, lambda *_: os._exit(0))
    threading.Thread(target=processor, daemon=True).start()
    log("Диафильмы — помощник %s. Порт %d, папка %s" % (VERSION, a.port, DATA))
    srv.serve_forever()


if __name__ == "__main__":
    main()
