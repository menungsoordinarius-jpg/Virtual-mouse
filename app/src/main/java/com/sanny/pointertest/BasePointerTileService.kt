package com.sanny.pointertest

import android.Manifest
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat

/**
 * Kelas dasar untuk Tile Quick Settings Pointer (Mouse & Biasa).
 * Memakai mode yang dipilih pengguna dan tidak pernah mengubah mode secara otomatis.
 */
abstract class BasePointerTileService : TileService() {

    protected abstract val tileMode: PointerMode
    protected abstract val tileLogName: String
    @get:StringRes
    protected abstract val labelResId: Int
    @get:DrawableRes
    protected abstract val iconResId: Int

    companion object {
        fun requestBothTilesUpdate(context: Context) {
            val appCtx = context.applicationContext
            requestTileUpdate(appCtx, MouseTileService::class.java)
            requestTileUpdate(appCtx, NormalTileService::class.java)
        }

        private fun requestTileUpdate(context: Context, serviceClass: Class<out TileService>) {
            try {
                requestListeningState(context, ComponentName(context, serviceClass))
            } catch (_: Throwable) {}
        }
    }

    private fun resolveTargetAppMode(): PointerAppMode {
        PointerModeController.ensureLoaded(this)
        return when (tileMode) {
            PointerMode.NORMAL -> PointerAppMode.NORMAL
            PointerMode.MOUSE -> {
                val current = PointerModeController.appMode.value
                if (current == PointerAppMode.APP_MOUSE || current == PointerAppMode.SYSTEM_MOUSE) {
                    current
                } else {
                    PointerModeController.lastMouseAppMode.value
                }
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        PointerModeController.ensureLoaded(this)
        syncTileState(logUpdate = true)
    }

    override fun onClick() {
        super.onClick()
        PointerModeController.ensureLoaded(this)
        val isRunning = PointerServiceController.isServiceRunning.value
        val currentAppMode = PointerModeController.appMode.value
        val currentEngineMode = currentAppMode.toEngineMode()
        val targetAppMode = resolveTargetAppMode()

        if (!isRunning) {
            val missingReason = checkStartPrerequisites()
            if (missingReason != null) {
                logClick(isRunning = false, currentMode = currentAppMode, action = "dibatalkan")
                Logger.log("Tile", "alasan=$missingReason")
                launchMainActivityAndCollapse(startPointerOnLaunch = false)
                syncTileState(logUpdate = false)
                return
            }

            PointerModeController.setAppMode(this, targetAppMode)
            logClick(isRunning = false, currentMode = targetAppMode, action = "mulai")
            try {
                val intent = Intent(this, PointerService::class.java)
                ContextCompat.startForegroundService(this, intent)
            } catch (t: Throwable) {
                Logger.log("Tile", "alasan=${t::class.java.simpleName}")
                launchMainActivityAndCollapse(startPointerOnLaunch = true)
            }
            return
        }

        if (currentEngineMode == tileMode) {
            logClick(isRunning = true, currentMode = currentAppMode, action = "berhenti")
            try {
                val intent = Intent(this, PointerService::class.java)
                stopService(intent)
            } catch (t: Throwable) {
                Logger.log("Tile", "alasan=${t::class.java.simpleName}")
            }
            return
        }

        // Pointer sedang menyala di mode lain -> ganti ke target mode tanpa menghentikan service
        logClick(isRunning = true, currentMode = currentAppMode, action = "gantiMode")
        PointerModeController.setAppMode(this, targetAppMode)
        syncTileState(logUpdate = true)
        requestBothTilesUpdate(this)
    }

    private fun logClick(isRunning: Boolean, currentMode: PointerAppMode, action: String) {
        Logger.log(
            "Tile",
            "tile=$tileLogName | pointerBerjalan=${if (isRunning) "ya" else "tidak"} | " +
                "modeSaatIni=${currentMode.name} | aksi=$action"
        )
    }

    private fun checkStartPrerequisites(): String? {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null
        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            return "Izin overlay belum diberikan"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "Izin notifikasi belum diberikan"
        }
        return null
    }

    private fun syncTileState(logUpdate: Boolean) {
        val tile = qsTile ?: return
        val currentAppMode = PointerModeController.appMode.value
        val isActive = PointerServiceController.isServiceRunning.value &&
            currentAppMode.toEngineMode() == tileMode
        val labelText = getString(labelResId)
        val statusText = getString(if (isActive) R.string.tile_state_active else R.string.tile_state_inactive)
        val subtitleText = if (tileMode == PointerMode.MOUSE) {
            val selectedMouseMode = resolveTargetAppMode()
            val modeDetail = selectedMouseMode.displayName()
            if (isActive) modeDetail else "$statusText · $modeDetail"
        } else {
            statusText
        }

        tile.state = if (isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = labelText
        tile.contentDescription = "$labelText, $subtitleText"
        tile.icon = Icon.createWithResource(this, iconResId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitleText
        }
        tile.updateTile()

        if (logUpdate) {
            Logger.log(
                "Tile",
                "tile=$tileLogName | mode=${currentAppMode.name} | status=${if (isActive) "aktif" else "mati"}"
            )
        }
    }

    private fun launchMainActivityAndCollapse(startPointerOnLaunch: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            if (startPointerOnLaunch) {
                putExtra(MainActivity.EXTRA_START_POINTER_FROM_TILE, true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val requestCode = if (startPointerOnLaunch) 202 else 201
            val pendingIntent = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
