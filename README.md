# Диктовка Gemini TJ

Нативное Android-приложение (`com.umedjon.dictationtj`, `arm64-v8a`) — полный перенос всех возможностей плагина «Диктовка Gemini TJ» с максимальной производительностью и поддержкой Jieshuo и TalkBack:

- **TinyASR (офлайн, нативный Rust JNI ARM64)**: `libtinyasr_jni.so` из открытого `dkaraush/tinyasr` (GPL-3.0-or-later), `Silero VAD`, `TinyLID` (78 языков), `TinyPar` (абзацы), загрузка `tg.tzf` и `en-ru-uk.tzf` по требованию, многоядерная обработка на big-ядрах.
- **Gemini Live & Batch** (нативный `OkHttp WebSocket` без WebView): `thinkingLevel`, `languageCodes`, `SMART` + `customVocabulary`, защита от обрезки, автосмена моделей, ротация нескольких ключей.
- **ElevenLabs Scribe v3 / v3 Live** (нативный `OkHttp WebSocket`): `transcript_edit`, проверка баланса.
- **Стандартное распознавание Android (`SpeechRecognizer`)**.
- **Служба специальных возможностей (`DictationAccessibilityService`)**: вставка/черновик в реальном времени, автоотправка, чтение/очистка/удаление последнего предложения, hints, курсор в конец.
- **Мгновенный запуск жестом**: ярлык/активность `Старт диктовки TJ` (`DictateActivity`) и плитка быстрых настроек.
- **Полный набор голосовых команд**, **история записей** (до 10 WAV с прослушиванием, повтором и «Поделиться»), **выбор аудиофайлов**, **диагностика**, **автообновления** (стандарт SmartVoice TJ).

Сборка выполняется исключительно в GitHub Actions (`.github/workflows/build-release.yml`).
