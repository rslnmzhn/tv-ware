# TV Launcher

Android TV: `com.rslnmzhn.tvware.lrclib`, minSdk 31, targetSdk 35.

Этот fork собирается как параллельная версия `TV Launcher LRCLIB`: отдельный `applicationId`, своё имя и версия `-lrclib`, поэтому ставится рядом с оригинальным `com.tvware.launcher`, не заменяя его. Автообновление из upstream отключено (`SELF_UPDATE_ENABLED=false`).

## Тексты песен

- Если в настройках задан ключ Spicy Lyrics, используется Spicy Lyrics.
- Без ключа лаунчер сам ищет трек по метаданным активной MediaSession (название, исполнитель, альбом, длительность) в LRCLIB без API-ключей и показывает синхронный LRC в режиме `SYLLABLE` с прогрессивной заливкой слов/слогов. Enhanced LRC (`<mm:ss.xx>` перед словами/слогами) использует точные метки; обычные LRC-строки получают оценки внутристрочных слогов по длине, гласным, пунктуации и доступному интервалу с учётом пауз, последней строки и конца трека. Без LRC используется обычный текст (`STATIC`, без выдуманных времён). В панели текста отображается атрибуция LRCLIB.
- Результаты и отрицательные ответы кешируются в памяти, `Retry-After` при 429 соблюдается, ошибки сети/сервиса не ломают медиаэкран. Текст прошлого трека не показывается для нового.
- Синхронизированная версия принимается только при точном совпадении названия/исполнителя, длительности в пределах 3 с и валидном timed LRC. Если структурированный поиск вернул только plain, дополнительно проверяются широкий запрос `q` и signature-запрос `/api/get` с длительностью; неподходящие, live/remix и повреждённые synced-записи не вытесняют точный plain. Для plain без синхронизации внизу панели показывается отметка «Без синхронизации».
- Если MediaSession разрешает `ACTION_SEEK_TO`, в панели управления медиа есть кнопки перемотки на ±10 секунд.

## Подпись

Ключ и `keystore.properties` хранятся вне репозитория. Путь к внешнему файлу свойств передаётся через переменную окружения `TVWARE_KEYSTORE_PROPERTIES`; в `storeFile` указывается абсолютный путь к keystore. Без переменной используется игнорируемый git `keystore.properties` в корне `tv-launcher` (для обратной совместимости). Секреты и keystore нельзя коммитить.

## Сборка и тесты

Требуется JDK 21 и Android SDK (`ANDROID_HOME`). Из каталога `tv-launcher/`:

```sh
./gradlew --console=plain :app:testDebugUnitTest :app:checkReleaseAarMetadata :app:assembleRelease
```

На Windows используйте `.\gradlew.bat`.

Ожидаемый APK: `app/build/outputs/apk/release/app-release.apk`.
Без `keystore.properties` release подписывается отладочным ключом. Для последующих обновлений используйте постоянный ключ; обновление поверх APK с другой подписью не установится.

## Проверка по Wi-Fi

Выполнить с машины, которая видит приставку в локальной сети. Сначала включить беспроводную отладку и при необходимости выполнить `adb pair` с портом сопряжения. Для `TV` указать адрес и порт подключения, не порт сопряжения. Запускать из каталога `tv-launcher/` с готовым APK:

```sh
TV=192.168.1.50:5555; adb connect "$TV" && adb -s "$TV" install -r app/build/outputs/apk/release/app-release.apk && adb -s "$TV" shell cmd package set-home-activity --user current com.tvware.launcher/.MainActivity && adb -s "$TV" shell input keyevent KEYCODE_HOME
```

Перед сменой HOME запишите текущий компонент, чтобы восстановить его той же командой `set-home-activity`:

```sh
adb -s "$TV" shell cmd package resolve-activity --brief --user current -a android.intent.action.MAIN -c android.intent.category.HOME
```

Штатный лаунчер для пробной установки удалять не нужно (первоначальную настройку и отключение bloatware также можно выполнить через `tv-setup`). Для локальной проверки на эмуляторе есть скрипт `test-emu.ps1`.
