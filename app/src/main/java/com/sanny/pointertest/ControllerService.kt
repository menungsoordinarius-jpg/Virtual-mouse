package com.sanny.pointertest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import kotlin.math.abs
import kotlin.math.sqrt

class ControllerService : Service() {

    companion object {
        private const val CHANNEL_ID = "controller_service_channel"
        private const val NOTIFICATION_ID = 2002

        const val ACTION_SET_CONTROLLER_ON = "com.sanny.pointertest.ACTION_CONTROLLER_ON"
        const val ACTION_SET_CONTROLLER_OFF = "com.sanny.pointertest.ACTION_CONTROLLER_OFF"
        const val ACTION_ENTER_EDIT_MODE = "com.sanny.pointertest.ACTION_CONTROLLER_ENTER_EDIT"
        const val ACTION_EXIT_EDIT_MODE = "com.sanny.pointertest.ACTION_CONTROLLER_EXIT_EDIT"
        const val ACTION_REATTACH_OVERLAYS = "com.sanny.pointertest.ACTION_CONTROLLER_REATTACH"
        const val ACTION_TOGGLE_HIDDEN = "com.sanny.pointertest.ACTION_CONTROLLER_TOGGLE_HIDE"
        const val ACTION_SYNC_AUTO_STATE = "com.sanny.pointertest.ACTION_CONTROLLER_SYNC_AUTO"
        const val ACTION_TOGGLE_AUTO_PAUSE = "com.sanny.pointertest.ACTION_CONTROLLER_TOGGLE_AUTO_PAUSE"
        const val EXTRA_EDIT_GROUP_ID = "com.sanny.pointertest.EXTRA_EDIT_GROUP_ID"
        const val EXTRA_EDIT_ORIENTATION_KEY = "com.sanny.pointertest.EXTRA_EDIT_ORIENTATION_KEY"

        @Volatile
        private var activeInstance: ControllerService? = null

        fun syncAutoController(context: Context) {
            val appCtx = context.applicationContext
            val groups = AppGroupStore.ensureLoaded(appCtx)
            val hasStandby = AppGroupStore.hasStandbyEligibleGroup(groups)
            val manualOn = ControllerStateController.isManualControllerOn.value
            val editMode = ControllerStateController.isEditMode.value

            if (!hasStandby && !manualOn && !editMode) {
                ForegroundAppMonitor.setMonitoringEnabled(appCtx, false)
                ControllerStateController.setAutoStandbyActive(false)
                val svc = activeInstance
                if (svc != null) {
                    val intent = Intent(appCtx, ControllerService::class.java).apply {
                        action = ACTION_SYNC_AUTO_STATE
                    }
                    try {
                        appCtx.startService(intent)
                    } catch (_: Throwable) {}
                }
                return
            }

            val intent = Intent(appCtx, ControllerService::class.java).apply {
                action = ACTION_SYNC_AUTO_STATE
            }
            try {
                if (activeInstance != null) {
                    appCtx.startService(intent)
                } else {
                    ContextCompat.startForegroundService(appCtx, intent)
                }
            } catch (t: Throwable) {
                Logger.log("AutoApp", "Gagal menyinkronkan ControllerService otomatis: ${t.message}")
            }
        }

        fun turnControllerOn(context: Context) {
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_SET_CONTROLLER_ON
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun turnControllerOff(context: Context) {
            if (activeInstance == null) {
                ControllerStateController.setManualControllerOn(false)
                ControllerStateController.setControllerOn(false)
                ControllerStateController.setEditMode(false)
                return
            }
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_SET_CONTROLLER_OFF
            }
            context.startService(intent)
        }

        fun toggleAutoPause(context: Context) {
            val appCtx = context.applicationContext
            if (activeInstance == null) {
                val next = !ControllerStateController.isAutoPaused.value
                ControllerStateController.setAutoPaused(next)
                if (!next) {
                    ControllerStateController.setShakePausedPackage(null)
                }
                syncAutoController(appCtx)
                return
            }
            val intent = Intent(appCtx, ControllerService::class.java).apply {
                action = ACTION_TOGGLE_AUTO_PAUSE
            }
            try {
                appCtx.startService(intent)
            } catch (_: Throwable) {}
        }

        fun enterEditMode(context: Context) {
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_ENTER_EDIT_MODE
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun enterEditModeForGroup(
            context: Context,
            groupId: String,
            orientationKey: String = ControllerConfigStore.DEFAULT_ORIENTATION_KEY
        ) {
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_ENTER_EDIT_MODE
                putExtra(EXTRA_EDIT_GROUP_ID, groupId)
                putExtra(EXTRA_EDIT_ORIENTATION_KEY, orientationKey)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun exitEditMode(context: Context) {
            if (activeInstance == null) {
                ControllerStateController.setEditMode(false)
                return
            }
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_EXIT_EDIT_MODE
            }
            context.startService(intent)
        }

        fun notifyPointerOverlayAttached(context: Context) {
            if (activeInstance == null) return
            if (!ControllerStateController.isControllerOn.value &&
                !ControllerStateController.isEditMode.value
            ) {
                return
            }
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_REATTACH_OVERLAYS
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {}
        }

        fun toggleControllerHidden(context: Context) {
            if (activeInstance == null) return
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_TOGGLE_HIDDEN
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {}
        }

        fun sendUhidMouseMove(dx: Float, dy: Float) {
            ControllerInputHub.getIfCreated()?.sendRelativeMouseMove(dx, dy)
        }

        fun setUhidTouchMouseButton(button: Int, down: Boolean) {
            ControllerInputHub.getIfCreated()?.setTouchMouseButton(button, down)
        }

        suspend fun setUhidTouchMouseButtonSync(button: Int, down: Boolean): Boolean {
            return ControllerInputHub.getIfCreated()?.sendTouchMouseButtonBlocking(button, down) ?: false
        }

        fun sendUhidMouseWheel(vScroll: Float) {
            ControllerInputHub.getIfCreated()?.sendMouseWheel(vScroll)
        }

        fun releaseJoystickKeysOnSafetyStop() {
            val hub = ControllerInputHub.getIfCreated() ?: return
            val svc = activeInstance
            if (svc != null && !svc.isServiceDestroyed) {
                svc.mainHandler.post {
                    if (!svc.isServiceDestroyed) {
                        svc.overlayManager.resetAllJoysticksVisuals()
                        hub.releaseAllJoystickKeys()
                    }
                }
            } else {
                hub.releaseAllJoystickKeys()
            }
        }

        fun releaseTouchLockAndSafetyStop() {
            val hub = ControllerInputHub.getIfCreated() ?: return
            hub.releaseTouchLockAndInputsOnSafetyStop()
            val svc = activeInstance
            if (svc != null && !svc.isServiceDestroyed) {
                svc.mainHandler.post {
                    if (!svc.isServiceDestroyed) {
                        svc.handleSafetyStopFromShake()
                    }
                }
            }
        }

        fun releaseTouchLockOnPointerStop() {
            val hub = ControllerInputHub.getIfCreated()
            hub?.releaseTouchLockOnlyOnPointerStop()
            hub?.releaseControllerOnlyInputs()
            val svc = activeInstance
            if (svc != null && !svc.isServiceDestroyed) {
                svc.mainHandler.post {
                    if (!svc.isServiceDestroyed) {
                        svc.overlayManager.resetAllJoysticksVisuals()
                    }
                }
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var dispatcher: ControllerInputDispatcher
    private lateinit var overlayManager: ControllerOverlayManager
    private var displayManager: DisplayManager? = null
    private var windowManager: WindowManager? = null
    private var isServiceDestroyed = false

    private var sensorManager: SensorManager? = null
    private var shakeHandlerThread: HandlerThread? = null
    private var shakeHandler: Handler? = null
    private var isShakeListenerRegistered = false
    private var lastShakePeakTimeMs = 0L
    private val shakeEventTimesMs = ArrayDeque<Long>()

    @Volatile
    private var hasTriggeredShakeForSession = false

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        if (!isServiceDestroyed) {
            mainHandler.post {
                if (!isServiceDestroyed &&
                    (ControllerStateController.isControllerOn.value ||
                        ControllerStateController.isAutoStandbyActive.value)
                ) {
                    dispatcher.retryUhidIfNeeded()
                }
            }
        }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED && !isServiceDestroyed) {
            mainHandler.post {
                if (!isServiceDestroyed &&
                    (ControllerStateController.isControllerOn.value ||
                        ControllerStateController.isAutoStandbyActive.value)
                ) {
                    dispatcher.retryUhidIfNeeded()
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            updateScreenSize()
        }
    }

    private val shakeSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            if (isServiceDestroyed || hasTriggeredShakeForSession) return
            if (!GeneralAppSettings.shakeToStopEnabled.value) return

            val x = event.values[0].toDouble()
            val y = event.values[1].toDouble()
            val z = event.values[2].toDouble()
            val magnitude = sqrt(x * x + y * y + z * z)
            val linearAccel = abs(magnitude - SensorManager.GRAVITY_EARTH.toDouble())
            if (linearAccel <= PointerConfig.shakeThreshold.toDouble()) return

            val now = SystemClock.uptimeMillis()
            if (lastShakePeakTimeMs > 0L && (now - lastShakePeakTimeMs) < PointerConfig.shakeMinGapMs) {
                return
            }
            lastShakePeakTimeMs = now

            while (shakeEventTimesMs.isNotEmpty() &&
                (now - shakeEventTimesMs.first()) > PointerConfig.shakeWindowMs
            ) {
                shakeEventTimesMs.removeFirst()
            }

            shakeEventTimesMs.addLast(now)
            if (shakeEventTimesMs.size >= PointerConfig.shakeCount) {
                shakeEventTimesMs.clear()
                lastShakePeakTimeMs = 0L
                hasTriggeredShakeForSession = true
                Logger.log("Shake", "Goyang HP terdeteksi oleh ControllerService; mematikan controller yang tampil.")
                mainHandler.post {
                    if (!isServiceDestroyed) {
                        handleSafetyStopFromShake()
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
        ControllerConfigStore.ensureLoaded(applicationContext)
        AppGroupStore.ensureLoaded(applicationContext)
        GeneralAppSettings.ensureLoaded(applicationContext)

        windowManager = getSystemService(WindowManager::class.java)
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        try {
            Shizuku.addBinderReceivedListener(shizukuBinderListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {}

        dispatcher = ControllerInputHub.get(applicationContext)
        overlayManager = ControllerOverlayManager(this, dispatcher)
        updateScreenSize()

        serviceScope.launch {
            ControllerConfigStore.buttons.collect { list ->
                overlayManager.onButtonsChanged(list)
            }
        }

        serviceScope.launch {
            ControllerConfigStore.buttonScalePercent.collect {
                overlayManager.onButtonScaleChanged()
            }
        }

        serviceScope.launch {
            ControllerConfigStore.joysticks.collect { list ->
                overlayManager.onJoysticksChanged(list)
            }
        }

        serviceScope.launch {
            ControllerConfigStore.hideFromRecording.collect { enabled ->
                overlayManager.onHideFromRecordingChanged(enabled)
            }
        }

        serviceScope.launch {
            ControllerStateController.isControllerHidden.collect { hidden ->
                overlayManager.onControllerHiddenChanged(hidden)
                if (ControllerStateController.isControllerOn.value ||
                    ControllerStateController.isEditMode.value
                ) {
                    updateNotification()
                }
            }
        }

        serviceScope.launch {
            ControllerStateController.latchedButtonIds.collect { latchedIds ->
                overlayManager.onLatchedButtonsChanged(latchedIds)
            }
        }

        serviceScope.launch {
            KeyboardAccessibilityService.isConnected.collect { connected ->
                overlayManager.reattachOverlaysToFront()
                ForegroundAppMonitor.onAccessibilityConnectedStateChanged(applicationContext, connected)
                if (ControllerStateController.isControllerOn.value ||
                    ControllerStateController.isEditMode.value ||
                    ControllerStateController.isAutoStandbyActive.value
                ) {
                    updateNotification()
                }
            }
        }

        serviceScope.launch {
            ControllerConfigStore.activeLayoutDisplayName.collect { displayName ->
                overlayManager.onActiveLayoutDisplayNameChanged(displayName)
                if (ControllerStateController.isControllerOn.value ||
                    ControllerStateController.isEditMode.value
                ) {
                    updateNotification()
                }
            }
        }

        serviceScope.launch {
            ControllerStateController.inputModeLabel.collect {
                if (ControllerStateController.isControllerOn.value ||
                    ControllerStateController.isEditMode.value ||
                    ControllerStateController.isAutoStandbyActive.value
                ) {
                    updateNotification()
                }
            }
        }

        serviceScope.launch {
            AppGroupStore.groups.collect {
                reconcileRuntimeState()
            }
        }

        serviceScope.launch {
            ForegroundAppMonitor.foregroundPackage.collect { fgPkg ->
                val shakePausedPkg = ControllerStateController.shakePausedPackage.value
                if (shakePausedPkg != null && fgPkg != shakePausedPkg) {
                    ControllerStateController.setShakePausedPackage(null)
                    Logger.log("AutoApp", "Keluar dari $shakePausedPkg -> jeda goyang dihapus.")
                }
                reconcileRuntimeState()
            }
        }

        serviceScope.launch {
            PointerServiceController.isServiceRunning.collect {
                updateShakeDetectorRegistration()
            }
        }

        serviceScope.launch {
            GeneralAppSettings.shakeToStopEnabled.collect {
                updateShakeDetectorRegistration()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        when (intent?.action) {
            ACTION_SET_CONTROLLER_ON -> handleTurnOn()
            ACTION_SET_CONTROLLER_OFF -> handleTurnOff()
            ACTION_ENTER_EDIT_MODE -> handleEnterEditMode(intent)
            ACTION_EXIT_EDIT_MODE -> handleExitEditMode()
            ACTION_REATTACH_OVERLAYS -> overlayManager.reattachOverlaysToFront()
            ACTION_TOGGLE_HIDDEN -> handleToggleHidden()
            ACTION_TOGGLE_AUTO_PAUSE -> handleToggleAutoPause()
            ACTION_SYNC_AUTO_STATE -> reconcileRuntimeState()
            else -> {
                if (ControllerStateController.isEditMode.value) {
                    handleEnterEditMode(intent)
                } else {
                    reconcileRuntimeState()
                }
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenSize()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        activeInstance = null
        unregisterShakeDetector()
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {}
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {}
        ForegroundAppMonitor.setMonitoringEnabled(applicationContext, false)
        dispatcher.setEditModeSuspended(false)
        dispatcher.deactivateController()
        overlayManager.hideAll()
        ControllerStateController.setEditMode(false)
        ControllerStateController.setManualControllerOn(false)
        ControllerStateController.setActiveAutoGroupId(null)
        ControllerStateController.setAutoStandbyActive(false)
        ControllerStateController.setControllerOn(false)
        serviceScope.cancel()
        Logger.log("Controller", "ControllerService dihentikan; semua tombol controller dilepas & keyboard UHID ditutup.")
        super.onDestroy()
    }

    private fun handleTurnOn() {
        ControllerStateController.setEditMode(false)
        ControllerStateController.setManualControllerOn(true)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())
        reconcileRuntimeState()
        Logger.log(
            "Controller",
            "Controller manual ON (${ControllerConfigStore.activeLayoutDisplayName.value})"
        )
    }

    private fun handleTurnOff() {
        ControllerStateController.setEditMode(false)
        ControllerStateController.setManualControllerOn(false)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())
        Logger.log("Controller", "Controller manual OFF")
        reconcileRuntimeState()
    }

    private fun handleToggleAutoPause() {
        val nextPaused = !ControllerStateController.isAutoPaused.value
        ControllerStateController.setAutoPaused(nextPaused)
        if (!nextPaused) {
            ControllerStateController.setShakePausedPackage(null)
        }
        Logger.log(
            "AutoApp",
            if (nextPaused) "Controller otomatis dijeda oleh pengguna."
            else "Controller otomatis dilanjutkan oleh pengguna."
        )
        reconcileRuntimeState()
    }

    private fun handleToggleHidden() {
        if (!ControllerStateController.isControllerOn.value || ControllerStateController.isEditMode.value) {
            return
        }
        val hidden = ControllerStateController.toggleControllerHidden()
        Logger.log(
            "Controller",
            if (hidden) "Controller disembunyikan (hanya tombol Hide tampil)" else "Controller ditampilkan kembali"
        )
    }

    private fun handleEnterEditMode(intent: Intent? = null) {
        overlayManager.resetAllJoysticksVisuals()
        dispatcher.releaseControllerOnlyInputs()

        val targetGroupId = intent?.getStringExtra(EXTRA_EDIT_GROUP_ID)
        val targetOrientation = intent?.getStringExtra(EXTRA_EDIT_ORIENTATION_KEY)
            ?: ControllerConfigStore.DEFAULT_ORIENTATION_KEY
        if (!targetGroupId.isNullOrBlank()) {
            ControllerConfigStore.switchActiveLayout(applicationContext, targetGroupId, targetOrientation)
        } else if (!ControllerStateController.isControllerOn.value) {
            ControllerConfigStore.switchActiveLayout(
                applicationContext,
                ControllerConfigStore.DEFAULT_LAYOUT_GROUP_ID,
                ControllerConfigStore.DEFAULT_ORIENTATION_KEY
            )
        }

        ControllerStateController.setEditMode(true)
        ControllerStateController.setInputModeLabel("Mode Edit")
        overlayManager.show(editMode = true)
        updateShakeDetectorRegistration()
        updateNotification()
        Logger.log(
            "Controller",
            "Masuk mode edit controller [${ControllerConfigStore.activeLayoutDisplayName.value}] (pointer & kunci sentuh tetap aktif)"
        )
    }

    private fun handleExitEditMode() {
        overlayManager.resetAllJoysticksVisuals()
        dispatcher.releaseControllerOnlyInputs()
        dispatcher.setEditModeSuspended(false)
        ControllerStateController.setEditMode(false)
        Logger.log("Controller", "Keluar mode edit controller.")
        reconcileRuntimeState()
    }

    private fun handleSafetyStopFromShake() {
        val currentAutoPkg = ForegroundAppMonitor.foregroundPackage.value
        val wasAutoShowing = ControllerStateController.activeAutoGroupId.value != null
        val matchedGroupOnScreen = if (!currentAutoPkg.isNullOrBlank()) {
            AppGroupStore.findEnabledGroupForPackage(currentAutoPkg)
        } else {
            null
        }

        overlayManager.resetAllJoysticksVisuals()
        dispatcher.releaseControllerOnlyInputs()
        ControllerStateController.setEditMode(false)
        ControllerStateController.setManualControllerOn(false)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())

        if ((wasAutoShowing || matchedGroupOnScreen != null) && !currentAutoPkg.isNullOrBlank()) {
            ControllerStateController.setShakePausedPackage(currentAutoPkg)
            Logger.log(
                "Shake",
                "Controller dimatikan via goyang HP; otomatis dijeda untuk $currentAutoPkg sampai keluar lalu masuk lagi."
            )
        } else {
            Logger.log("Shake", "Controller dimatikan via goyang HP; semua tombol & tuas dilepas.")
        }

        reconcileRuntimeState()
    }

    private fun reconcileRuntimeState() {
        if (isServiceDestroyed) return

        val groups = AppGroupStore.ensureLoaded(applicationContext)
        val hasStandbyGroup = AppGroupStore.hasStandbyEligibleGroup(groups)
        ForegroundAppMonitor.setMonitoringEnabled(applicationContext, hasStandbyGroup)
        ControllerStateController.setAutoStandbyActive(hasStandbyGroup)

        if (ControllerStateController.isEditMode.value) {
            updateShakeDetectorRegistration()
            updateNotification()
            return
        }

        val manualOn = ControllerStateController.isManualControllerOn.value
        val isAutoPaused = ControllerStateController.isAutoPaused.value
        val fgPkg = ForegroundAppMonitor.foregroundPackage.value
        val shakePausedPkg = ControllerStateController.shakePausedPackage.value

        val matchedAutoGroup = if (hasStandbyGroup &&
            !isAutoPaused &&
            !fgPkg.isNullOrBlank() &&
            fgPkg != shakePausedPkg
        ) {
            AppGroupStore.findEnabledGroupForPackage(fgPkg)
        } else {
            null
        }

        if (matchedAutoGroup != null || manualOn) {
            val targetGroupId = matchedAutoGroup?.id ?: ControllerConfigStore.DEFAULT_LAYOUT_GROUP_ID
            val targetOrientation = ControllerConfigStore.DEFAULT_ORIENTATION_KEY
            val wasShown = ControllerStateController.isControllerOn.value
            val prevAutoGroupId = ControllerStateController.activeAutoGroupId.value
            val layoutChanged =
                ControllerConfigStore.activeLayoutGroupId.value != targetGroupId ||
                    ControllerConfigStore.activeLayoutOrientationKey.value != targetOrientation

            if (wasShown && layoutChanged) {
                overlayManager.resetAllJoysticksVisuals()
                dispatcher.releaseControllerOnlyInputs()
                ControllerStateController.setControllerHidden(false)
                ControllerStateController.setLatchedButtonIds(emptySet())
            }

            if (!wasShown || layoutChanged) {
                ControllerConfigStore.switchActiveLayout(
                    applicationContext,
                    targetGroupId,
                    targetOrientation
                )
            }

            ControllerStateController.setActiveAutoGroupId(matchedAutoGroup?.id)
            ControllerStateController.setControllerOn(true)
            dispatcher.setEditModeSuspended(false)
            dispatcher.activateController()
            dispatcher.refreshInputModeLabel()

            if (!wasShown || layoutChanged) {
                overlayManager.show(editMode = false)
            }

            if (matchedAutoGroup != null && (!wasShown || prevAutoGroupId != matchedAutoGroup.id)) {
                Logger.log(
                    "AutoApp",
                    "Kelompok cocok '${matchedAutoGroup.name}' ($fgPkg) -> controller tampil"
                )
            } else if (matchedAutoGroup == null && prevAutoGroupId != null) {
                Logger.log(
                    "AutoApp",
                    "Keluar dari kelompok aktif -> tata letak bawaan (Controller manual ON)"
                )
            }

            updateShakeDetectorRegistration()
            updateNotification()
            return
        }

        if (hasStandbyGroup) {
            val wasShown = ControllerStateController.isControllerOn.value
            if (wasShown) {
                overlayManager.resetAllJoysticksVisuals()
                dispatcher.releaseControllerOnlyInputs()
                ControllerStateController.setControllerHidden(false)
                ControllerStateController.setLatchedButtonIds(emptySet())
                ControllerStateController.setControllerOn(false)
                overlayManager.hideAll()
                Logger.log(
                    "AutoApp",
                    "Keluar dari kelompok aktif -> controller hilang & semua tombol/tuas dilepas"
                )
            }

            ControllerStateController.setActiveAutoGroupId(null)
            if (ControllerConfigStore.activeLayoutGroupId.value != ControllerConfigStore.DEFAULT_LAYOUT_GROUP_ID) {
                ControllerConfigStore.switchActiveLayout(
                    applicationContext,
                    ControllerConfigStore.DEFAULT_LAYOUT_GROUP_ID,
                    ControllerConfigStore.DEFAULT_ORIENTATION_KEY
                )
            }

            if (isAutoPaused) {
                dispatcher.deactivateController()
                ControllerStateController.setInputModeLabel("Otomatis dijeda")
            } else {
                dispatcher.setEditModeSuspended(false)
                dispatcher.activateController()
                dispatcher.refreshInputModeLabel()
            }

            updateShakeDetectorRegistration()
            updateNotification()
            return
        }

        // Manual OFF dan tidak ada kelompok aktif: hentikan semuanya agar tidak ada yang berjalan di latar
        val wasRunningBefore = ControllerStateController.isControllerOn.value ||
            ControllerStateController.isAutoStandbyActive.value ||
            ControllerStateController.activeAutoGroupId.value != null

        overlayManager.resetAllJoysticksVisuals()
        dispatcher.setEditModeSuspended(false)
        dispatcher.deactivateController()
        overlayManager.hideAll()
        ControllerStateController.setEditMode(false)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())
        ControllerStateController.setActiveAutoGroupId(null)
        ControllerStateController.setAutoStandbyActive(false)
        ControllerStateController.setControllerOn(false)
        ControllerStateController.setAutoPaused(false)
        ControllerStateController.setShakePausedPackage(null)
        ForegroundAppMonitor.setMonitoringEnabled(applicationContext, false)
        ControllerConfigStore.switchActiveLayout(
            applicationContext,
            ControllerConfigStore.DEFAULT_LAYOUT_GROUP_ID,
            ControllerConfigStore.DEFAULT_ORIENTATION_KEY
        )
        updateShakeDetectorRegistration()
        if (wasRunningBefore) {
            Logger.log("AutoApp", "Tidak ada kelompok aktif & Controller manual OFF -> layanan berhenti.")
        }
        stopSelf()
    }

    private fun updateShakeDetectorRegistration() {
        val controllerVisible =
            ControllerStateController.isControllerOn.value || ControllerStateController.isEditMode.value
        val shouldListen =
            !isServiceDestroyed &&
                controllerVisible &&
                !PointerServiceController.isServiceRunning.value &&
                GeneralAppSettings.shakeToStopEnabled.value

        if (shouldListen) {
            hasTriggeredShakeForSession = false
            registerShakeDetector()
        } else {
            unregisterShakeDetector()
        }
    }

    private fun registerShakeDetector() {
        if (isShakeListenerRegistered || isServiceDestroyed) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) return

        val thread = HandlerThread("ControllerShakeDetector").apply { start() }
        val handler = Handler(thread.looper)
        val registered = sm.registerListener(
            shakeSensorListener,
            accel,
            SensorManager.SENSOR_DELAY_GAME,
            handler
        )
        if (registered) {
            sensorManager = sm
            shakeHandlerThread = thread
            shakeHandler = handler
            isShakeListenerRegistered = true
        } else {
            thread.quitSafely()
        }
    }

    private fun unregisterShakeDetector() {
        shakeEventTimesMs.clear()
        lastShakePeakTimeMs = 0L
        if (!isShakeListenerRegistered) {
            shakeHandlerThread?.quitSafely()
            shakeHandlerThread = null
            shakeHandler = null
            sensorManager = null
            return
        }
        try {
            sensorManager?.unregisterListener(shakeSensorListener)
        } catch (_: Throwable) {}
        shakeHandlerThread?.quitSafely()
        shakeHandlerThread = null
        shakeHandler = null
        sensorManager = null
        isShakeListenerRegistered = false
    }

    private fun updateScreenSize() {
        val wm = windowManager ?: return
        val w: Int
        val h: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width().coerceAtLeast(1)
            h = bounds.height().coerceAtLeast(1)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            w = dm.widthPixels.coerceAtLeast(1)
            h = dm.heightPixels.coerceAtLeast(1)
        }
        overlayManager.updateScreenSize(w, h)
    }

    private fun ensureForeground() {
        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Controller Game",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan status Controller game melayang"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val offIntent = Intent(this, ControllerService::class.java).apply {
            action = ACTION_SET_CONTROLLER_OFF
        }
        val offPending = PendingIntent.getService(
            this,
            11,
            offIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseAutoIntent = Intent(this, ControllerService::class.java).apply {
            action = ACTION_TOGGLE_AUTO_PAUSE
        }
        val pauseAutoPending = PendingIntent.getService(
            this,
            14,
            pauseAutoIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isEditing = ControllerStateController.isEditMode.value
        val isHidden = ControllerStateController.isControllerHidden.value
        val isControllerShown = ControllerStateController.isControllerOn.value
        val isManualOn = ControllerStateController.isManualControllerOn.value
        val isAutoStandby = ControllerStateController.isAutoStandbyActive.value
        val isAutoPaused = ControllerStateController.isAutoPaused.value
        val activeAutoGroupId = ControllerStateController.activeAutoGroupId.value
        val shakePausedPkg = ControllerStateController.shakePausedPackage.value
        val fgPkg = ForegroundAppMonitor.foregroundPackage.value
        val inputLabel = ControllerStateController.inputModeLabel.value
        val layoutName = ControllerConfigStore.activeLayoutDisplayName.value

        val editActionIntent = Intent(this, ControllerService::class.java).apply {
            action = if (isEditing) ACTION_EXIT_EDIT_MODE else ACTION_ENTER_EDIT_MODE
        }
        val editActionPending = PendingIntent.getService(
            this,
            if (isEditing) 13 else 12,
            editActionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val editActionLabel = if (isEditing) {
            getString(R.string.action_controller_edit_done)
        } else {
            getString(R.string.controller_notification_edit)
        }
        val editActionIcon = if (isEditing) {
            android.R.drawable.ic_menu_save
        } else {
            android.R.drawable.ic_menu_edit
        }

        val title: String
        val text: String
        when {
            isEditing -> {
                title = "Controller: Mode Edit ($layoutName)"
                text = "Geser atau ketuk tombol untuk mengatur tata letak (pointer tetap aktif)"
            }
            isControllerShown && activeAutoGroupId != null -> {
                title = getString(R.string.controller_auto_notification_title_with_layout, layoutName)
                text = if (isHidden) {
                    "Controller disembunyikan | Aplikasi: ${fgPkg ?: "-"}"
                } else {
                    "Aplikasi: ${fgPkg ?: "-"} | Input: $inputLabel"
                }
            }
            isControllerShown -> {
                title = "Controller Game Aktif ($layoutName)"
                text = if (isHidden) {
                    "Controller disembunyikan | Input: $inputLabel"
                } else {
                    "Input: $inputLabel"
                }
            }
            isAutoStandby && isAutoPaused -> {
                title = getString(R.string.controller_auto_paused_notification_title)
                text = getString(R.string.controller_auto_paused_notification_text)
            }
            isAutoStandby -> {
                title = getString(R.string.controller_auto_notification_title)
                text = when {
                    shakePausedPkg != null ->
                        "Dijeda goyang untuk $shakePausedPkg | $inputLabel"
                    !KeyboardAccessibilityService.isConnected.value ->
                        "Siaga (cadangan Shizuku 1 dtk) | $inputLabel"
                    else ->
                        "Siaga di latar (UHID siap) | $inputLabel"
                }
            }
            else -> {
                title = "Controller Game Aktif ($layoutName)"
                text = "Input: $inputLabel"
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (isEditing) {
            builder.addAction(editActionIcon, editActionLabel, editActionPending)
            if (isManualOn) {
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", offPending)
            }
        } else if (isControllerShown) {
            builder.addAction(editActionIcon, editActionLabel, editActionPending)
            if (isAutoStandby) {
                val pauseLabel = getString(
                    if (isAutoPaused) R.string.controller_auto_resume_action
                    else R.string.controller_auto_pause_action
                )
                val pauseIcon = if (isAutoPaused) {
                    android.R.drawable.ic_media_play
                } else {
                    android.R.drawable.ic_media_pause
                }
                builder.addAction(pauseIcon, pauseLabel, pauseAutoPending)
            }
            if (isManualOn) {
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", offPending)
            }
        } else if (isAutoStandby) {
            val pauseLabel = getString(
                if (isAutoPaused) R.string.controller_auto_resume_action
                else R.string.controller_auto_pause_action
            )
            val pauseIcon = if (isAutoPaused) {
                android.R.drawable.ic_media_play
            } else {
                android.R.drawable.ic_media_pause
            }
            builder.addAction(pauseIcon, pauseLabel, pauseAutoPending)
        } else {
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", offPending)
        }

        return builder.build()
    }

    private fun updateNotification() {
        if (isServiceDestroyed) return
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, createNotification())
        } catch (_: Throwable) {}
    }
}
