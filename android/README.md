# Олег — Android-приложение (MVP)

Нативная обёртка WebView + локальный интерфейс. Собрано без Gradle, вручную через Android build-tools 35.

## Исходники

- `src/com/oleg/assistant/MainActivity.java` — WebView, мост `Android` для TTS и распознавания речи.
- `assets/index.html` — весь интерфейс: чат, дела, документы, профиль, настройки.
- `AndroidManifest.xml` — пакет `com.oleg.assistant`, разрешения INTERNET и RECORD_AUDIO.
- `res/` — иконка, тема, строки.

## Сборка

Нужны JDK 21, Android SDK platform 35 и build-tools 35.0.0.

```powershell
# из корня android/
aapt2 compile --dir res -o build/res.zip
aapt2 link -o build/base.apk -I <android.jar> --manifest AndroidManifest.xml -A assets \
  --java build/gen --auto-add-overlay -R build/res.zip
javac -encoding UTF-8 -source 8 -target 8 -cp <android.jar> -d build/classes \
  build/gen/com/oleg/assistant/R.java src/com/oleg/assistant/MainActivity.java
d8 --lib <android.jar> --min-api 26 --output build/dex <все .class>
# добавить classes.dex в build/base.apk → build/withdex.apk
zipalign -f 4 build/withdex.apk build/aligned.apk
apksigner sign --ks build/debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out build/oleg.apk build/aligned.apk
```

Установка:

```powershell
adb install -r build/oleg.apk
adb shell pm grant com.oleg.assistant android.permission.RECORD_AUDIO
adb shell am start -n com.oleg.assistant/.MainActivity
```

## Возможности MVP

- Чат с backend (`http://192.168.1.83:8000` по умолчанию; адрес меняется в настройках).
- Список покупок, задачи, заметки, напоминания.
- Голосовой ввод через Android SpeechRecognizer (ru-RU); запись автоматически останавливается после 2 секунд тишины.
- Озвучивание ответов мужским голосом через Android TextToSpeech (ru-RU); звук и микрофон маршрутизируются в Bluetooth-гарнитуру (Ray-Ban Meta через HFP/SCO).
- Остановка озвучки голосом: «стоп», «хватит», «достаточно», «замолчи», «прекрати», «перестань» и др.
- Камера Ray-Ban Meta через Visor VDK: кнопка 📷 и голосовые запросы «что это», «на что я смотрю», «посмотри», «как правильно»; фото уходит в Gemini Vision.
- Wake word «Олег»: пока приложение открыто на экране, оно слушает микрофон (очков или телефона); «Олег» → слушает вопрос, «Олег, …» → сразу выполняет команду. Отключается в настройках.
- Тёмный интерфейс, нижняя навигация: Чат / Дела / Документы / Профиль.
- Настройки: адрес backend, озвучка, новый диалог.
