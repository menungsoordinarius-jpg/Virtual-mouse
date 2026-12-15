package com.sanny.pointertest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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

        @Volatile
        private var activeInstance: ControllerService? = null

        fun turnControllerOn(context: Context) {
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_SET_CONTROLLER_ON
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun turnControllerOff(context: Context) {
            if (activeInstance == null) {
                ControllerStateController.setControllerOn(false)
                ControllerStateController.setEditMode(false)
                return
            }
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_SET_CONTROLLER_OFF
            }
            context.startService(intent)
        }

        fun enterEditMode(context: Context) {
            val intent = Intent(context, ControllerService::class.java).apply {
                action = ACTION_ENTER_EDIT_MODE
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
                        svc.overlayManager.resetAllJoysticksVisuals()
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

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            updateScreenSize()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
        windowManager = getSystemService(WindowManager::class.java)
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager?.registerDisplayListener(displayListener, mainHandler)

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
            KeyboardAccessibilityService.isConnected.collect {
                overlayManager.reattachOverlaysToFront()
            }
        }

        serviceScope.launch {
            ControllerStateController.inputModeLabel.collect {
                if (ControllerStateController.isControllerOn.value ||
                    ControllerStateController.isEditMode.value
                ) {
                    updateNotification()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        when (intent?.action) {
            ACTION_SET_CONTROLLER_ON -> handleTurnOn()
            ACTION_SET_CONTROLLER_OFF -> handleTurnOff()
            ACTION_ENTER_EDIT_MODE -> handleEnterEditMode()
            ACTION_EXIT_EDIT_MODE -> handleExitEditMode()
            ACTION_REATTACH_OVERLAYS -> overlayManager.reattachOverlaysToFront()
            ACTION_TOGGLE_HIDDEN -> handleToggleHidden()
            else -> {
                if (ControllerStateController.isEditMode.value) {
                    handleEnterEditMode()
                } else {
                    handleTurnOn()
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
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {}
        dispatcher.setEditModeSuspended(false)
        dispatcher.deactivateController()
        overlayManager.hideAll()
        ControllerStateController.setEditMode(false)
        ControllerStateController.setControllerOn(false)
        serviceScope.cancel()
        Logger.log("Controller", "ControllerService dihentikan; semua tombol controller dilepas & keyboard UHID ditutup.")
        super.onDestroy()
    }

    private fun handleTurnOn() {
        ControllerStateController.setEditMode(false)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())
        ControllerStateController.setControllerOn(true)
        dispatcher.setEditModeSuspended(false)
        dispatcher.activateController()
        overlayManager.show(editMode = false)
        updateNotification()
        Logger.log("Controller", "Controller ON (mode main)")
    }

    private fun handleTurnOff() {
        overlayManager.resetAllJoysticksVisuals()
        dispatcher.setEditModeSuspended(false)
        dispatcher.deactivateController()
        ControllerStateController.setEditMode(false)
        ControllerStateController.setControllerHidden(false)
        ControllerStateController.setLatchedButtonIds(emptySet())
        ControllerStateController.setControllerOn(false)
        overlayManager.hideAll()
        Logger.log("Controller", "Controller OFF")
        stopSelf()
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

    private fun handleEnterEditMode() {
        // Lepaskan input controller yang sedang ditahan, tetapi pertahankan pointer & kunci sentuh tetap berjalan
        overlayManager.resetAllJoysticksVisuals()
        dispatcher.releaseControllerOnlyInputs()
        ControllerStateController.setEditMode(true)
        ControllerStateController.setInputModeLabel("Mode Edit")
        overlayManager.show(editMode = true)
        updateNotification()
        Logger.log("Controller", "Masuk mode edit controller (pointer & kunci sentuh tetap aktif)")
    }

    private fun handleExitEditMode() {
        overlayManager.resetAllJoysticksVisuals()
        dispatcher.releaseControllerOnlyInputs()
        dispatcher.setEditModeSuspended(false)
        ControllerStateController.setEditMode(false)
        if (ControllerStateController.isControllerOn.value) {
            dispatcher.activateController()
            dispatcher.refreshInputModeLabel()
            overlayManager.show(editMode = false)
            updateNotification()
            Logger.log("Controller", "Keluar mode edit -> kembali ke mode main")
        } else {
            dispatcher.deactivateController()
            overlayManager.hideAll()
            Logger.log("Controller", "Keluar mode edit (controller OFF)")
            stopSelf()
        }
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

        val isEditing = ControllerStateController.isEditMode.value
        val isHidden = ControllerStateController.isControllerHidden.value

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

        val title = if (isEditing) "Controller: Mode Edit" else "Controller Game Aktif"
        val text = when {
            isEditing -> "Geser atau ketuk tombol untuk mengatur tata letak (pointer tetap aktif)"
            isHidden -> "Controller disembunyikan | Input: ${ControllerStateController.inputModeLabel.value}"
            else -> "Input: ${ControllerStateController.inputModeLabel.value}"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openPending)
            .addAction(editActionIcon, editActionLabel, editActionPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", offPending)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        if (isServiceDestroyed) return
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, createNotification())
        } catch (_: Throwable) {}
    }
}
