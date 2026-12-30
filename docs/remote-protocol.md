# mzhn-remote: LAN API управления ТВ (WSS)

Сервер встроен в Android launcher `com.rslnmzhn.tvware.lrclib` и не зависит от экрана настроек:
он живёт в процессе `LauncherApp` (том же, что HOME/лаунчер), переживает закрытие экрана
настроек и открытые поверх лаунчера приложения, пока жив процесс. В настройках лаунчера
есть экран **«Удалённое управление»**: включение/выключение сервера, отзыв устройств и
вручную открываемое **окно сопряжения**. Сервер по умолчанию включён; выключатель и
список устройств сохраняются в приватных файлах приложения.

## Транспорт и обнаружение

- **Адрес:** `wss://<LAN-IP>:8767/v1` (только путь `/v1`, другие пути получают HTTP 404 до
  WebSocket upgrade).
- **TLS:** 1.2 / 1.3, самоподписанный ECDSA P-256 сертификат (`CN=tv-ware`,
  SAN `DNS:localhost, IP:127.0.0.1`), создаётся один раз и постоянно хранится в приватном
  каталоге приложения `files/remote_server/` (`identity.key`, `identity.crt`). Перезапуск
  приложения/устройства сертификат не меняет.
- **Пиннинг клиента:** SHA-256 от **полного DER-кодирования сертификата** (64 lowercase hex).
  Это не SPKI-pin: клиент должен сравнить `sha256(certificate.encoded)` (в OkHttp —
  кастомный `X509TrustManager`, а не `CertificatePinner`). При сопряжении на ТВ показываются
  **первые 12 hex** этого SHA-256; клиент показывает тот же код у себя, пользователь
  сравнивает и нажимает «Подтвердить» на ТВ. Отпечаток не является секретом.
- **mDNS:** сервис `_tvware._tcp.local.`, порт `8767`, имя инстанса = `Build.MODEL`
  (до 48 символов, например `CANDY MatrixTV EE`). TXT: `v=1`, `path=/v1`,
  `fp=<первые 12 hex SHA-256 сертификата>`.

## WebSocket и JSON

- Текстовые кадры WebSocket: UTF-8 JSON, входящий лимит **16 KiB**. Бинарные кадры: входящий
  лимит **64 KiB** (используются только для загрузки обоев). Клиентские кадры обязаны быть
  masked (RFC 6455), фрагментация поддерживается в пределах лимита. Сервер шлёт unmasked
  кадры. Ping/pong поддерживаются, close эхом завершает соединение.
- Запрос:

```json
{"id":1,"op":"pair","name":"Pixel 9"}
```

`id` — целое (эхо в ответе; при отсутствии/`null` в ошибке будет `id:null`). `op` — строка.

- Успех:

```json
{"id":1,"ok":true,"data":{...}}
```

- Ошибка:

```json
{"id":1,"ok":false,"error":"code"}
```

`data` у командных op — `{}`; у `status`, `apps`, `pair` — описано ниже. Неизвестные поля
запроса игнорируются. Неизвестный `op` → `unknown_op`.

### События (server push)

После авторизации соединения сервер сам присылает (без `id`, не является ответом на запрос; id
события нет):

```json
{"event":"status","data":{...}}
```

`data` идентичен `data` op `status`. Первый push приходит вскоре после `pair`/`auth`,
далее проверка раз в секунду: push отправляется при изменении статуса (включая позицию
трека и оставшиеся секунды таймера сна) либо как heartbeat раз в 30 секунд. Клиент не должен
отвечать на событие; ответы на запросы приходят отдельными сообщениями с тем же `id`.

## Операции

### `pair` — запрос сопряжения (без секрета)

```json
{"id":1,"op":"pair","name":"Pixel 9"}
```

- `name`: строка 1..64 символа, без управляющих символов (обязательна).
- Сервер создаёт **pending-запрос**, который виден **только** в открытом вручную окне
  «Сопряжение» на ТВ. Никаких автоматических подтверждений, уведомлений или показа запроса вне
  этого окна нет. Пользователь видит имя клиента, его IP и первые 12 hex SHA-256 сертификата
  сервера и явно нажимает «Подтвердить» или «Отклонить».
- Успех (после нажатия OK): `{"id":1,"ok":true,"data":{"token":"<43 символа base64url>"}}`.
  Токен — 32 случайных байта (`SecureRandom`), хранится на ТВ только как SHA-256 hex.
  Соединение, выполнившее `pair`, **считается авторизованным** этим устройством.
- Ожидание ответа пользователя — до 60 секунд (`pair_timeout`). Отклонение —
  `pair_rejected`, остановка сервера — `unavailable`, лимит устройств (16) — `max_devices`.
- Rate limit: не более 3 запросов `pair` на IP за 5 минут, не более 3 pending-запросов
  одновременно (иначе `rate_limited`).

### `auth` — авторизация токеном

```json
{"id":2,"op":"auth","token":"..."}
```

- Успех: `{"id":2,"ok":true,"data":{}}`; соединение авторизовано, обновляется `lastSeen`.
- Неверный/отозванный токен → `unauthorized`. После 5 ошибок в одном соединении сервер
  отправляет close 1008; не более 10 ошибок на IP за 5 минут, далее `rate_limited` + close.
- Остальные op до успешного `pair`/`auth` возвращают `unauthorized`.

### `status`

```json
{"id":3,"op":"status"}
```

`data`:

```json
{
  "name": "CANDY MatrixTV EE",
  "volume": 0,
  "muted": false,
  "brightness": 15,
  "sleepRemainingSec": 0,
  "media": {
    "title": "",
    "artist": "",
    "positionMs": 0,
    "durationMs": 0,
    "playing": false
  },
  "favorites": ["com.google.android.youtube.tv"]
}
```

- `name` — `Build.MODEL` (fallback `Android TV`).
- `volume` — 0..100 (округление системной громкости потока `STREAM_MUSIC`).
- `muted` — системный mute потока `STREAM_MUSIC` (`AudioManager.isStreamMute`).
- `brightness` — 15..100: яркость оверлея лаунчера (`BrightnessMuteController`), та же
  величина, что показывает экран настроек/слайдер MUTE (не системная подсветка панели).
- `sleepRemainingSec` — оставшиеся секунды таймера сна, `0` если таймер выключен.
- `media` — активная MediaSession; без активной сессии поля пустые/нули, `playing:false`;
  `positionMs` экстраполируется на текущий момент для играющего трека.
- `favorites` — список package, закреплённых в лаунчере (pinned).

### `apps`

```json
{"id":4,"op":"apps"}
```

`data`: `{"apps":[{"package":"...","label":"...","icon":"<base64 PNG>"}]}`.

- Список установленных launchable-приложений (leanback/обычный launcher), тот же, что в
  лаунчере. `label` — локализованное имя. `icon` — стандартный Base64 **без префикса**
  `data:...`, PNG 128×128 (для приложений без иконки — пустая строка). Ответ может быть
  большим (несколько МБ).

### `launch`

```json
{"id":5,"op":"launch","package":"com.google.android.youtube.tv"}
```

- `package` обязан матчить `^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$` и быть в списке
  launchable-приложений лаунчера; запускается только launcher-intent этого package. Любые
  shell-команды, произвольные intent/URL/компоненты и неизвестные package запрещены.
- Ошибки: `invalid_request`, `not_found`, `failed`.

### `volume`, `mute`

```json
{"id":6,"op":"volume","value":35}
{"id":7,"op":"mute","value":true}
```

- `volume`: целое 0..100 → `AudioManager.setStreamVolume(STREAM_MUSIC, ..., 0)`.
- `mute`: boolean → `ADJUST_MUTE` / `ADJUST_UNMUTE` для `STREAM_MUSIC`.
- Ошибки: `invalid_request`, `failed`.

### `brightness`

```json
{"id":8,"op":"brightness","value":60}
```

- `value`: целое 15..100 → яркость лаунчера (оверлей); значение клампится в 15..100.
- Ошибки: `invalid_request`.

### `sleepTimer`

```json
{"id":9,"op":"sleepTimer","minutes":30}
{"id":10,"op":"sleepTimer","minutes":0}
```

- `minutes`: целое 0..240. `0` отменяет активный таймер (успех даже если таймера нет).
  Положительное значение запускает таймер сна; движок нормализует 5..240 минут.
- Для запуска требуется включённая служба специальных возможностей таймера сна
  (`SleepTimerAccessibilityService`, её включает пользователь в системных настройках);
  иначе явная ошибка `accessibility_unavailable`. Таймер при срабатывании выполняет
  HOME + lock screen как и штатный таймер.
- Ошибки: `invalid_request`, `accessibility_unavailable`.

### `media`

```json
{"id":11,"op":"media","action":"play"}
{"id":12,"op":"media","action":"seek","positionMs":42000}
```

- `action`: `play`, `pause`, `next`, `previous`, `seek`.
- Для `seek` обязательно целое `positionMs >= 0` (клампится по длительности трека).
- Работает только с активной MediaSession; если её нет — `no_media`.
- `play`/`pause` идемпотентны (если уже играет/пауза — успех). Если сессия не поддерживает
  действие (`canPlayPause`/`canSkipNext`/`canSkipPrevious`/`canSeek`) — `unsupported`.
- Ошибки: `invalid_request`, `no_media`, `unsupported`, `failed`.

### `key`

```json
{"id":13,"op":"key","code":3}
```

`code` — Android keycode int. Поддерживаются только явно перечисленные коды, реализация —
`AccessibilityService.performGlobalAction` (сервис `SleepTimerAccessibilityService`):

| keycode | Действие | GLOBAL_ACTION |
|---|---|---|
| 3 (`KEYCODE_HOME`) | HOME | `GLOBAL_ACTION_HOME` (2) |
| 4 (`KEYCODE_BACK`) | BACK | `GLOBAL_ACTION_BACK` (1) |
| 223 (`KEYCODE_SLEEP`) | блокировка/сон (ближайшее публичное действие) | `GLOBAL_ACTION_LOCK_SCREEN` (8) |
| 19 (`KEYCODE_DPAD_UP`) | вверх | `GLOBAL_ACTION_DPAD_UP` (16) |
| 20 (`KEYCODE_DPAD_DOWN`) | вниз | `GLOBAL_ACTION_DPAD_DOWN` (17) |
| 21 (`KEYCODE_DPAD_LEFT`) | влево | `GLOBAL_ACTION_DPAD_LEFT` (18) |
| 22 (`KEYCODE_DPAD_RIGHT`) | вправо | `GLOBAL_ACTION_DPAD_RIGHT` (19) |
| 23 (`KEYCODE_DPAD_CENTER`) | OK | `GLOBAL_ACTION_DPAD_CENTER` (20) |

- Любой другой keycode → `unsupported`. Если сервис специальных возможностей не подключён
  или `performGlobalAction` вернул false → `accessibility_unavailable` / `unsupported`.
  Прямой инъекции key events, shell или root нет.

### Загрузка обоев

1. `{"id":14,"op":"wallpaperStart","size":1234567,"mime":"image/png"}` →

   `{"id":14,"ok":true,"data":{}}`.

   Допустимые `mime` (lowercase): `image/png`, `image/jpeg`, `image/webp`, `image/gif`
   (до 20 MiB), `video/mp4`, `video/webm` (до 96 MiB). Иначе `invalid_mime` / `too_large`;
   при уже идущей загрузке на этом соединении — `busy`.
2. Клиент отправляет **бинарные WebSocket-кадры** (opcode 2) суммарным размером ровно `size`
   байт; каждый кадр не более **64 KiB (65536 байт)**. Промежуточных JSON-ответов на чанки нет.
   Если чанк пришёл без активной загрузки → JSON-ошибка `{"id":null,"ok":false,
   "error":"unexpected_binary"}`. При превышении размера/ошибке записи загрузка сбрасывается
   и приходит `{"id":null,"ok":false,"error":"size_mismatch"|"failed"}`. Пока идёт загрузка,
   прочие текстовые op (кроме `wallpaperFinish`) возвращают `upload_in_progress` (кроме
   `busy` у повторного `wallpaperStart`).
3. `{"id":15,"op":"wallpaperFinish"}` → после проверки и сохранения
   `{"id":15,"ok":true,"data":{}}`. Сервер проверяет фактический формат файла (PNG/JPEG/GIF/WebP
   — декодируется; MP4/WebM — поддерживается декодером на устройстве), соответствие
   объявленному типу и лимиту, сохраняет как пользовательские обои лаунчера (иконка/видео),
   удаляет старые. При недоборе байт — `size_mismatch` (загрузка сбрасывается), без старта —
   `no_upload`, при неверном содержимом — `invalid_media`, слишком большом файле — `too_large`.
   При обрыве соединения временный файл удаляется.

### `wallpaperBlur`, `lyricsEnabled`

```json
{"id":16,"op":"wallpaperBlur","value":40}
{"id":17,"op":"lyricsEnabled","value":true}
```

- `wallpaperBlur`: целое 0..100 → процент размытия пользовательских обоев в настройках лаунчера.
- `lyricsEnabled`: boolean → показ текста песни.
- Ошибки: `invalid_request`.

## Трансляция экрана, касания и текст

Интерфейс одинаков для Windows- и Android-клиентов: тот же WSS `/v1`, те же JSON-op и
нормированные координаты; различий по платформе клиента нет.

### `capabilities`

```json
{"id":18,"op":"capabilities"}
```

`data`: `{"stream":true,"touch":true,"text":false}` — ровно три boolean:

- `stream` — доступен ли захват экрана (`MediaProjection`).
- `touch` — включено ли на ТВ явное разрешение «Касания и ввод с пульта» **и** служба
  специальных возможностей подключена. На устройствах с `FEATURE_FAKETOUCH` нужен
  `canPerformGestures` (реальный `dispatchGesture`); на ТВ без `android.hardware.faketouch`
  (например Candy TV) используется работающий D-pad fallback (см. ниже).
- `text` — включено то же разрешение **и** удалённый IME (`TV Launcher Remote Input`)
  выбран/активен. Пока пользователь сам не выберет этот IME в системных настройках ТВ,
  `text:false` и op `text` вернёт `unsupported`.

### `streamStart`, `streamStop` и событие `stream`

```json
{"id":19,"op":"streamStart","maxSize":1280,"fps":30,"bitrate":4000000}
{"id":20,"op":"streamStop"}
```

`maxSize`, `fps`, `bitrate` можно не передавать — значения по умолчанию
`1280 / 30 / 4000000`. Все три поля, если переданы, должны быть положительными целыми
(иначе `invalid_request`). Сервер выбирает безопасный профиль:

| Профиль | maxSize | fps | bitrate (cap) |
|---|---|---|---|
| 1 | 960 | 15 | 1 Мбит/с |
| 2 | 1280 | 30 | 4 Мбит/с |
| 3 | 1920 | 30 | 8 Мбит/с |
| 4 | 1920 | 60 | 15 Мбит/с |

Берётся старший профиль, у которого `maxSize` и `fps` не больше запрошенных
(`maxSize` клампится в 960..1920, `fps` в 15..60), а `bitrate` = `min(запрошенный,
cap профиля)` в пределах 1..15 Мбит/с. Фактические размеры кадра сохраняют пропорции
экрана ТВ (например 1280×720 для 1920×1080) и дополнительно ограничиваются
возможностями H.264-энкодера устройства.

- `streamStart` при принятии сразу отвечает `{"id":19,"ok":true,"data":{}}`. Одновременно
  может быть только один поток на весь сервер. Если поток уже идёт (этим же или другим
  соединением), ответ — явная ошибка `busy`. Если захват недоступен — `unsupported`.
- После `ok` инициатор получает событие:

```json
{"event":"stream","data":{"state":"pending","width":0,"height":0,"reason":""}}
```

  Состояния: `pending` (запрошено системное согласие), `started` (реально захватываемые
  `width`×`height`), `stopped`, `error`. Поля `width`, `height`, `reason` присутствуют
  всегда: у `pending` размеры 0; у `stopped`/`error` сохраняются последние размеры;
  `reason` — строка (`""`, `client_stop`, `consent_denied`, `consent_timeout`,
  `notification_stop`, `projection_stopped`, `disconnected`, `revoked`, `encoder_error`,
  `capture_failed`, ...). События `stream` получает только инициатор потока.
- **Системное согласие обязательно каждый сеанс**: на ТВ открывается системный диалог
  `MediaProjection` (`ScreenCaptureConsentActivity`). Без нажатия «Начать» пользователем ТВ
  поток не стартует; отказ/Back → событие `error` с `reason:"consent_denied"`; ожидание
  согласия ограничено 60 с (`consent_timeout`). Автоподтверждения нет.
- **Foreground service**: на время захвата поднимается `ScreenStreamService` с типом
  `mediaProjection`, постоянно видимым уведомлением «Трансляция экрана» и кнопкой
  **«Остановить»** (действие всегда доступно, даже если клиент завис). На Android 13+
  для показа уведомления нужно явно нажать «Разрешить уведомления» на экране
  «Удалённое управление»; без разрешения служба работает, но система может скрыть
  уведомление. Звук не захватывается (только видео).
- **Бинарные сообщения сервера** (WebSocket binary) идут **только инициатору** `streamStart`
  и только в состоянии `started`:

  | Смещение | Размер | Поле |
  |---|---|---|
  | 0 | 1 байт | flags: `1` = config (SPS/PPS), `2` = keyframe; комбинации по OR |
  | 1 | 8 байт | PTS, unsigned big endian, микросекунды |
  | 9 | N | H.264 Annex B (start codes `00 00 00 01`), ровно один access unit или config |

  Каждое бинарное сообщение — один access unit либо один config (SPS/PPS). Config имеет
  `PTS=0`. При переполнении очереди отправки (32 кадра) сервер не блокирует энкодер:
  промежуточные кадры отбрасываются, перед keyframe очередь очищается и при необходимости
  повторно добавляется config. Другие соединения не получают ни бинарных кадров, ни
  событий `stream`.
- `streamStop` (только инициатор) → `ok`, затем событие `stopped` с `reason:"client_stop"`
  и остановка захвата/службы. Без активного потока — `no_stream`, от другого соединения —
  `forbidden`.
- Поток **автоматически останавливается** при обрыве WebSocket инициатора (`disconnected`),
  отзыве его устройства (`revoked`), остановке/выключении сервера (`server_stopped`),
  нажатии «Остановить» в уведомлении (`notification_stop`), системном отзыве projection
  (`projection_stopped`). При этом освобождаются `VirtualDisplay`, `MediaCodec`, `Surface`,
  `MediaProjection`, буфер незавершённого жеста, а foreground service и уведомление
  закрываются. Если Android-клиент свернулся/потерял сеть, его WebSocket закрывается и
  сервер выполняет ту же остановку.
- Защищённые окна (`FLAG_SECURE`) Android сам показывает чёрными в `MediaProjection`;
  обходов нет.

### `touch`

```json
{"id":21,"op":"touch","action":"down","x":0.25,"y":0.5}
{"id":22,"op":"touch","action":"move","x":0.28,"y":0.52}
{"id":23,"op":"touch","action":"up","x":0.28,"y":0.52}
```

- `action`: `down`, `move`, `up`, `cancel`; `x`, `y` — нормализованные координаты
  `0..1` от полного экрана ТВ (для `down`/`move`/`up` обязательны; для `cancel`
  необязательны). Выход за 0..1, NaN/Inf, отсутствие полей → `invalid_request`.
- Требования: активный поток **этого же соединения** в состоянии `started` и включённое
  на ТВ разрешение «Касания и ввод с пульта» + подключённая служба специальных
  возможностей с `canPerformGestures`. Иначе явные ошибки: `stream_required` (нет
  активного потока этого соединения/он ещё `pending`), `forbidden` (поток принадлежит
  другому соединению), `touch_disabled` (разрешение ТВ выключено),
  `accessibility_unavailable` / `unsupported` (служба/жесты недоступны).
- На устройствах с `FEATURE_FAKETOUCH` — реализация через
  `AccessibilityService.dispatchGesture` (без чтения окон и без `canRetrieveWindowContent`):
  `down`/`move` накапливают точки, `up` отправляет один атомарный жест — короткое нажатие =
  tap, неподвижное удержание ≥500 мс = long press, движение = swipe/drag. `cancel` и
  обрыв/остановка потока очищают буфер без отправки жеста; уже отправленный системный жест
  завершается штатно (зависшего указателя нет). Это не потоковый live-touch: визуальный
  отклик начинается после `up`/жеста.
- **TV без touch/faketouch (Candy TV)**: Android 14 `AccessibilityServiceConnection.
  dispatchGesture()` проверяет `WindowManagerService.isTouchOrFaketouchDevice()`, который
  возвращает только `PackageManager.FEATURE_FAKETOUCH`; на ТВ с одними `leanback/gamepad`
  каждый `dispatchGesture` сразу завершается `onCancelled` без инъекции. Сервер определяет
  это по `FEATURE_FAKETOUCH` и использует D-pad fallback через
  `performGlobalAction(GLOBAL_ACTION_DPAD_*)`, без новых разрешений и без чтения окон:
  - tap / hold → `GLOBAL_ACTION_DPAD_CENTER` (OK по текущему фокусу; долгое удержание
    деградирует до нажатия);
  - свайп вверх → 1..5 × `DPAD_DOWN` (фокус/список вниз), вниз → `DPAD_UP`,
    влево → `DPAD_RIGHT`, вправо → `DPAD_LEFT`; координаты задают только направление и
    амплитуду, не абсолютную точку;
  - `scroll`: положительная delta → `ceil(delta)` × `DPAD_DOWN` (до 8 шагов), отрицательная
    → `DPAD_UP`; шаги идут с интервалом 70 мс и отменяются при `cancel`/обрыве/остановке.
  Это осознанная деградация навигации по фокусу, а не координатно-точный тач: на такой
  прошивке публичный `dispatchGesture` не работает. Режим виден в `dumpsys` сервиса
  (`touch_mode=dpad|gesture`, `dpad_actions`, `gesture_failures`).
- Для Android-клиента это те же нормализованные `down/move/up/cancel`/`scroll`, что и для
  Windows; клиентский код менять не требуется.

### `scroll`

```json
{"id":24,"op":"scroll","x":0.5,"y":0.5,"delta":1.5}
```

- `x`, `y` — `0..1`; `delta` — конечное число в диапазоне `-100..100` (деления):
  **положительная delta прокручивает содержимое вниз** (палец движется вверх), отрицательная —
  вверх. Одно деление = 18% высоты экрана, ограничение свайпа 80% высоты; длительность
  жеста 100..1000 мс. Требования к потоку/разрешению те же, что у `touch`; ошибки те же
  плюс `invalid_request`.

### `text`

```json
{"id":25,"op":"text","text":"Привет"}
```

- Коммитит строку в текущее сфокусированное поле через `InputConnection.commitText` из
  необязательного IME `TV Launcher Remote Input` (`RemoteTextViewService`): IME не
  показывает клавиатуру, не читает окно/буфер и работает только если пользователь сам
  выбрал его в системных настройках ТВ. Иначе `unsupported`. Также требуются активный
  поток этого соединения (`stream_required`/`forbidden`) и разрешение «Касания и ввод с
  пульта» (`touch_disabled`). Пустая строка — успешный no-op; длина > 1000 символов —
  `invalid_request`. Текст не логируется.

## Коды ошибок

`invalid_json`, `invalid_request`, `unauthorized`, `rate_limited`, `unsupported`, `unknown_op`,
`no_media`, `accessibility_unavailable`, `pair_rejected`, `pair_timeout`, `max_devices`,
`unavailable`, `busy`, `upload_in_progress`, `no_upload`, `unexpected_binary`, `size_mismatch`,
`invalid_mime`, `too_large`, `invalid_media`, `not_found`, `failed`, `no_stream`, `forbidden`,
`stream_required`, `touch_disabled`.

## Лимиты и защита

- Соединений одновременно: не более 8; TLS handshake timeout 10 с; при превышении новое
  соединение сразу закрывается.
- Rate limit запросов на соединение: burst 30, пополнение 15/сек → `rate_limited`.
- `pair`: 3/5 мин на IP, 3 pending одновременно, таймаут 60 с, имя ≤ 64 символов,
  максимум 16 сохранённых устройств.
- `auth`: 5 ошибок на соединение (закрытие 1008), 10 ошибок/5 мин на IP.
- Размеры: текст ≤ 16 KiB, бинарный кадр ≤ 64 KiB, обои image ≤ 20 MiB / video ≤ 96 MiB.
- Токены: 256 бит `SecureRandom`, в файле только SHA-256 hex, сравнение constant-time;
  отзыв устройства сразу закрывает его активные WebSocket-соединения (close 1008), после
  чего токен не проходит `auth`. Сырой токен не пишется на диск и не логируется.
- Нет shell, root, произвольных intent/URI/компонентов, нет доступа к файлам вне загрузки
  обоев; `launch` только для установленных launcher-приложений.
- Сервер хранит состояние в `files/remote_server/devices.json` (только хэши токенов,
  имена, id, timestamps, флаг enabled) и `identity.key`/`identity.crt`.

## Ограничения текущей реализации

- Сам WSS-сервер работает в процессе лаунчера (`LauncherApp`) без отдельного foreground
  service для сокета: на TV HOME-процесс обычно живёт постоянно, но при убийстве процесса
  системой сервер остановится (вместе с ним остановится и активный поток) и поднимется при
  следующем старте процесса, если включён. На время трансляции экрана поднимается отдельный
  foreground service `ScreenStreamService` с видимой кнопкой остановки; при сворачивании
  TV-лаунчера захват продолжается в фоне, пока поток активен.
- Трансляция — только видео H.264 Annex B без звука. Системное согласие `MediaProjection`
  запрашивается каждый сеанс; если ТВ-приложение в фоне и система запрещает запуск
  Activity из фона, придёт `error` с `reason:"consent_unavailable"`/`consent_timeout`.
- `touch`/`scroll`: на ТВ без `android.hardware.faketouch` (Candy) используется только
  D-pad fallback (фокусная навигация, не абсолютные координаты); `dispatchGesture` на такой
  прошивке системно невозможен. На устройствах с `FEATURE_FAKETOUCH` нужны включённый
  `SleepTimerAccessibilityService` и `canPerformGestures`; мы не меняем настройки
  специальных возможностей сами. Жесты атомарны на `up`/`scroll`, без live-перетаскивания;
  удержание ограничено 10 с.
- `text` доступен только после явного выбора IME `TV Launcher Remote Input` пользователем;
  по умолчанию на ТВ остаётся штатная клавиатура и `capabilities.text=false`.
- Разрешение «Касания и ввод с пульта» по умолчанию выключено и хранится в
  `devices.json` (`touchEnabled`); оно действует только вместе с активным потоком этого
  соединения. Уведомления для кнопки остановки на Android 13+ запрашиваются только явной
  кнопкой в UI, не автоматически.
- `key=223 (SLEEP)` не может усыпить панель через публичный API без системных прав; используется
  `GLOBAL_ACTION_LOCK_SCREEN` (блокировка экрана). Для DPAD/HOME/BACK нужен включённый
  `SleepTimerAccessibilityService`; без него — `accessibility_unavailable`.
- `brightness` управляет программным затемнением лаунчера (15..100), а не системной
  подсветкой панели.
- `sleepTimer` с ненулевым значением недоступен, пока пользователь не включил службу
  специальных возможностей (та же, что для штатного таймера сна).
- Загрузка обоев проверяет содержимое и кодеки на устройстве; после `wallpaperFinish`
  меняется фон лаунчера (режим `CUSTOM_FILE`), что видно в настройках.
