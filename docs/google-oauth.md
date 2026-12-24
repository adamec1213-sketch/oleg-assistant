# Google OAuth — настройка проекта «Олег»

Дата: 24.12.2026.

## Проект

- Название: `Олег Ассистент`
- Project ID: `oleg-assistant-518623`
- Project number: `528217366005`
- Аккаунт: `adamec1213@gmail.com`

## OAuth consent

- App name: `Oleg Assistant`
- User type: External
- Publishing status: Testing
- Test user: `adamec1213@gmail.com`

## Клиенты

- Web (`Oleg Backend`):
  - Client ID: `528217366005-4mubtj1810arcuf5tjis8n7igtied4fa.apps.googleusercontent.com`
  - Secret: в `backend/.env`
  - Redirect URI: `http://localhost:8000/auth/google/callback`
- iOS (`iOS client 1`):
  - Bundle ID: `com.oleg.assistant`
  - Client ID: `528217366005-31k25b4sk32dilemso96aq3ofaqjufee.apps.googleusercontent.com`
  - URL scheme: `com.googleusercontent.apps.528217366005-31k25b4sk32dilemso96aq3ofaqjufee`
  - Team ID: временно `ABCDE12345` — заменить на реальный Apple Team ID, когда появится Apple Developer.
- Android: создать позже, package `com.oleg.assistant`, SHA-1 после сборки.

## Значения в backend/.env

- `GOOGLE_CLIENT_ID`
- `GOOGLE_CLIENT_SECRET`
- `GOOGLE_IOS_CLIENT_ID`
- `GOOGLE_IOS_URL_SCHEME`

## Осталось

- Google Calendar API — по желанию (Enable + scope `.../auth/calendar`).
- Android OAuth client — после сборки APK.
- Реальный Apple Team ID.
