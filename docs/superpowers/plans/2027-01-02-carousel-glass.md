# Стеклянная карусель и качество обоев: план реализации (122)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Доработать панель MUTE: слева по центру высоты, пять иконок на стекле с локальным размытием своих обоев и имитацией поверх чужих приложений, один пункт «Качество обоев» с двумя шкалами, просмотр и выделение реальных сопряжённых Bluetooth-устройств через `←`/`→`, запрос runtime `BLUETOOTH_CONNECT` только по `OK` и открытие системных настроек по `OK` с доступом.

**Architecture:** Чистые функции карусели, подложки и Bluetooth-опций покрываются JUnit. `BrightnessSliderView` рисует пять слотов, скруглённое стекло и две шкалы; сервис центрирует окно по вертикали и передаёт источник своих обоев. Движок получает семь пунктов, внутренний фокус двух шкал и старые ключи как алиасы. Контроллер читает реальные `bondedDevices` только при выданном разрешении; `OK` либо запрашивает разрешение, либо открывает системные настройки, без прямого подключения.

**Tech Stack:** Kotlin, Android View/Canvas, AccessibilityService overlay, SharedPreferences/DataStore, JUnit 4.

**Spec:** `docs/superpowers/specs/2027-01-02-carousel-glass-design.md`

## Global Constraints

- Слева, строго центр высоты: `START or CENTER_VERTICAL`; пять иконок: активная 100 %, ±1 — 75 % и чёткие, ±2 — 50 % и слегка размыты; шестых слотов нет.
- Стекло имеет чёткую скруглённую границу; своих обоев касается только локальное размытие области под карточкой, чужие приложения получают имитацию без захвата экрана и cross-window blur.
- Пункты: `brightness`, `gain`, `sleep_timer`, `bluetooth`, `quality`, `video`, `svg`. «Качество обоев» содержит две независимые шкалы; `↑`/`↓` переключают их, затем соседние пункты; `←`/`→` меняют активную; `OK` закрывает.
- Хранилища и ключи значений не менять: `wallpaper_controls.resolution_index`, `background_blur_percent`. `last_panel_item`: `quality` — новый ключ, старые `resolution` и `blur` восстанавливают `quality` с соответствующим фокусом; неизвестный ключ — «Яркость»; автооткрытия и действий при возврате нет.
- Bluetooth: в панели показываются только реальные `bondedDevices`, `←`/`→` перемещают выделение; отдельного пункта «Настройки» нет. Без `BLUETOOTH_CONNECT` `OK` только запрашивает разрешение; с доступом `OK` только открывает системные настройки прежним путём (`ACTION_BLUETOOTH_SETTINGS`, fallback `ACTION_SETTINGS`), без передачи/автовыбора устройства и без прямого подключения. Разрешение не запрашивается при открытии, `←`/`→`, `Back` и таймауте.
- Без сканирования, сопряжения, hidden API, MediaProjection и захвата экрана. Остальное поведение 122 не меняется: таймер, +6 дБ, `OK` на `DOWN`, `Back`, 5 с, видео-слой, SVG, яркость/усиление.
- Коммиты — только после подтверждения пользователя; релизная сборка с номером больше предыдущего локального.

## Review Focus

1. Старый `last_panel_item=blur` после обновления открывает «Качество обоев» с фокусом на размытии, значения разрешения/размытия не сброшены — тест Task 3.
2. На «Качестве обоев» `↑`/`↓` не меняют значение и на границах уходят в соседний пункт ровно на один шаг, повтор не проскакивает — тест Task 3.
3. Без `BLUETOOTH_CONNECT` открытие панели и `←`/`→` не показывают диалог и не читают список; `OK` только запрашивает разрешение — тест Task 4.
4. С доступом `←`/`→` только выделяют реальное устройство, а `OK` открывает системные настройки без передачи устройства, автовыбора и какого-либо подключения; при отказе в разрешении список пуст и действий нет — тест Task 4.
5. Панель поверх чужого приложения и при отсутствии источника своих обоев не читает чужой экран и не падает, а рисует имитацию — тест Task 2.

---

### Task 1: Пять слотов, вертикальный центр и стекло

**Files:**
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/ControlPanelCarousel.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/ControlPanelIconRenderer.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/BrightnessSliderView.kt`
- Test: `tv-launcher/app/src/test/java/com/tvware/launcher/sleep/ControlPanelCarouselTest.kt`

**Interfaces:**
- Produces: `CAROUSEL_VISIBLE_RADIUS = 2`; `CarouselSlot(itemIndex, offset, scale, alpha, blur)`; `computeCarouselSlots(position, count)` возвращает не более пяти слотов на циклических расстояниях ≤ 2.
- Produces: `ControlPanelLayout(widthDp = 360, heightDp = 300, slotSpacingDp = 54, centerYdp = 150, glassCornerRadiusDp = 28, glassBorderDp = 1)`; `glassSlot(position, count)`; `controlPanelVerticalGravity()` = `CENTER_VERTICAL`.
- Produces: `controlPanelBlurRadiusDp(slotBlur)` — `0` для ±1, лёгкое размытие `1.5 dp` для ±2.

- [ ] **Step 1: Написать тесты слотов и границ**

В `ControlPanelCarouselTest` заменить ожидания трёх слотов на пять и добавить:

```kotlin
@Test fun restShowsFiveSharpAndLightlyBlurredIcons() {
    val slots = computeCarouselSlots(0f)
    assertEquals(listOf(-2f, -1f, 0f, 1f, 2f), slots.map { it.offset }.sorted())
    val byOffset = slots.associateBy { it.offset }
    assertEquals(1f, byOffset.getValue(0f).scale, 0.0001f)
    assertEquals(1f, byOffset.getValue(0f).alpha, 0.0001f)
    assertEquals(0f, byOffset.getValue(0f).blur, 0.0001f)
    for (offset in listOf(-1f, 1f)) {
        assertEquals(0.75f, byOffset.getValue(offset).scale, 0.0001f)
        assertEquals(0.75f, byOffset.getValue(offset).alpha, 0.0001f)
        assertEquals(0f, byOffset.getValue(offset).blur, 0.0001f)
    }
    for (offset in listOf(-2f, 2f)) {
        assertEquals(0.5f, byOffset.getValue(offset).scale, 0.0001f)
        assertEquals(0.5f, byOffset.getValue(offset).alpha, 0.0001f)
        assertEquals(1f, byOffset.getValue(offset).blur, 0.0001f)
    }
    assertTrue(computeCarouselSlots(0.5f).all { abs(it.offset) <= 2f })
}

@Test fun panelIsVerticallyCenteredAndHasRoundedGlassBounds() {
    assertEquals(Gravity.START or Gravity.CENTER_VERTICAL, controlPanelVerticalGravity())
    val layout = ControlPanelLayout()
    assertEquals(layout.heightDp / 2f, layout.centerYdp, 0f)
    assertEquals(layout.heightDp - layout.centerYdp, layout.centerYdp, 0f)
    assertEquals(1f, layout.glassBorderDp, 0f)
    assertEquals(28f, layout.glassCornerRadiusDp, 0f)
    assertEquals(1.5f, controlPanelBlurRadiusDp(1f), 0.0001f)
    assertEquals(0f, controlPanelBlurRadiusDp(0f), 0f)
}
```

- [ ] **Step 2: Запустить тесты и убедиться, что они падают**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.sleep.ControlPanelCarouselTest"`
Expected: FAIL — три слота, старые размеры и сильный blur.

- [ ] **Step 3: Реализовать пять слотов и стекло**

- `computeCarouselSlots`: циклическое расстояние ≤ 2; на целых offset `0/±1/±2` значения `scale=alpha=1/0.75/0.5`, `blur=0/0/1`; между ними плавная интерполяция. Убрать слоты за ±2 и прежний `CAROUSEL_MAX_VISIBLE_OFFSET`.
- `ControlPanelLayout`: 360×300 dp, центр 150 dp, шаг 54 dp, активная иконка 44 dp; добавить радиус 28 dp и контур 1 dp.
- `ControlPanelIconRenderer`: кешировать размытые bitmap только для слотов с `blur > 0` (радиус 1,5 dp, padding 8 dp); ±1 рисовать оригинальным чётким путём. `BrightnessSliderView`: рисовать пять иконок, стеклянную карточку через `drawRoundRect` с градиентом/имитацией и чётким контуром, затем контент; обрезать подложку по скруглённой маске.
- Вернуть `controlPanelVerticalGravity()` для сервиса из Task 5; тест смещения проверяет только левый x, вертикальный отступ больше не нужен.

- [ ] **Step 4: Запустить тесты**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.sleep.ControlPanelCarouselTest"`
Expected: PASS.

- [ ] **Step 5: Commit (после подтверждения)**

```bash
git add tv-launcher/app/src/main/java/com/tvware/launcher/sleep/ControlPanelCarousel.kt tv-launcher/app/src/main/java/com/tvware/launcher/sleep/ControlPanelIconRenderer.kt tv-launcher/app/src/main/java/com/tvware/launcher/sleep/BrightnessSliderView.kt tv-launcher/app/src/test/java/com/tvware/launcher/sleep/ControlPanelCarouselTest.kt
git commit -m "feat(tv-launcher): center five-icon glass carousel"
```

---

### Task 2: Подложка — локальный blur своих обоев или имитация

**Files:**
- Create: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/PanelBackdrop.kt`
- Test: `tv-launcher/app/src/test/java/com/tvware/launcher/sleep/PanelBackdropTest.kt`

**Interfaces:**
- Produces: `enum class PanelBackdropMode { LOCAL_WALLPAPER_BLUR, SIMULATED_FROSTED }`.
- Produces: `resolvePanelBackdropMode(ownLauncherForeground: Boolean, hasOwnWallpaperSource: Boolean): PanelBackdropMode`.
- Produces: `data class PanelBackdropFrame(val mode: PanelBackdropMode, val sourceToken: String?, val region: IntArray?)`; `PanelBackdropSource.obtain(mode, region): PanelBackdropFrame?`; `PanelBackdropRenderer.draw(canvas, bounds, frame, wallpaperCrop: (region) -> Bitmap?)`.
- Produces: `LOCAL_BACKDROP_BLUR_RADIUS_DP = 18f`, `GLASS_SCRIM_ARGB`.

- [ ] **Step 1: Написать тесты выбора и имитации**

```kotlin
@Test fun localBlurOnlyWhenOwnLauncherAndSourceAvailable() {
    assertEquals(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, resolvePanelBackdropMode(true, true))
    assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(true, false))
    assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(false, true))
    assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(false, false))
}

@Test fun fallbackNeverRequestsForeignScreenPixels() {
    var cropCalls = 0
    val mode = resolvePanelBackdropMode(false, true)
    assertEquals(PanelBackdropMode.SIMULATED_FROSTED, mode)
    assertNull(obtainLocalWallpaperCrop(mode) { cropCalls++; null })
    assertEquals(0, cropCalls)
}
```

Плюс тест `sourceToken` кеша: смена токена/области перерисовывает, те же значения повторно не читают источник.

- [ ] **Step 2: Запустить и убедиться, что тесты падают**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.sleep.PanelBackdropTest"`
Expected: FAIL — класса нет.

- [ ] **Step 3: Реализовать подложку**

- Режим — только `ownLauncherForeground && hasOwnWallpaperSource`. Источник своих обоев — текущий кадр/bitmap лаунчера (фото, видео, SVG) через существующий провайдер; взять область окна панели, размыть радиусом 18 dp и нарисовать под скруглённой маской. Не использовать скриншоты и чужие окна.
- Для `SIMULATED_FROSTED`: полупрозрачная тонированная заливка, мягкий верхний блик и статичный шум/сетка; без чтения экрана. Если локальный `wallpaperCrop` вернул `null` или источник недоступен, в тот же кадр отрисовать имитацию.
- Кешировать результат по `sourceToken` и области панели; обновлять при открытии панели и смене обоев, не в каждом кадре.

- [ ] **Step 4: Запустить тесты**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.sleep.PanelBackdropTest"`
Expected: PASS.

- [ ] **Step 5: Commit (после подтверждения)**

```bash
git add tv-launcher/app/src/main/java/com/tvware/launcher/sleep/PanelBackdrop.kt tv-launcher/app/src/test/java/com/tvware/launcher/sleep/PanelBackdropTest.kt
git commit -m "feat(tv-launcher): add local wallpaper blur and frosted fallback"
```

---

### Task 3: «Качество обоев», две шкалы и старые ключи

**Files:**
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessGesture.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/data/PanelRuntime.kt`
- Test: `tv-launcher/app/src/test/java/com/tvware/launcher/data/BrightnessGestureTest.kt`

**Interfaces:**
- Produces: `ControlPanelItem` из семи пунктов: `QUALITY("quality", "Качество обоев")` вместо `RESOLUTION`/`BLUR`; `enum class QualityScale { RESOLUTION, BLUR }`.
- Produces: `controlPanelItemForKey(key, qualityScale)`; `qualityScaleForLegacyKey(key): QualityScale?` (`resolution`→`RESOLUTION`, `blur`→`BLUR`); `restoredPanelItem(lastKey)` и `restoredQualityScale(lastKey, savedScale)`.
- Produces: `data class QualityPanelUi(val resolutionLabel: String, val resolutionProgress: Float, val blurLabel: String, val blurProgress: Float, val focused: QualityScale)`; поле `quality: QualityPanelUi?` в UI-состоянии, `panelProgress`/`panelTitle` для quality не используется.
- Produces в движке: `qualityScale: QualityScale`, фокус сбрасывается в `RESOLUTION` при входе; `onKeyDown(UP/DOWN)` переключает шкалы и выходит к соседям только с края; `LEFT/RIGHT` меняет только активную шкалу.

- [ ] **Step 1: Обновить и дописать тесты движка**

- Заменить ожидания 8 пунктов на 7 в порядке `brightness, gain, sleep_timer, bluetooth, quality, video, svg`; поправить старые тесты, где `RESOLUTION`/`BLUR` были отдельными пунктами.
- Добавить:

```kotlin
@Test fun qualityTwoScalesAreIndependentAndBoundaryUpDownLeavesItem() {
    val blur = FakeBlur(30)
    val wallpaper = FakeWallpaper(resolutionIndex = 1)
    val engine = BrightnessGestureEngine(
        blur = blur,
        wallpaper = wallpaper,
        initialPanelItem = ControlPanelItem.QUALITY,
    )
    openWithMute(engine, 1_000_000L)
    var at = 1_000_000L + longPress + 200
    assertEquals(QualityScale.RESOLUTION, engine.toUi().quality!!.focused)
    press(engine, right, at); at += 100
    assertEquals(2, wallpaper.index("resolution")) // 2 -> 4
    assertEquals(30, blur.get())                    // размытие не тронуто
    press(engine, KEYCODE_DPAD_DOWN, at); at += 100
    assertEquals(QualityScale.BLUR, engine.toUi().quality!!.focused)
    press(engine, right, at); at += 100
    assertEquals(31, blur.get())
    assertEquals(2, wallpaper.index("resolution")) // разрешение не тронуто
    press(engine, KEYCODE_DPAD_DOWN, at); at += 100
    assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
    press(engine, KEYCODE_DPAD_UP, at); at += 100
    assertEquals(ControlPanelItem.QUALITY, engine.panelItem)
    assertEquals(QualityScale.RESOLUTION, engine.toUi().quality!!.focused)
    press(engine, KEYCODE_DPAD_UP, at); at += 100
    assertEquals(ControlPanelItem.BLUETOOTH, engine.panelItem)
}

@Test fun legacyLastKeysRestoreQualityWithMatchingScaleAndValues() {
    assertEquals(ControlPanelItem.QUALITY, controlPanelItemForKey("resolution"))
    assertEquals(ControlPanelItem.QUALITY, controlPanelItemForKey("blur"))
    assertEquals(QualityScale.RESOLUTION, restoredQualityScale("resolution", null))
    assertEquals(QualityScale.BLUR, restoredQualityScale("blur", null))
    val legacyBlur = BrightnessGestureEngine(
        blur = FakeBlur(64),
        wallpaper = FakeWallpaper(resolutionIndex = 2),
        initialPanelItem = ControlPanelItem.QUALITY,
        initialQualityScale = QualityScale.BLUR,
    )
    assertFalse(legacyBlur.sliderVisible)
    openWithMute(legacyBlur, 2_000_000L)
    assertEquals(QualityScale.BLUR, legacyBlur.toUi().quality!!.focused)
    assertEquals("64%", legacyBlur.toUi().quality!!.blurLabel)
    assertEquals(2f / 3f, legacyBlur.toUi().quality!!.resolutionProgress, 0.001f)
}
```

- [ ] **Step 2: Запустить и убедиться, что тесты падают**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.data.BrightnessGestureTest"`
Expected: FAIL — старые пункты и сигнатуры.

- [ ] **Step 3: Реализовать модель и навигацию**

- В `ControlPanelItem` оставить семь пунктов; `controlPanelItemForKey` понимает `quality` и алиасы `resolution`/`blur`; `last_panel_item` пишется как `quality`, отдельный фокус не сохранять, старый ключ задаёт начальный фокус.
- В движке: `qualityScale`; вход в quality ставит `RESOLUTION`; `↑` на `RESOLUTION` уходит к предыдущему пункту, `↓` на `BLUR` — к следующему, внутри качество `↑`/`↓` только меняют фокус; аппаратный повтор не переключает дважды (как у пунктов). `←`/`→` вызывают только источник активной шкалы: `WallpaperSelectionSource` для разрешения, `BlurControlSource` для размытия, с прежними шагами/повтором/ускорением. Прогресс: разрешение — индекс/(4−1), размытие — процент/100. Значения читаются из существующих источников, не дублируются.
- `OK`/`Enter` по-прежнему закрывает на `DOWN` без действий; `Back`, таймаут и закрытие не меняют значения.

- [ ] **Step 4: Запустить тесты движка**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.data.BrightnessGestureTest"`
Expected: PASS.

- [ ] **Step 5: Commit (после подтверждения)**

```bash
git add tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessGesture.kt tv-launcher/app/src/main/java/com/tvware/launcher/data/PanelRuntime.kt tv-launcher/app/src/test/java/com/tvware/launcher/data/BrightnessGestureTest.kt
git commit -m "feat(tv-launcher): merge wallpaper resolution and blur into quality item"
```

---

### Task 4: Сопряжённые Bluetooth-устройства, разрешение и системные настройки по OK

**Files:**
- Create: `tv-launcher/app/src/main/java/com/tvware/launcher/data/BluetoothPanel.kt`
- Create: `tv-launcher/app/src/main/java/com/tvware/launcher/BluetoothPermissionActivity.kt`
- Modify: `tv-launcher/app/src/main/AndroidManifest.xml`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessGesture.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessMuteController.kt`
- Test: `tv-launcher/app/src/test/java/com/tvware/launcher/data/BluetoothPanelTest.kt`

**Interfaces:**
- Produces: `data class BluetoothDeviceOption(val address: String, val label: String)`; `fun bluetoothPanelDevices(permissionGranted: Boolean, bonded: List<BluetoothDeviceOption>): List<BluetoothDeviceOption>` (без разрешения всегда пусто); `enum class BluetoothPanelAction { REQUEST_PERMISSION, OPEN_SETTINGS }`; `fun bluetoothPanelOkAction(permissionGranted: Boolean): BluetoothPanelAction` (`REQUEST_PERMISSION` без доступа, `OPEN_SETTINGS` с доступом).
- Produces: `interface BluetoothPanelSource { fun hasPermission(): Boolean; fun bondedDevices(): List<BluetoothDeviceOption>; fun requestPermission(); fun openSystemSettings(): Boolean }`; `openSystemSettings()` использует существующий `launchBluetoothSettings()`/`launchFirstSystemSettingsHandler` с `ACTION_BLUETOOTH_SETTINGS` и fallback `ACTION_SETTINGS`, без параметра устройства.
- Produces: `BluetoothPermissionActivity` — прозрачная Activity только для системного запроса `BLUETOOTH_CONNECT`; результат только обновляет доступность списка. В манифест добавляется только `android.permission.BLUETOOTH_CONNECT`.
- Produces в движке: `BluetoothPanelSource` для списка/выделения; без доступа значение «Нет доступа», подсказка «OK — разрешить доступ»; с доступом значение — выделенное устройство (или «Нет сопряжённых»), подсказка «OK — открыть настройки Bluetooth»; `progress = null`, шкалы нет. Отдельного пункта «Настройки» в опциях нет.

- [ ] **Step 1: Написать тесты Bluetooth-модели и действий**

```kotlin
@Test fun noPermissionHidesDevicesAndOkOnlyRequestsPermission() {
    val bonded = listOf(device("AA", "Наушники"))
    assertTrue(bluetoothPanelDevices(permissionGranted = false, bonded = bonded).isEmpty())
    assertEquals(BluetoothPanelAction.REQUEST_PERMISSION, bluetoothPanelOkAction(false))
}

@Test fun grantedShowsOnlyRealBondedDevicesWithoutSyntheticSettings() {
    val bonded = listOf(device("AA", "Наушники"), device("BB", ""))
    val shown = bluetoothPanelDevices(permissionGranted = true, bonded = bonded)
    assertEquals(listOf("Наушники", "BB"), shown.map { it.label })
    assertTrue(shown.none { it.label == "Настройки" })
    assertEquals(BluetoothPanelAction.OPEN_SETTINGS, bluetoothPanelOkAction(true))
}

@Test fun withAccessOkOpensSystemSettingsOnlyAndNeverPassesDevice() {
    val calls = mutableListOf<String>()
    val actions = FakeBluetoothPanel(
        permission = true,
        onRequest = { calls += "request" },
        onOpenSettings = { calls += "settings" },
    )
    actions.selectNext(); actions.selectPrevious()
    assertTrue(calls.isEmpty())
    assertTrue(actions.openSystemSettings())
    assertEquals(listOf("settings"), calls)
}

@Test fun openingAndNavigatingBluetoothNeverRequestsOrOpensSettings() {
    val calls = mutableListOf<String>()
    val engine = BrightnessGestureEngine(bluetooth = FakeBluetoothPanel(calls = calls))
    openWithMute(engine, 3_000_000L)
    var at = 3_000_000L + longPress + 200
    repeat(4) { press(engine, KEYCODE_DPAD_DOWN, at); at += 100 }
    assertEquals(ControlPanelItem.BLUETOOTH, engine.panelItem)
    press(engine, right, at); at += 100
    press(engine, left, at); at += 100
    press(engine, back, at); at += 100
    assertTrue(calls.isEmpty())
}
```

- [ ] **Step 2: Запустить и убедиться, что тесты падают**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.data.BluetoothPanelTest"`
Expected: FAIL — классов нет.

- [ ] **Step 3: Реализовать список, выделение, разрешение и настройки**

- `BluetoothPanel.kt`: чистые функции выше. Без разрешения `bondedDevices` не вызывается, список пуст. С разрешением — только реальные устройства (имя или адрес), без отдельного пункта «Настройки». `←`/`→` циклически перемещают выделение по списку и больше ничего не делают.
- `BrightnessMuteController`: `BluetoothPanelSource.bondedDevices()` читает `BluetoothManager.adapter.bondedDevices` только при `checkSelfPermission(BLUETOOTH_CONNECT) == GRANTED`. `requestPermission()` запускает `BluetoothPermissionActivity`; после результата список просто становится доступен или остаётся пустым. `openSystemSettings()` вызывает существующий `launchBluetoothSettings()` с прежним fallback и не передаёт выбранное устройство. Никаких вызовов подключения нет.
- В движке `OK` на Bluetooth: без доступа вызывает `requestPermission()`, с доступом — `openSystemSettings()`, ровно один раз, затем закрытие на `DOWN`; хвостовой `UP` поглощается. `Back`/таймаут/открытие/`←`/`→` действий не вызывают. С доступом `OK` открывает общие системные настройки, не выбирая устройство автоматически.
- Манифест: `BLUETOOTH_CONNECT` и `BluetoothPermissionActivity` с прозрачной темой, `exported=false`; без `BLUETOOTH_SCAN` и без запроса местоположения.

- [ ] **Step 4: Запустить тесты Bluetooth и движка**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.tvware.launcher.data.BluetoothPanelTest" --tests "com.tvware.launcher.data.BrightnessGestureTest"`
Expected: PASS.

- [ ] **Step 5: Commit (после подтверждения)**

```bash
git add tv-launcher/app/src/main/java/com/tvware/launcher/data/BluetoothPanel.kt tv-launcher/app/src/main/java/com/tvware/launcher/BluetoothPermissionActivity.kt tv-launcher/app/src/main/AndroidManifest.xml tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessGesture.kt tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessMuteController.kt tv-launcher/app/src/test/java/com/tvware/launcher/data/BluetoothPanelTest.kt
git commit -m "feat(tv-launcher): show paired Bluetooth devices and open settings via OK"
```

---

### Task 5: Связать UI, сервис, тексты и проверить 122 целиком

**Files:**
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/BrightnessSliderView.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/sleep/SleepTimerAccessibilityService.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessMuteController.kt`
- Modify: `tv-launcher/app/src/main/java/com/tvware/launcher/ui/screens/SettingsScreen.kt`
- Modify: `tv-launcher/app/src/main/res/values/strings.xml`
- Modify: `tv-launcher/README.md`

**Interfaces:**
- Consumes: Task 1 `ControlPanelLayout`, `controlPanelVerticalGravity`, пять слотов; Task 2 `PanelBackdropSource`/`resolvePanelBackdropMode`; Task 3 `QualityPanelUi`, `restoredPanelItem`/`restoredQualityScale`; Task 4 `BluetoothPanelSource`, опции/действия.
- Produces: `BrightnessSliderView.setPanel(...)` принимает `quality: QualityPanelUi?` и `backdrop: PanelBackdropFrame?`; рисует две шкалы, активную ярче, и стеклянную границу поверх подложки.

- [ ] **Step 1: Подключить рендер и сервис**

- `BrightnessSliderView`: при `quality != null` рисовать обе шкалы одновременно, подписывать «Разрешение» и «Размытие», выделять `focused`; прежние одиночные шкалы и Bluetooth без шкалы сохранить. Подложку брать из `PanelBackdropRenderer` под скруглённой маской.
- `SleepTimerAccessibilityService`: окно `START or CENTER_VERTICAL`, левый отступ прежний; определять владельца переднего плана по событиям доступности; для своего лаунчера передавать доступный источник текущих обоев и область панели, иначе `null`/имитацию; при открытии/смене обоев обновлять `sourceToken`; при удалении панели освобождать bitmap/кеш.
- `BrightnessMuteController`: восстановление `last_panel_item` через `restoredPanelItem`, старые `resolution`/`blur` — в `quality` с фокусом; запись нового пункта как `quality`; для quality передавать оба значения из существующих `WallpaperControls` и `LauncherPreferences`; Bluetooth-опции получать из `BluetoothPanelSource`, обновлять после результата разрешения; `OK` на качестве закрывает без изменений.

- [ ] **Step 2: Обновить тексты и README**

В `SettingsScreen`, `strings.xml` и `README.md` описать: слева по центру высоты, пять иконок, стекло и имитация поверх чужих приложений, «Качество обоев» с двумя шкалами и навигацией, старые значения/ключи сохраняются, Bluetooth показывает реальные сопряжённые устройства и выделяет их через `←`/`→`, без доступа `OK` запрашивает `BLUETOOTH_CONNECT`, с доступом `OK` только открывает системные настройки с прежним fallback, без автовыбора и прямого подключения. Остальные тексты 122 не менять.

- [ ] **Step 3: Полные тесты и release-сборка**

Run: `cd tv-launcher; .\gradlew.bat --console=plain :app:testDebugUnitTest :app:assembleRelease -PlauncherBuildNumber=<N>`
Expected: BUILD SUCCESSFUL; `<N>` больше предыдущего локального; `version.txt` обновлён Gradle.

- [ ] **Step 4: Проверить на ТВ (без аудиопроверок)**

- панель слева строго по центру высоты; ровно пять иконок: активная, ±1 чёткие 75 %, ±2 слегка размыты 50 %; скруглённая чёткая граница стекла; на своих обоях область под стеклом реально размыта, поверх приложения — имитация без артефактов;
- «Качество обоев»: обе шкалы, `↑`/`↓` между шкалами и затем к соседям без проскока, `←`/`→` меняют только активную, значения сохраняются после перезапуска, `OK` закрывает;
- старый `last_panel_item` (`resolution` и `blur`) после обновления открывает «Качество обоев» с нужным фокусом и прежними значениями; остальные пункты и таймер восстанавливаются как в 122;
- Bluetooth: без разрешения панель и `←`/`→` не показывают диалог и список пуст, `OK` запрашивает `BLUETOOTH_CONNECT`; после выдачи видны реальные сопряжённые устройства, `←`/`→` только выделяют их, `OK` открывает системные настройки прежним путём с fallback, без автовыбора устройства и без прямого подключения; при отказе список пуст и действий нет;
- регрессии 122: таймер и черновик, +6 дБ, `OK` на `DOWN`, `Back`/5 с, видео-слой, SVG, яркость и усиление работают как раньше.

- [ ] **Step 5: Commit (после подтверждения)**

```bash
git add tv-launcher/app/src/main/java/com/tvware/launcher/sleep/BrightnessSliderView.kt tv-launcher/app/src/main/java/com/tvware/launcher/sleep/SleepTimerAccessibilityService.kt tv-launcher/app/src/main/java/com/tvware/launcher/data/BrightnessMuteController.kt tv-launcher/app/src/main/java/com/tvware/launcher/ui/screens/SettingsScreen.kt tv-launcher/app/src/main/res/values/strings.xml tv-launcher/README.md tv-launcher/version.txt docs/superpowers/specs/2027-01-02-carousel-glass-design.md docs/superpowers/plans/2027-01-02-carousel-glass.md
git commit -m "docs(tv-launcher): document and wire carousel glass refinement"
```
