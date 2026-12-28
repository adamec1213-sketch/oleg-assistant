#!/usr/bin/env python3
"""MVP backend «Олег»: чат с Gemini, инструменты (списки/задачи/заметки/напоминания),
история в SQLite и простая веб-страница.

Запуск:
    python app.py
    http://127.0.0.1:8000
"""
from __future__ import annotations

import datetime as dt
import json
import os
import sqlite3
import sys
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

BASE = Path(__file__).resolve().parent
DB = BASE / "oleg.db"
STATIC = BASE / "static"
HOST = os.environ.get("HOST", "0.0.0.0")
PORT = int(os.environ.get("PORT", "8000"))

SYSTEM_PROMPT = (
    "Ты — Олег, персональный ИИ-ассистент. Отвечай по-русски, кратко и по делу. "
    "Помогай с работой, стройкой, бытовыми вопросами, заметками и документами. "
    "Если данных не хватает — задай уточняющий вопрос. Не выдумывай факты.\n"
    "Если к сообщению приложено фото с камеры очков — внимательно рассмотри его и ответь по существу: "
    "что видно на фото, что это за объект, материал или инструмент, что проверить и как сделать правильно. "
    "Если на фото что-то неразборчиво — честно скажи об этом.\n"
    "Для списков покупок, заметок, задач и напоминаний обязательно используй инструменты. "
    "Даты и время напоминаний приводи к ISO 8601 с часовым поясом, если он известен."
)

TOOLS = [
    {
        "name": "add_shopping_item",
        "description": "Добавить товар в список покупок.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "item": {"type": "STRING", "description": "Название товара"},
                "quantity": {"type": "STRING", "description": "Количество, если указано"},
            },
            "required": ["item"],
        },
    },
    {
        "name": "get_shopping_list",
        "description": "Показать текущий список покупок.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "add_note",
        "description": "Создать заметку.",
        "parameters": {
            "type": "OBJECT",
            "properties": {"text": {"type": "STRING"}},
            "required": ["text"],
        },
    },
    {
        "name": "add_task",
        "description": "Создать задачу.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "title": {"type": "STRING"},
                "due_at": {"type": "STRING", "description": "Срок в ISO 8601, если указан"},
            },
            "required": ["title"],
        },
    },
    {
        "name": "get_tasks",
        "description": "Показать активные задачи.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
    {
        "name": "add_reminder",
        "description": "Создать напоминание.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "text": {"type": "STRING"},
                "remind_at": {"type": "STRING", "description": "Когда напомнить, ISO 8601"},
            },
            "required": ["text", "remind_at"],
        },
    },
    {
        "name": "get_reminders",
        "description": "Показать активные напоминания.",
        "parameters": {"type": "OBJECT", "properties": {}},
    },
]


def load_env() -> None:
    env_file = BASE / ".env"
    if not env_file.exists():
        return
    for line in env_file.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        os.environ.setdefault(key.strip(), value.strip())


load_env()
API_KEY = os.environ.get("GEMINI_API_KEY", "")
MODEL = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash-lite")


def now_ms() -> int:
    return int(time.time() * 1000)


def db_connect() -> sqlite3.Connection:
    conn = sqlite3.connect(DB)
    conn.row_factory = sqlite3.Row
    conn.executescript(
        """
        CREATE TABLE IF NOT EXISTS messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id TEXT NOT NULL,
            role TEXT NOT NULL,
            text TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id);

        CREATE TABLE IF NOT EXISTS list_items (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            list_name TEXT NOT NULL DEFAULT 'shopping',
            text TEXT NOT NULL,
            quantity TEXT,
            done INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS notes (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            text TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS tasks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            due_at TEXT,
            done INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS reminders (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            text TEXT NOT NULL,
            remind_at TEXT NOT NULL,
            done INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL
        );
        """
    )
    conn.commit()
    return conn


def add_message(conn: sqlite3.Connection, session_id: str, role: str, text: str) -> None:
    conn.execute(
        "INSERT INTO messages(session_id, role, text, created_at) VALUES (?, ?, ?, ?)",
        (session_id, role, text, now_ms()),
    )
    conn.commit()


def history(conn: sqlite3.Connection, session_id: str, limit: int = 20) -> list[dict]:
    rows = conn.execute(
        "SELECT role, text FROM messages WHERE session_id = ? ORDER BY id DESC LIMIT ?",
        (session_id, limit),
    ).fetchall()
    return [{"role": r["role"], "text": r["text"]} for r in reversed(rows)]


def shopping_list(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT id, text, quantity, done FROM list_items WHERE list_name='shopping' ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]


def active_tasks(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT id, title, due_at, done FROM tasks WHERE done=0 ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]


def all_notes(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute("SELECT id, text, created_at FROM notes ORDER BY id DESC LIMIT 100").fetchall()
    return [dict(r) for r in rows]


def all_tasks(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT id, title, due_at, done FROM tasks ORDER BY (due_at IS NULL), due_at, id"
    ).fetchall()
    return [dict(r) for r in rows]


def all_reminders(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT id, text, remind_at, done FROM reminders ORDER BY (remind_at IS NULL), remind_at, id"
    ).fetchall()
    return [dict(r) for r in rows]


def active_reminders(conn: sqlite3.Connection) -> list[dict]:
    rows = conn.execute(
        "SELECT id, text, remind_at, done FROM reminders WHERE done=0 ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]


def execute_tool(conn: sqlite3.Connection, name: str, args: dict) -> dict:
    args = args or {}
    if name == "add_shopping_item":
        item = str(args.get("item", "")).strip()
        if not item:
            return {"ok": False, "error": "empty item"}
        qty = args.get("quantity")
        qty = str(qty).strip() if qty else None
        cur = conn.execute(
            "INSERT INTO list_items(list_name, text, quantity, created_at) VALUES ('shopping', ?, ?, ?)",
            (item, qty, now_ms()),
        )
        conn.commit()
        return {"ok": True, "added": item, "quantity": qty, "id": cur.lastrowid}
    if name == "get_shopping_list":
        items = shopping_list(conn)
        return {"ok": True, "items": [f"{i['text']}" + (f" — {i['quantity']}" if i["quantity"] else "") for i in items]}
    if name == "add_note":
        text = str(args.get("text", "")).strip()
        if not text:
            return {"ok": False, "error": "empty note"}
        cur = conn.execute("INSERT INTO notes(text, created_at) VALUES (?, ?)", (text, now_ms()))
        conn.commit()
        return {"ok": True, "note": text, "id": cur.lastrowid}
    if name == "add_task":
        title = str(args.get("title", "")).strip()
        if not title:
            return {"ok": False, "error": "empty title"}
        due = args.get("due_at")
        due = str(due).strip() if due else None
        cur = conn.execute(
            "INSERT INTO tasks(title, due_at, created_at) VALUES (?, ?, ?)",
            (title, due, now_ms()),
        )
        conn.commit()
        return {"ok": True, "task": title, "due_at": due, "id": cur.lastrowid}
    if name == "get_tasks":
        return {"ok": True, "tasks": active_tasks(conn)}
    if name == "add_reminder":
        text = str(args.get("text", "")).strip()
        when = str(args.get("remind_at", "")).strip()
        if not text or not when:
            return {"ok": False, "error": "need text and remind_at"}
        cur = conn.execute(
            "INSERT INTO reminders(text, remind_at, created_at) VALUES (?, ?, ?)",
            (text, when, now_ms()),
        )
        conn.commit()
        return {"ok": True, "reminder": text, "remind_at": when, "id": cur.lastrowid}
    if name == "get_reminders":
        return {"ok": True, "reminders": active_reminders(conn)}
    return {"ok": False, "error": f"unknown tool {name}"}


def gemini_request(contents: list[dict], use_tools: bool = True) -> dict:
    """Один вызов Gemini; возвращает content модели (dict)."""
    if not API_KEY:
        raise RuntimeError("GEMINI_API_KEY is not set")
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{MODEL}:generateContent"
    today = dt.datetime.now().astimezone().isoformat(timespec="seconds")
    payload: dict = {
        "systemInstruction": {"parts": [{"text": SYSTEM_PROMPT + f"\nСейчас: {today}."}]},
        "contents": contents,
        "generationConfig": {
            "temperature": 0.3,
            "maxOutputTokens": 1024,
            "thinkingConfig": {"thinkingLevel": "LOW"},
        },
    }
    if use_tools:
        payload["tools"] = [{"functionDeclarations": TOOLS}]
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    last_error: Exception | None = None
    for attempt in range(3):
        req = urllib.request.Request(
            url,
            data=data,
            headers={"Content-Type": "application/json", "x-goog-api-key": API_KEY},
        )
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            candidates = body.get("candidates") or []
            if not candidates:
                raise RuntimeError("empty response")
            content = candidates[0].get("content") or {}
            if not content.get("parts"):
                raise RuntimeError("no content parts")
            return content
        except urllib.error.HTTPError as exc:
            last_error = exc
            detail = exc.read().decode("utf-8", "replace")
            if exc.code in (429, 500, 502, 503, 504) and attempt < 2:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise RuntimeError(f"Gemini HTTP {exc.code}: {detail[:300]}") from exc
        except Exception as exc:
            last_error = exc
            if attempt < 2:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise
    raise RuntimeError(str(last_error))


def parts_text(parts: list[dict]) -> str:
    return "".join(p.get("text", "") for p in parts if isinstance(p, dict) and "text" in p and not p.get("thought")).strip()


def chat_turn(conn: sqlite3.Connection, session_id: str, message: str, image: dict | None = None) -> str:
    add_message(conn, session_id, "user", message)
    hist = history(conn, session_id, limit=20)
    contents: list[dict] = [
        {"role": "model" if m["role"] == "assistant" else "user", "parts": [{"text": m["text"]}]}
        for m in hist
    ]
    if image and image.get("data") and contents and contents[-1]["role"] == "user":
        mime = str(image.get("mime") or "image/jpeg")
        contents[-1]["parts"].append({"inlineData": {"mimeType": mime, "data": image["data"]}})
    for _ in range(6):
        content = gemini_request(contents, use_tools=True)
        parts = content.get("parts", [])
        calls = [p["functionCall"] for p in parts if isinstance(p, dict) and "functionCall" in p]
        if not calls:
            text = parts_text(parts) or "Готово."
            add_message(conn, session_id, "assistant", text)
            return text
        contents.append(content)
        responses: list[dict] = []
        for call in calls:
            name = call.get("name", "")
            args = call.get("args") or {}
            result = execute_tool(conn, name, args)
            responses.append({"functionResponse": {"name": name, "response": {"result": result}}})
        contents.append({"role": "user", "parts": responses})
    text = "Не получилось завершить действие, попробуй ещё раз."
    add_message(conn, session_id, "assistant", text)
    return text


def transcribe_audio(audio: dict) -> str:
    """Распознаёт короткую голосовую фразу (wake word) через Gemini."""
    data = str(audio.get("data") or "")
    if not data:
        return ""
    mime = str(audio.get("mime") or "audio/wav")
    if data.startswith("data:") and "," in data:
        head, data = data.split(",", 1)
        mime = head[5:].split(";")[0] or "audio/wav"
    contents = [{
        "role": "user",
        "parts": [
            {"text": "Распознай короткую фразу из этого аудио (русский язык). Верни только распознанный текст, без кавычек и пояснений. Если речи нет — верни пустую строку."},
            {"inlineData": {"mimeType": mime, "data": data}},
        ],
    }]
    content = gemini_request(contents, use_tools=False)
    return parts_text(content.get("parts", [])).strip().strip('"').strip()


def meeting_turn(conn: sqlite3.Connection, session_id: str, audio: dict, duration: int = 0) -> str:
    data = str(audio.get("data") or "")
    mime = str(audio.get("mime") or "audio/wav")
    if data.startswith("data:") and "," in data:
        head, data = data.split(",", 1)
        mime = head[5:].split(";")[0] or "audio/wav"
    if not data:
        raise RuntimeError("empty audio")
    prompt = (
        "Ты — Олег, персональный ассистент. Ниже запись встречи или разговора. "
        "Сделай структурированный итог на русском: 1) Краткое резюме (2–4 предложения). "
        "2) Ключевые договорённости и решения. 3) Задачи: кто, что, срок — если есть. "
        "4) Важные цифры и детали. Пиши кратко и по делу, без воды."
    )
    contents = [{
        "role": "user",
        "parts": [
            {"text": prompt},
            {"inlineData": {"mimeType": mime, "data": data}},
        ],
    }]
    content = gemini_request(contents, use_tools=False)
    text = parts_text(content.get("parts", [])).strip() or "Не удалось разобрать запись."
    minutes = max(1, round(duration / 60))
    add_message(conn, session_id, "user", f"🎙 Запись встречи ({minutes} мин)")
    add_message(conn, session_id, "assistant", text)
    when = dt.datetime.now().strftime("%d.%m.%Y %H:%M")
    conn.execute("INSERT INTO notes(text, created_at) VALUES (?, ?)", (f"Встреча {when}:\n{text}"[:8000], now_ms()))
    conn.commit()
    return text


def state_snapshot(conn: sqlite3.Connection, session_id: str) -> dict:
    return {
        "session_id": session_id,
        "messages": history(conn, session_id, limit=100),
        "shopping": shopping_list(conn),
        "tasks": all_tasks(conn),
        "notes": all_notes(conn),
        "reminders": all_reminders(conn),
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "OlegBackend/0.2"

    def log_message(self, fmt: str, *args) -> None:
        print(f"[{self.log_date_time_string()}] {fmt % args}", flush=True)

    def send_json(self, status: int, obj: dict) -> None:
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.end_headers()

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path == "/health":
            self.send_json(200, {"ok": True, "model": MODEL, "key": bool(API_KEY)})
            return
        if parsed.path in ("/v1/state", "/v1/history"):
            sid = parse_qs(parsed.query).get("session_id", [""])[0]
            with db_connect() as conn:
                self.send_json(200, state_snapshot(conn, sid))
            return
        if parsed.path in ("/", "/index.html"):
            file = STATIC / "index.html"
            if not file.exists():
                self.send_json(404, {"error": "static/index.html not found"})
                return
            data = file.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        self.send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path == "/v1/meeting":
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            try:
                body = json.loads(raw.decode("utf-8"))
                sid = str(body.get("session_id") or "").strip() or uuid.uuid4().hex
                audio = body.get("audio") if isinstance(body.get("audio"), dict) else {}
                duration = int(body.get("duration") or 0)
                with db_connect() as conn:
                    reply = meeting_turn(conn, sid, audio, duration)
                    snapshot = state_snapshot(conn, sid)
                self.send_json(200, {"session_id": sid, "reply": reply, "state": snapshot})
            except Exception as exc:
                self.send_json(502, {"error": str(exc)})
            return
        if parsed.path == "/v1/transcribe":
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            try:
                body = json.loads(raw.decode("utf-8"))
                audio = body.get("audio") if isinstance(body.get("audio"), dict) else {}
                text = transcribe_audio(audio)
                print(f"[transcribe] {text!r}", flush=True)
                self.send_json(200, {"text": text})
            except Exception as exc:
                self.send_json(502, {"error": str(exc)})
            return
        if parsed.path in ("/v1/check", "/v1/delete", "/v1/add", "/v1/update"):
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            try:
                body = json.loads(raw.decode("utf-8"))
                kind = str(body.get("kind") or "")
                tables = {"shopping": "list_items", "tasks": "tasks", "notes": "notes", "reminders": "reminders"}
                if kind not in tables:
                    self.send_json(400, {"error": "bad kind"})
                    return
                with db_connect() as conn:
                    if parsed.path == "/v1/update":
                        item_id = int(body.get("id") or 0)
                        if item_id <= 0 or kind not in ("tasks", "reminders"):
                            self.send_json(400, {"error": "bad update"})
                            return
                        if kind == "tasks":
                            due = body.get("due_at")
                            due = str(due).strip() if due else None
                            title = body.get("text")
                            if title is not None:
                                conn.execute("UPDATE tasks SET title=?, due_at=? WHERE id=?", (str(title).strip(), due, item_id))
                            else:
                                conn.execute("UPDATE tasks SET due_at=? WHERE id=?", (due, item_id))
                        else:
                            when = body.get("remind_at")
                            when = str(when).strip() if when else None
                            if not when:
                                self.send_json(400, {"error": "remind_at required"})
                                return
                            conn.execute("UPDATE reminders SET remind_at=? WHERE id=?", (when, item_id))
                    elif parsed.path == "/v1/add":
                        text = str(body.get("text") or "").strip()
                        if not text:
                            self.send_json(400, {"error": "empty text"})
                            return
                        ts = now_ms()
                        if kind == "shopping":
                            qty = str(body.get("quantity") or "").strip() or None
                            conn.execute("INSERT INTO list_items(list_name, text, quantity, created_at) VALUES ('shopping', ?, ?, ?)", (text, qty, ts))
                        elif kind == "tasks":
                            due = str(body.get("due_at") or "").strip() or None
                            conn.execute("INSERT INTO tasks(title, due_at, created_at) VALUES (?, ?, ?)", (text, due, ts))
                        elif kind == "notes":
                            conn.execute("INSERT INTO notes(text, created_at) VALUES (?, ?)", (text, ts))
                        else:
                            when = str(body.get("remind_at") or "").strip() or None
                            if not when:
                                self.send_json(400, {"error": "remind_at required"})
                                return
                            conn.execute("INSERT INTO reminders(text, remind_at, created_at) VALUES (?, ?, ?)", (text, when, ts))
                    else:
                        item_id = int(body.get("id") or 0)
                        if item_id <= 0:
                            self.send_json(400, {"error": "bad id"})
                            return
                        table = tables[kind]
                        if parsed.path == "/v1/check":
                            conn.execute(f"UPDATE {table} SET done=? WHERE id=?", (1 if body.get("done") else 0, item_id))
                        else:
                            conn.execute(f"DELETE FROM {table} WHERE id=?", (item_id,))
                    conn.commit()
                    sid = str(body.get("session_id") or "")
                    self.send_json(200, state_snapshot(conn, sid))
            except Exception as exc:
                self.send_json(500, {"error": str(exc)})
            return
        if parsed.path != "/v1/chat":
            self.send_json(404, {"error": "not found"})
            return
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        try:
            body = json.loads(raw.decode("utf-8"))
        except Exception:
            self.send_json(400, {"error": "invalid json"})
            return
        message = (body.get("message") or "").strip()
        if not message:
            self.send_json(400, {"error": "message is empty"})
            return
        session_id = (body.get("session_id") or "").strip() or uuid.uuid4().hex
        image = body.get("image")
        if isinstance(image, dict):
            data = str(image.get("data") or "")
            if data.startswith("data:") and "," in data:
                head, data = data.split(",", 1)
                mime = head[5:].split(";")[0] or "image/jpeg"
            else:
                mime = str(image.get("mime") or "image/jpeg")
            image = {"mime": mime, "data": data}
        else:
            image = None
        try:
            with db_connect() as conn:
                reply = chat_turn(conn, session_id, message, image)
                snapshot = state_snapshot(conn, session_id)
            self.send_json(200, {"session_id": session_id, "reply": reply, "state": snapshot})
        except Exception as exc:
            self.send_json(502, {"error": str(exc)})


def main() -> int:
    DB.parent.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"Oleg backend on http://{HOST}:{PORT} model={MODEL}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
