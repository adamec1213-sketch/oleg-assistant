# Backend «Олег» (MVP)

Python 3.10+, стандартная библиотека. Зависимостей нет.

## Запуск

```powershell
cd smart-assistant/backend
python app.py
```

Сервер: `http://0.0.0.0:8000` (в локальной сети — `http://<IP-компьютера>:8000`).

## Настройки

Файл `.env`:

```
GEMINI_API_KEY=...
GEMINI_MODEL=gemini-3.5-flash-lite
GOOGLE_CLIENT_ID=...
GOOGLE_CLIENT_SECRET=...
GOOGLE_IOS_CLIENT_ID=...
GOOGLE_IOS_URL_SCHEME=...
```

## API

- `GET /health` — состояние.
- `POST /v1/chat` — `{"session_id":"...", "message":"..."}` → ответ Олега + состояние.
- `GET /v1/state?session_id=...` — история, список покупок, задачи, заметки, напоминания.
- `GET /` — веб-чат для проверки.

## Инструменты (function calling)

- `add_shopping_item`, `get_shopping_list`
- `add_note`
- `add_task`, `get_tasks`
- `add_reminder`, `get_reminders`

Хранение: SQLite `oleg.db` (messages, list_items, notes, tasks, reminders).

## Проверено

- «Добавь в список покупок молоко, хлеб и яйца» → 3 позиции в списке.
- «Что в списке покупок?» → перечисляет.
- «Запиши заметку: проверить фундамент на объекте» → заметка.
- «Поставь задачу позвонить заказчику завтра в 10:00» → задача с due_at.
- «Напомни завтра в 9:00 проверить бетон» → напоминание с remind_at.
