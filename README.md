# Олег — персональный ИИ-ассистент

Приложение для iPhone + очки Ray-Ban Meta Gen 2 + Bluetooth-наушники. Личный секретарь, строительный эксперт и универсальный ИИ-помощник. Полное ТЗ — в [TZ.md](TZ.md).

## Что уже работает

- **Backend MVP** (`backend/app.py`): чат с Gemini 3.5 Flash Lite, история в SQLite, инструменты (function calling):
  - список покупок;
  - заметки;
  - задачи;
  - напоминания.
- **Веб-чат** (`backend/static/index.html`) — можно открыть с телефона в той же Wi-Fi сети.
- **Google OAuth** настроен: Web- и iOS-клиенты, тестовый пользователь; значения лежат в `backend/.env` (не в репозитории).
- **Обход Capture LED** на очках выполнен через MobileConfig (без перепрошивки): Live 30 fps, фото сохраняются. Подробности — в проекте `meta-led-bypass` (вне этого репозитория).

## Структура

```
backend/            FastAPI-подобный MVP на стандартной библиотеке Python
  app.py            сервер: /health, /v1/chat, /v1/state
  static/index.html веб-чат
  .env.example      пример настроек (ключи не коммитим)
  README.md         запуск и API
docs/               архитектура, Google OAuth, подключение Android
TZ.md               техническое задание
```

## Быстрый старт backend

```powershell
cd backend
copy .env.example .env    # заполнить GEMINI_API_KEY и Google OAuth
python app.py
```

Открыть: `http://127.0.0.1:8000` или `http://<IP-компьютера>:8000` с телефона.

## Архитектура

См. [docs/architecture.md](docs/architecture.md). Кратко:

```
iPhone (SwiftUI) ── HTTPS ── Backend (Python) ── Gemini API
   │                           │
   ├─ Google Sign-In           ├─ SQLite / PostgreSQL
   ├─ DAT SDK (камера очков)   ├─ RAG: СП/ГОСТ/чертежи
   ├─ Wake word «Олег»         ├─ файлы и документы
   └─ AirPods / Bluetooth      └─ уведомления
```

## План

1. Google-вход в backend и веб-чат.
2. Каркас iOS-приложения (SwiftUI) + сборка в GitHub Actions, установка через Sideloadly.
3. Голосовой ввод, wake word «Олег», TTS.
4. Камера очков: «что это / как правильно», чертежи и файлы.
5. Документы (PDF/DOCX/XLSX), календарь, встречи, уведомления.
