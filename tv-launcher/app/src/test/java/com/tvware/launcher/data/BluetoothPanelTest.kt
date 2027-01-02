package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothPanelTest {
    private val left = KEYCODE_DPAD_LEFT
    private val right = KEYCODE_DPAD_RIGHT
    private val center = KEYCODE_DPAD_CENTER
    private val down = KEYCODE_DPAD_DOWN
    private val up = KEYCODE_DPAD_UP
    private val back = KEYCODE_BACK
    private val longPress = MUTE_LONG_PRESS_MS

    private fun device(address: String, label: String) = BluetoothDeviceOption(address, label)

    private fun openWithMute(engine: BrightnessGestureEngine, downAt: Long) {
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(KEYCODE_VOLUME_MUTE, downAt, 0))
        assertTrue(engine.onMuteLongPress(downAt + longPress))
        assertTrue(engine.sliderVisible)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(KEYCODE_VOLUME_MUTE, downAt + longPress + 100))
        assertTrue(engine.sliderVisible)
    }

    private fun pressDown(engine: BrightnessGestureEngine, keyCode: Int, at: Long) {
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(keyCode, at, 0))
    }

    private fun press(engine: BrightnessGestureEngine, keyCode: Int, at: Long) {
        pressDown(engine, keyCode, at)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(keyCode, at + 30))
    }

    private class FakeBluetoothPanel(
        var permission: Boolean = false,
        var permissionBlocked: Boolean = false,
        var adapterEnabled: Boolean = true,
        var bonded: List<BluetoothDeviceOption> = emptyList(),
        private val calls: MutableList<String> = mutableListOf(),
        private val onRequest: () -> Unit = {},
        private val onOpenSettings: () -> Boolean = { true },
    ) : BluetoothPanelSource {
        var bondedReads: Int = 0

        override fun hasPermission(): Boolean = permission
        override fun isPermissionBlocked(): Boolean = permissionBlocked && !permission
        override fun isAdapterEnabled(): Boolean = adapterEnabled
        override fun bondedDevices(): List<BluetoothDeviceOption> {
            bondedReads++
            return bonded
        }
        override fun requestPermission() {
            calls += "request"
            onRequest()
        }
        override fun openSystemSettings(): Boolean {
            calls += "settings"
            return onOpenSettings()
        }
    }

    @Test
    fun noPermissionHidesDevicesAndOkOnlyRequestsPermission() {
        val bonded = listOf(device("AA", "Наушники"))
        assertTrue(bluetoothPanelDevices(permissionGranted = false, bonded = bonded).isEmpty())
        assertEquals(BluetoothPanelAction.REQUEST_PERMISSION, bluetoothPanelOkAction(false))
    }

    @Test
    fun grantedShowsOnlyRealBondedDevicesWithoutSyntheticSettings() {
        val bonded = listOf(device("AA", "Наушники"), device("BB", ""))
        val shown = bluetoothPanelDevices(permissionGranted = true, bonded = bonded)
        assertEquals(listOf("Наушники", "BB"), shown.map { it.label })
        assertTrue(shown.none { it.label == "Настройки" })
        assertEquals(BluetoothPanelAction.OPEN_SETTINGS, bluetoothPanelOkAction(true))
    }

    @Test
    fun grantedSortsByAddressDeduplicatesAndKeepsDuplicateNames() {
        val bonded = listOf(
            device("CC", "Наушники"),
            device("AA", "Наушники"),
            device("BB", " "),
            device("AA", "Дубль"),
            device("DD", "Очень длинное имя устройства для проверки счётчика"),
        )
        val shown = bluetoothPanelDevices(permissionGranted = true, bonded = bonded)
        assertEquals(listOf("AA", "BB", "CC", "DD"), shown.map { it.address })
        assertEquals(listOf("Наушники", "BB", "Наушники", "Очень длинное имя устройства для проверки счётчика"), shown.map { it.label })
    }

    @Test
    fun withAccessOkOpensSystemSettingsOnlyAndNeverPassesDevice() {
        val calls = mutableListOf<String>()
        val fake = FakeBluetoothPanel(
            permission = true,
            bonded = listOf(device("AA", "Наушники"), device("BB", "Колонка")),
            calls = calls,
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        val t = 3_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        press(engine, right, at); at += 100
        press(engine, left, at); at += 100
        assertTrue(calls.isEmpty())

        press(engine, center, at)
        assertFalse(engine.sliderVisible)
        assertEquals(listOf("settings"), calls)
    }

    @Test
    fun openingAndNavigatingBluetoothNeverRequestsOrOpensSettings() {
        val calls = mutableListOf<String>()
        val engine = BrightnessGestureEngine(bluetooth = FakeBluetoothPanel(calls = calls))
        openWithMute(engine, 3_000_000L)
        var at = 3_000_000L + longPress + 200
        repeat(3) { press(engine, down, at); at += 100 } // BRIGHTNESS -> GAIN -> SLEEP_TIMER -> BLUETOOTH
        assertEquals(ControlPanelItem.BLUETOOTH, engine.panelItem)
        press(engine, right, at); at += 100
        press(engine, left, at); at += 100
        press(engine, back, at); at += 100
        assertTrue(calls.isEmpty())
    }

    @Test
    fun noAccessShowsNeutralStateAndOkRequestsPermissionOnceOnFreshDown() {
        val calls = mutableListOf<String>()
        val fake = FakeBluetoothPanel(
            permission = false,
            bonded = listOf(device("AA", "Наушники")),
            calls = calls,
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        val t = 3_100_000L
        openWithMute(engine, t)
        val ui = engine.toUi()
        assertEquals("Bluetooth", ui.panelTitle)
        assertEquals("Нет доступа", ui.panelValue)
        assertEquals("OK — разрешить доступ", ui.panelHint)
        assertNull(ui.panelProgress)
        assertEquals(0, fake.bondedReads)

        val at = t + longPress + 200
        pressDown(engine, center, at)
        assertFalse(engine.sliderVisible)
        assertEquals(listOf("request"), calls)
        // Tail UP and repeat DOWN are consumed without a second request.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(center, at + 10, 1))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(center, at + 40))
        assertEquals(listOf("request"), calls)
    }

    @Test
    fun backAndIdleTimeoutNeverRequestPermissionOrOpenSettings() {
        val calls = mutableListOf<String>()
        val fake = FakeBluetoothPanel(calls = calls)
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        val t = 3_200_000L
        openWithMute(engine, t)
        press(engine, back, t + longPress + 200)
        assertFalse(engine.sliderVisible)
        assertTrue(calls.isEmpty())

        openWithMute(engine, t + longPress + 1_000)
        assertTrue(engine.onSliderIdleTimeout(engine.sliderIdleAtMs))
        assertFalse(engine.sliderVisible)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun neutralStatesCoverAdapterOffEmptyListAndRevokedPermission() {
        val calls = mutableListOf<String>()
        val fake = FakeBluetoothPanel(
            permission = true,
            adapterEnabled = false,
            bonded = listOf(device("AA", "Наушники")),
            calls = calls,
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        var t = 3_300_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        assertEquals("Bluetooth выключен", engine.toUi().panelValue)
        assertEquals("OK — открыть настройки Bluetooth", engine.toUi().panelHint)
        assertEquals(0, fake.bondedReads)
        assertNull(engine.toUi().panelProgress)
        press(engine, center, at)
        assertEquals(listOf("settings"), calls)
        assertFalse(engine.sliderVisible)

        calls.clear()
        fake.adapterEnabled = true
        fake.bonded = emptyList()
        t += 1_000_000L
        openWithMute(engine, t)
        at = t + longPress + 200
        assertEquals("Нет сопряжённых", engine.toUi().panelValue)
        assertEquals("OK — открыть настройки Bluetooth", engine.toUi().panelHint)
        press(engine, back, at)
        assertTrue(calls.isEmpty())

        fake.bonded = listOf(device("AA", "Наушники"))
        t += 1_000_000L
        openWithMute(engine, t)
        at = t + longPress + 200
        assertTrue(engine.toUi().panelValue.contains("Наушники"))
        // Revoked while the panel is open: OK must only request permission again.
        fake.permission = false
        press(engine, center, at)
        assertEquals(listOf("request"), calls)
        assertFalse(engine.sliderVisible)
    }

    @Test
    fun counterShowsPositionTotalAndSurvivesLongAndDuplicateNames() {
        val fake = FakeBluetoothPanel(
            permission = true,
            bonded = listOf(
                device("CC", "Очень длинное имя устройства для проверки счётчика"),
                device("BB", "Наушники"),
                device("AA", "Наушники"),
            ),
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        val t = 3_400_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        var value = engine.toUi().panelValue
        assertTrue(value, value.startsWith("1 / 3"))
        assertEquals("1 / 3 · Наушники", value)
        press(engine, right, at); at += 100
        value = engine.toUi().panelValue
        assertEquals("2 / 3 · Наушники", value)
        press(engine, right, at); at += 100
        value = engine.toUi().panelValue
        assertTrue(value, value.startsWith("3 / 3 · "))
        press(engine, right, at); at += 100
        assertEquals("1 / 3 · Наушники", engine.toUi().panelValue)
        press(engine, left, at); at += 100
        assertTrue(engine.toUi().panelValue.startsWith("3 / 3 · "))
        assertNull(engine.toUi().panelProgress)
    }

    @Test
    fun selectionStaysOnSameAddressAcrossReopenAndListRefresh() {
        val fake = FakeBluetoothPanel(
            permission = true,
            bonded = listOf(device("AA", "Наушники"), device("BB", "Колонка")),
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        var t = 3_500_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        press(engine, right, at); at += 100
        assertTrue(engine.toUi().panelValue.startsWith("2 / 2"))
        assertTrue(engine.toUi().panelValue.contains("Колонка"))
        press(engine, back, at); at += 100

        // A new device with an earlier address is added; selection follows BB by address.
        fake.bonded = listOf(device("AA", "Наушники"), device("BB", "Колонка"), device("00", "Саундбар"))
        t += 1_000_000L
        openWithMute(engine, t)
        at = t + longPress + 200
        val value = engine.toUi().panelValue
        assertTrue(value, value.startsWith("3 / 3"))
        assertTrue(value, value.contains("Колонка"))
    }

    @Test
    fun listRefreshesOnlyOnEntryOrReopenNotEveryKeyEvent() {
        val fake = FakeBluetoothPanel(
            permission = true,
            bonded = listOf(device("AA", "Наушники"), device("BB", "Колонка")),
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        var t = 3_600_000L
        openWithMute(engine, t)
        assertEquals(1, fake.bondedReads)
        var at = t + longPress + 200
        press(engine, right, at); at += 100
        press(engine, left, at); at += 100
        press(engine, down, at); at += 100 // leaves Bluetooth for quality
        assertEquals(ControlPanelItem.QUALITY, engine.panelItem)
        assertEquals(1, fake.bondedReads)
        press(engine, up, at); at += 100 // returns to Bluetooth
        assertEquals(ControlPanelItem.BLUETOOTH, engine.panelItem)
        assertEquals(2, fake.bondedReads)
        press(engine, back, at); at += 100
        assertEquals(2, fake.bondedReads)

        t += 1_000_000L
        openWithMute(engine, t)
        assertEquals(3, fake.bondedReads)
        at = t + longPress + 200
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(center, at, 0))
        assertEquals(3, fake.bondedReads)
    }

    @Test
    fun failedSystemSettingsLaunchShowsShortStatusWithoutConnecting() {
        val fake = FakeBluetoothPanel(
            permission = true,
            bonded = listOf(device("AA", "Наушники")),
            onOpenSettings = { false },
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        val t = 3_700_000L
        openWithMute(engine, t)
        press(engine, center, t + longPress + 200)
        assertFalse(engine.sliderVisible)
        assertEquals(BLUETOOTH_OPEN_FAILED_HINT, engine.toUi().statusMessage)
    }

    @Test
    fun emptyEngineDefaultsToNoAccessNeutralState() {
        val engine = BrightnessGestureEngine(initialPanelItem = ControlPanelItem.BLUETOOTH)
        openWithMute(engine, 3_800_000L)
        assertEquals("Нет доступа", engine.toUi().panelValue)
        assertEquals("OK — разрешить доступ", engine.toUi().panelHint)
        assertNull(engine.toUi().panelProgress)
        val at = 3_800_000L + longPress + 200
        press(engine, right, at)
        press(engine, left, at)
        press(engine, back, at)
        assertFalse(engine.sliderVisible)
    }

    @Test
    fun blockedPermissionShowsAppSettingsInstructionAndOkNeverRepeatsRequestInLoop() {
        val calls = mutableListOf<String>()
        val fake = FakeBluetoothPanel(
            permission = false,
            permissionBlocked = true,
            bonded = listOf(device("AA", "Наушники")),
            calls = calls,
        )
        val engine = BrightnessGestureEngine(
            initialPanelItem = ControlPanelItem.BLUETOOTH,
            bluetooth = fake,
        )
        var t = 3_900_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        assertEquals("Нет доступа", engine.toUi().panelValue)
        assertEquals(BLUETOOTH_PERMISSION_BLOCKED_HINT, engine.toUi().panelHint)
        assertTrue(engine.toUi().panelHint!!.contains("настройках приложения"))
        assertNull(engine.toUi().panelProgress)

        // Explicit OK while blocked must not launch another permission request or open settings.
        press(engine, center, at)
        assertFalse(engine.sliderVisible)
        assertTrue(calls.isEmpty())
        fake.permissionBlocked = false
        t += 1_000_000L
        openWithMute(engine, t)
        assertEquals(BLUETOOTH_NO_ACCESS_HINT, engine.toUi().panelHint)
        press(engine, back, t + longPress + 200)
        assertTrue(calls.isEmpty())
        fake.permissionBlocked = true
        t += 1_000_000L
        openWithMute(engine, t)
        at = t + longPress + 200
        assertEquals(BLUETOOTH_PERMISSION_BLOCKED_HINT, engine.toUi().panelHint)
        press(engine, center, at)
        assertTrue(calls.isEmpty())
        assertFalse(engine.sliderVisible)

        // Once the user enables permission in system settings, the next open shows devices.
        fake.permission = true
        t += 1_000_000L
        openWithMute(engine, t)
        at = t + longPress + 200
        assertEquals(BLUETOOTH_OPEN_HINT, engine.toUi().panelHint)
        assertTrue(engine.toUi().panelValue.contains("Наушники"))
        press(engine, center, at)
        assertEquals(listOf("settings"), calls)
    }

    @Test
    fun permissionOutcomeChecksRationaleOnlyAfterActualDenial() {
        var rationaleCalls = 0
        assertEquals(
            BluetoothPermissionOutcome.GRANTED,
            resolveBluetoothPermissionOutcome(
                granted = true,
                hasPermission = false,
                canShowRationale = { rationaleCalls++; false },
            ),
        )
        assertEquals(
            BluetoothPermissionOutcome.GRANTED,
            resolveBluetoothPermissionOutcome(
                granted = false,
                hasPermission = true,
                canShowRationale = { rationaleCalls++; false },
            ),
        )
        assertEquals(0, rationaleCalls)
        assertEquals(
            BluetoothPermissionOutcome.DENIED,
            resolveBluetoothPermissionOutcome(
                granted = false,
                hasPermission = false,
                canShowRationale = { rationaleCalls++; true },
            ),
        )
        assertEquals(1, rationaleCalls)
        assertEquals(
            BluetoothPermissionOutcome.BLOCKED,
            resolveBluetoothPermissionOutcome(
                granted = false,
                hasPermission = false,
                canShowRationale = { rationaleCalls++; false },
            ),
        )
        assertEquals(2, rationaleCalls)
    }

    @Test
    fun permissionLifecycleKeepsWaitingAcrossRecreationAndDeliversResultOnce() {
        val outcomes = mutableListOf<BluetoothPermissionOutcome>()
        BluetoothPermissionResult.setListener { outcomes += it }
        val first = BluetoothPermissionLifecycle()
        assertEquals(
            BluetoothPermissionCreate.REQUEST,
            first.onCreated(recreated = false, savedDelivered = false, alreadyGranted = false),
        )
        assertTrue(first.requested)

        val recreated = BluetoothPermissionLifecycle()
        assertEquals(
            BluetoothPermissionCreate.WAIT,
            recreated.onCreated(recreated = true, savedDelivered = false, alreadyGranted = false),
        )
        // Configuration recreation must keep waiting and keep the controller listener alive.
        assertNull(recreated.onDestroyed(recreated = true))
        assertEquals(BluetoothPermissionOutcome.BLOCKED, recreated.onPermissionResult(BluetoothPermissionOutcome.BLOCKED))
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.BLOCKED)
        assertEquals(listOf(BluetoothPermissionOutcome.BLOCKED), outcomes)

        // Duplicate callback or late bridge delivery must not double-deliver.
        assertNull(recreated.onPermissionResult(BluetoothPermissionOutcome.GRANTED))
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.GRANTED)
        assertEquals(listOf(BluetoothPermissionOutcome.BLOCKED), outcomes)

        val alreadyFinished = BluetoothPermissionLifecycle()
        assertEquals(
            BluetoothPermissionCreate.FINISH,
            alreadyFinished.onCreated(recreated = true, savedDelivered = true, alreadyGranted = true),
        )
        assertNull(alreadyFinished.onResume(alreadyGranted = true))
        assertNull(alreadyFinished.onDestroyed(recreated = false))
    }

    @Test
    fun permissionLifecycleDestroyReleasesListenerResumeRecoversAndLaunchFailureEnds() {
        val outcomes = mutableListOf<BluetoothPermissionOutcome>()
        BluetoothPermissionResult.setListener { outcomes += it }
        val destroyed = BluetoothPermissionLifecycle()
        assertEquals(
            BluetoothPermissionCreate.REQUEST,
            destroyed.onCreated(recreated = false, savedDelivered = false, alreadyGranted = false),
        )
        assertEquals(
            BluetoothPermissionOutcome.DENIED,
            destroyed.onDestroyed(recreated = false),
        )
        // Activity delivers this non-null destroy result, which clears the listener.
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.DENIED)
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.GRANTED)
        assertEquals(listOf(BluetoothPermissionOutcome.DENIED), outcomes)

        val grantedOnResume = BluetoothPermissionLifecycle()
        BluetoothPermissionResult.setListener { outcomes += it }
        assertEquals(
            BluetoothPermissionCreate.REQUEST,
            grantedOnResume.onCreated(recreated = false, savedDelivered = false, alreadyGranted = false),
        )
        assertEquals(BluetoothPermissionOutcome.GRANTED, grantedOnResume.onResume(alreadyGranted = true))
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.GRANTED)
        assertNull(grantedOnResume.onPermissionResult(BluetoothPermissionOutcome.DENIED))
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.DENIED)
        assertEquals(
            listOf(BluetoothPermissionOutcome.DENIED, BluetoothPermissionOutcome.GRANTED),
            outcomes,
        )

        val failedLaunch = BluetoothPermissionLifecycle()
        assertEquals(
            BluetoothPermissionCreate.REQUEST,
            failedLaunch.onCreated(recreated = false, savedDelivered = false, alreadyGranted = false),
        )
        assertEquals(BluetoothPermissionOutcome.DENIED, failedLaunch.onRequestLaunchFailed())
        assertNull(failedLaunch.onPermissionResult(BluetoothPermissionOutcome.GRANTED))
    }

    @Test
    fun permissionResultBridgeDeliversOnceAndClearsListenerOnClear() {
        val outcomes = mutableListOf<BluetoothPermissionOutcome>()
        BluetoothPermissionResult.setListener { outcomes += it }
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.GRANTED)
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.DENIED)
        assertEquals(listOf(BluetoothPermissionOutcome.GRANTED), outcomes)

        BluetoothPermissionResult.setListener { outcomes += it }
        BluetoothPermissionResult.clear()
        BluetoothPermissionResult.deliver(BluetoothPermissionOutcome.BLOCKED)
        assertEquals(listOf(BluetoothPermissionOutcome.GRANTED), outcomes)
    }
}
