package com.sanny.pointertest

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sanny.pointertest.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_POINTER_FROM_TILE = "com.sanny.pointertest.EXTRA_START_POINTER_FROM_TILE"
        const val logMaxLines: Int = LogConsoleStore.LOG_MAX_LINES
        const val logVisibleLines: Int = LogConsoleStore.LOG_VISIBLE_LINES
        const val logFlushIntervalMs: Long = LogConsoleStore.LOG_FLUSH_INTERVAL_MS
        const val logStatsIntervalMs: Long = LogConsoleStore.LOG_STATS_INTERVAL_MS
    }

    private lateinit var binding: ActivityMainBinding
    private val SHIZUKU_REQ_CODE = 1001
    private var isUpdatingHoverRealtimeSwitch = false
    private var isUpdatingNormalShowCursorSwitch = false
    private var isUpdatingShakeToStopSwitch = false
    private var isUpdatingSystemTouchLockSwitch = false
    private var isUpdatingForwardKeyboardSwitch = false
    private var isUpdatingForwardEdgesSwitch = false
    private var isUpdatingHideControllerSwitch = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (OverlayManager.canDrawOverlays(this)) {
            Logger.log("Overlay", "Izin overlay berhasil diberikan.")
            Toast.makeText(this, "Izin overlay aktif", Toast.LENGTH_SHORT).show()
        } else {
            Logger.log("Overlay", "Izin overlay ditolak oleh pengguna.")
            Toast.makeText(this, "Izin overlay belum aktif", Toast.LENGTH_SHORT).show()
        }
    }

    private enum class PendingStartTarget {
        NONE,
        POINTER,
        CONTROLLER_ON,
        CONTROLLER_EDIT
    }

    private var pendingStartTarget: PendingStartTarget = PendingStartTarget.NONE

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val target = pendingStartTarget
        pendingStartTarget = PendingStartTarget.NONE
        Logger.log("Notification", "Izin POST_NOTIFICATIONS: ${if (isGranted) "Diberikan" else "Ditolak"}")
        if (isGranted) {
            when (target) {
                PendingStartTarget.CONTROLLER_ON -> ControllerService.turnControllerOn(this)
                PendingStartTarget.CONTROLLER_EDIT -> ControllerService.enterEditMode(this)
                else -> startPointerServiceInternal()
            }
        } else {
            Toast.makeText(this, "Izin notifikasi diperlukan untuk menjalankan foreground service", Toast.LENGTH_LONG).show()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Logger.log("Shizuku", "OnBinderReceivedListener terpanggil")
        updateShizukuStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Logger.log("Shizuku", "OnBinderDeadListener: Shizuku service mati")
        EventInjector.reset()
        updateShizukuStatus()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQ_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                Logger.log("Shizuku", "Hasil izin Shizuku: ${if (granted) "DIBERIKAN" else "DITOLAK"}")
                updateShizukuStatus()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        GeneralAppSettings.ensureLoaded(this)
        GeneralAppSettings.applyTheme()
        super.onCreate(savedInstanceState)
        LogConsoleStore.init()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarsAppearanceAndInsets()
        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"
        BackendSelector.init(this)
        PointerModeController.ensureLoaded(this)
        NormalModeSettings.ensureLoaded(this)
        AppMouseSettings.ensureLoaded(this)
        ControllerConfigStore.ensureLoaded(this)
        AppGroupStore.ensureLoaded(this)

        setupShizukuListeners()
        setupPointerServiceControls()

        observePointerAndAccessibilityState()
        updateShizukuStatus()
        handleTileStartIntentIfNeeded(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTileStartIntentIfNeeded(intent)
    }

    private fun handleTileStartIntentIfNeeded(launchIntent: Intent?) {
        if (launchIntent == null) return
        val fromHistory = (launchIntent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (!fromHistory && launchIntent.getBooleanExtra(EXTRA_START_POINTER_FROM_TILE, false)) {
            launchIntent.removeExtra(EXTRA_START_POINTER_FROM_TILE)
            if (!PointerServiceController.isServiceRunning.value) {
                startPointer()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ControllerService.syncAutoController(this)
        updateShizukuStatus()
        updateAccessibilityStatus()
        updateControllerUi()
        updateModeSelection(PointerModeController.appMode.value)
        updateNormalShowCursorSwitch(NormalModeSettings.showCursor.value)
        updateAppMouseAppearanceUi()
        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
        updateClickModeSelection(ClickModeSettings.read(this))
        updateCameraSensitivityUi(ControllerConfigStore.cameraSensitivity.value)
        updateButtonScaleUi(ControllerConfigStore.buttonScalePercent.value)
        updateHideControllerSwitch(ControllerConfigStore.hideFromRecording.value)
        updateUhidConnectionMethodUi(
            ControllerConfigStore.uhidConnectionPreference.value,
            ControllerConfigStore.rememberedUhidAutoMethod.value
        )
        updateUhidConnectionStatusDisplay(ControllerStateController.activeUhidMethod.value)
        updateHelperErrorUi(ControllerStateController.helperErrorMessage.value)
        updateUhidClickModeUi(ControllerConfigStore.uhidClickMode.value)
        updateUhidDoubleTapWaitUi(ControllerConfigStore.uhidDoubleTapWaitMs.value)
        updateSystemTouchLockSwitch(ControllerConfigStore.systemTouchLockEnabled.value)
        updateForwardKeyboardSwitch(ControllerConfigStore.systemTouchLockForwardKeyboard.value)
        updateForwardEdgesSwitch(ControllerConfigStore.systemTouchLockForwardEdges.value)
        updateTouchLockEdgeWidthUi(ControllerConfigStore.systemTouchLockEdgeWidthDp.value)
        updateShakeToStopSwitch(GeneralAppSettings.shakeToStopEnabled.value)
        updateThemeSelectionUi(GeneralAppSettings.themeMode.value)
    }

    override fun onDestroy() {
        super.onDestroy()
        removeShizukuListeners()
    }

    private fun applySystemBarsAppearanceAndInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val appBarBaseTop = binding.appBarLayout.paddingTop
        val scrollBaseLeft = binding.mainScrollView.paddingLeft
        val scrollBaseRight = binding.mainScrollView.paddingRight
        val scrollBaseBottom = binding.mainScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarLayout.setPadding(bars.left, appBarBaseTop + bars.top, bars.right, 0)
            binding.mainScrollView.setPadding(
                scrollBaseLeft + bars.left,
                binding.mainScrollView.paddingTop,
                scrollBaseRight + bars.right,
                scrollBaseBottom + bars.bottom
            )
            insets
        }
    }

    // ==========================================
    // BAGIAN 1: Shizuku Listeners & Status
    // ==========================================

    private fun setupShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Logger.log("Shizuku", "Gagal mendaftarkan listener Shizuku: ${t.message}")
        }

        binding.btnRequestPermission.setOnClickListener {
            requestShizukuPermission()
        }

        binding.btnRefreshStatus.setOnClickListener {
            updateShizukuStatus()
            updateAccessibilityStatus()
            Toast.makeText(this, "Status diperbarui", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeShizukuListeners() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {}
    }

    private fun updateShizukuStatus() {
        val isPingSuccess = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (isPingSuccess) {
            binding.tvShizukuRunning.text = "Berjalan (v${Shizuku.getVersion()})"
            binding.tvShizukuRunning.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvShizukuRunning.text = getString(R.string.status_not_running)
            binding.tvShizukuRunning.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }

        val hasPermission = try {
            if (isPingSuccess) {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }

        if (hasPermission) {
            binding.tvShizukuPermission.text = getString(R.string.status_permission_granted)
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
            binding.btnRequestPermission.isEnabled = false
            binding.btnRequestPermission.text = getString(R.string.action_shizuku_permission_granted)
        } else {
            binding.tvShizukuPermission.text = getString(R.string.status_permission_denied)
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
            binding.btnRequestPermission.isEnabled = isPingSuccess
            binding.btnRequestPermission.text = getString(R.string.action_request_shizuku_permission)
        }

        Logger.log(
            "Status",
            "Shizuku: ${if (isPingSuccess) "Berjalan" else "Mati"} | Izin: ${if (hasPermission) "Diberikan" else "Belum"}"
        )
        BackendSelector.evaluate()
        updateModeWarnings()
    }

    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Layanan Shizuku tidak terdeteksi berjalan!", Toast.LENGTH_LONG).show()
                Logger.log("Shizuku", "Permintaan izin dibatalkan: Shizuku tidak berjalan.")
                return
            }

            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            Logger.log("Shizuku", "Meminta izin Shizuku (requestCode=$SHIZUKU_REQ_CODE)...")
        } catch (t: Throwable) {
            Logger.log("Shizuku", "Gagal meminta izin: ${t.message}")
            Toast.makeText(this, "Gagal meminta izin: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ==========================================
    // TAHAP 2: PointerService & Accessibility Setup
    // ==========================================

    private fun setupPointerServiceControls() {
        binding.btnTogglePointer.setOnClickListener {
            if (PointerServiceController.isServiceRunning.value) {
                stopPointer()
            } else {
                startPointer()
            }
        }

        binding.rowOpenAccessibility.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                startActivity(intent)
                Logger.log("Main", "Membuka Pengaturan Aksesibilitas sistem.")
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal membuka pengaturan aksesibilitas: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.rowApplications.setOnClickListener {
            Logger.log("UI", "Menu Applications dibuka")
            startActivity(Intent(this, ApplicationsActivity::class.java))
        }

        binding.rowDeveloperTools.setOnClickListener {
            Logger.log("UI", "Alat pengembang dibuka")
            startActivity(Intent(this, DeveloperToolsActivity::class.java))
        }

        binding.btnCopyLogMain.setOnClickListener {
            LogConsoleStore.drainPendingLogsToBuffer()
            val logs = LogConsoleStore.buildFullLogText()
            if (logs.isBlank()) {
                Toast.makeText(this, "Log masih kosong", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("PointerTest_Logs", logs)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Log berhasil disalin ke papan klip!", Toast.LENGTH_SHORT).show()
            Logger.log("Console", "Semua baris log berhasil disalin dari layar utama.")
        }

        updateModeSelection(PointerModeController.appMode.value)
        binding.cardModeNormal.setOnClickListener {
            PointerModeController.setAppMode(this, PointerAppMode.NORMAL)
        }
        binding.cardModeAppMouse.setOnClickListener {
            PointerModeController.setAppMode(this, PointerAppMode.APP_MOUSE)
        }
        binding.cardModeSystemMouse.setOnClickListener {
            PointerModeController.setAppMode(this, PointerAppMode.SYSTEM_MOUSE)
        }

        // Pengaturan Mode Biasa
        updateNormalShowCursorSwitch(NormalModeSettings.showCursor.value)
        binding.switchNormalShowCursor.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingNormalShowCursorSwitch) return@setOnCheckedChangeListener
            NormalModeSettings.setShowCursor(this, isChecked)
        }

        binding.switchForceAccessibility.isChecked = BackendSelector.forceAccessibility.value
        binding.switchForceAccessibility.setOnCheckedChangeListener { _, isChecked ->
            BackendSelector.setForceAccessibility(this, isChecked)
        }

        // Pengaturan Mouse Bawaan Aplikasi
        updateAppMouseAppearanceUi()
        binding.cardAppCursorArrow.setOnClickListener {
            AppMouseSettings.setCursorStyle(this, AppCursorStyle.ARROW)
        }
        binding.cardAppCursorCircle.setOnClickListener {
            AppMouseSettings.setCursorStyle(this, AppCursorStyle.CIRCLE)
        }
        binding.cardAppColorWhite.setOnClickListener {
            AppMouseSettings.setCursorColor(this, AppCursorColor.WHITE)
        }
        binding.cardAppColorBlue.setOnClickListener {
            AppMouseSettings.setCursorColor(this, AppCursorColor.BLUE)
        }
        binding.cardAppColorGreen.setOnClickListener {
            AppMouseSettings.setCursorColor(this, AppCursorColor.GREEN)
        }
        binding.cardAppColorYellow.setOnClickListener {
            AppMouseSettings.setCursorColor(this, AppCursorColor.YELLOW)
        }
        binding.seekAppCursorSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sizePercent = AppMouseSettings.MIN_CURSOR_SIZE_PERCENT + progress
                binding.tvAppCursorSizeValue.text = getString(
                    R.string.app_mouse_cursor_size_value,
                    sizePercent
                )
                if (fromUser) {
                    AppMouseSettings.setCursorSizePercent(this@MainActivity, sizePercent)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
        binding.switchHoverRealtime.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingHoverRealtimeSwitch) return@setOnCheckedChangeListener
            HoverRealtimeSettings.set(this, isChecked)
        }

        updateClickModeSelection(ClickModeSettings.read(this))
        binding.cardClickModeBalanced.setOnClickListener {
            ClickModeSettings.set(this, ClickMode.SEIMBANG)
        }
        binding.cardClickModeFast.setOnClickListener {
            ClickModeSettings.set(this, ClickMode.CEPAT)
        }

        // Pengaturan Umum
        updateShakeToStopSwitch(GeneralAppSettings.shakeToStopEnabled.value)
        binding.switchShakeToStop.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingShakeToStopSwitch) return@setOnCheckedChangeListener
            GeneralAppSettings.setShakeToStopEnabled(this, isChecked)
        }

        updateThemeSelectionUi(GeneralAppSettings.themeMode.value)
        binding.cardThemeSystem.setOnClickListener {
            GeneralAppSettings.setThemeMode(this, AppThemeMode.SYSTEM)
        }
        binding.cardThemeLight.setOnClickListener {
            GeneralAppSettings.setThemeMode(this, AppThemeMode.LIGHT)
        }
        binding.cardThemeDark.setOnClickListener {
            GeneralAppSettings.setThemeMode(this, AppThemeMode.DARK)
        }

        binding.btnToggleController.setOnClickListener {
            if (ControllerStateController.isManualControllerOn.value) {
                ControllerService.turnControllerOff(this)
            } else {
                startControllerAction(PendingStartTarget.CONTROLLER_ON)
            }
        }

        binding.btnEditController.setOnClickListener {
            if (ControllerStateController.isEditMode.value) {
                ControllerService.exitEditMode(this)
            } else {
                startControllerAction(PendingStartTarget.CONTROLLER_EDIT)
            }
        }

        updateCameraSensitivityUi(ControllerConfigStore.cameraSensitivity.value)
        binding.seekCameraSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sens = ControllerConfigStore.MIN_CAMERA_SENSITIVITY + progress * 0.1f
                binding.tvCameraSensitivityValue.text = String.format(
                    Locale.US,
                    getString(R.string.controller_camera_sensitivity_value),
                    sens
                )
                if (fromUser) {
                    ControllerConfigStore.setCameraSensitivity(this@MainActivity, sens)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        updateButtonScaleUi(ControllerConfigStore.buttonScalePercent.value)
        binding.seekButtonScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scalePercent = ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT + progress
                binding.tvButtonScaleValue.text = getString(
                    R.string.controller_button_scale_value,
                    scalePercent
                )
                if (fromUser) {
                    ControllerConfigStore.setButtonScalePercent(this@MainActivity, scalePercent)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        updateHideControllerSwitch(ControllerConfigStore.hideFromRecording.value)
        binding.switchHideControllerFromRecording.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingHideControllerSwitch) return@setOnCheckedChangeListener
            ControllerConfigStore.setHideFromRecording(this, isChecked)
        }

        updateUhidConnectionMethodUi(
            ControllerConfigStore.uhidConnectionPreference.value,
            ControllerConfigStore.rememberedUhidAutoMethod.value
        )
        binding.cardConnModeAuto.setOnClickListener {
            ControllerConfigStore.setUhidConnectionPreference(this, UhidConnectionPreference.AUTO)
        }
        binding.cardConnModeUserService.setOnClickListener {
            ControllerConfigStore.setUhidConnectionPreference(this, UhidConnectionPreference.USER_SERVICE)
        }
        binding.cardConnModeHelper.setOnClickListener {
            ControllerConfigStore.setUhidConnectionPreference(this, UhidConnectionPreference.HELPER)
        }

        binding.btnWarningEnterEditMode.setOnClickListener {
            startControllerAction(PendingStartTarget.CONTROLLER_EDIT)
        }

        binding.btnWarningRestoreEditButton.setOnClickListener {
            if (ControllerConfigStore.restoreEditButton(this)) {
                Toast.makeText(this, "Tombol Edit dipulihkan", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnControllerOpenAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Logger.log("Main", "Membuka Pengaturan Aksesibilitas dari kartu Controller.")
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "Gagal membuka pengaturan aksesibilitas: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        updateUhidClickModeUi(ControllerConfigStore.uhidClickMode.value)
        binding.cardUhidClickDoubleTap.setOnClickListener {
            ControllerConfigStore.setUhidClickMode(this, UhidClickMode.DOUBLE_TAP)
        }
        binding.cardUhidClickInstant.setOnClickListener {
            ControllerConfigStore.setUhidClickMode(this, UhidClickMode.INSTANT)
        }

        updateUhidDoubleTapWaitUi(ControllerConfigStore.uhidDoubleTapWaitMs.value)
        binding.seekUhidDoubleTapWait.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val waitMs = ControllerConfigStore.MIN_UHID_DOUBLE_TAP_WAIT_MS + (progress * 10)
                binding.tvUhidDoubleTapWaitValue.text = getString(
                    R.string.controller_double_tap_wait_value,
                    waitMs
                )
                if (fromUser) {
                    ControllerConfigStore.setUhidDoubleTapWaitMs(this@MainActivity, waitMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        updateSystemTouchLockSwitch(ControllerConfigStore.systemTouchLockEnabled.value)
        binding.switchSystemTouchLock.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSystemTouchLockSwitch) return@setOnCheckedChangeListener
            ControllerConfigStore.setSystemTouchLockEnabled(this, isChecked)
        }

        updateForwardKeyboardSwitch(ControllerConfigStore.systemTouchLockForwardKeyboard.value)
        binding.switchTouchLockForwardKeyboard.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingForwardKeyboardSwitch) return@setOnCheckedChangeListener
            ControllerConfigStore.setSystemTouchLockForwardKeyboard(this, isChecked)
        }

        updateForwardEdgesSwitch(ControllerConfigStore.systemTouchLockForwardEdges.value)
        binding.switchTouchLockForwardEdges.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingForwardEdgesSwitch) return@setOnCheckedChangeListener
            ControllerConfigStore.setSystemTouchLockForwardEdges(this, isChecked)
        }

        updateTouchLockEdgeWidthUi(ControllerConfigStore.systemTouchLockEdgeWidthDp.value)
        binding.seekTouchLockEdgeWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val widthDp = ControllerConfigStore.MIN_TOUCH_LOCK_EDGE_WIDTH_DP + progress
                binding.tvTouchLockEdgeWidthValue.text = getString(
                    R.string.system_mouse_touch_lock_edge_width_value,
                    widthDp
                )
                if (fromUser) {
                    ControllerConfigStore.setSystemTouchLockEdgeWidthDp(this@MainActivity, widthDp)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun startControllerAction(target: PendingStartTarget) {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null

        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Mohon berikan izin 'Tampil di atas aplikasi lain' terlebih dahulu",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pendingStartTarget = target
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        when (target) {
            PendingStartTarget.CONTROLLER_ON -> ControllerService.turnControllerOn(this)
            PendingStartTarget.CONTROLLER_EDIT -> ControllerService.enterEditMode(this)
            else -> Unit
        }
    }

    private fun startPointer() {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null

        // 1. Cek izin overlay (tidak dibutuhkan jika service aksesibilitas tersambung)
        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Mohon berikan izin 'Tampil di atas aplikasi lain' terlebih dahulu",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        // 2. Cek izin POST_NOTIFICATIONS untuk Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pendingStartTarget = PendingStartTarget.POINTER
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        startPointerServiceInternal()
    }

    private fun startPointerServiceInternal() {
        try {
            val intent = Intent(this, PointerService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Logger.log("Main", "Memulai PointerService...")
            Toast.makeText(this, "Pointer Service dimulai", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Logger.log("Main", "Gagal memulai PointerService: ${t.message}")
            Toast.makeText(this, "Gagal memulai pointer: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPointer() {
        try {
            val intent = Intent(this, PointerService::class.java)
            stopService(intent)
            Logger.log("Main", "Menghentikan PointerService...")
            Toast.makeText(this, "Pointer Service dihentikan", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Logger.log("Main", "Gagal menghentikan PointerService: ${t.message}")
        }
    }

    private fun observePointerAndAccessibilityState() {
        lifecycleScope.launch {
            PointerServiceController.isServiceRunning.collect { isRunning ->
                if (isRunning) {
                    binding.tvPointerServiceStatus.text = getString(R.string.status_active_running)
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                    binding.tvPointerServiceStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.oneui_chip_green_text)
                    )
                    binding.btnTogglePointer.text = getString(R.string.action_stop_pointer)
                } else {
                    binding.tvPointerServiceStatus.text = getString(R.string.status_not_active)
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                    binding.tvPointerServiceStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.oneui_chip_red_text)
                    )
                    binding.btnTogglePointer.text = getString(R.string.action_start_pointer)
                }
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            KeyboardDetector.isServiceConnected.collect {
                updateAccessibilityStatus()
            }
        }

        lifecycleScope.launch {
            BackendSelector.activeBackend.collect { backend ->
                updateBackendStatusDisplay(backend)
            }
        }

        lifecycleScope.launch {
            PointerService.windowTypeStatus.collect { statusText ->
                updateWindowTypeDisplay(statusText)
            }
        }

        lifecycleScope.launch {
            PointerModeController.appMode.collect { appMode ->
                updateModeSelection(appMode)
            }
        }

        lifecycleScope.launch {
            NormalModeSettings.showCursor.collect { enabled ->
                updateNormalShowCursorSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            AppMouseSettings.cursorStyle.collect {
                updateAppMouseAppearanceUi()
            }
        }

        lifecycleScope.launch {
            AppMouseSettings.cursorColor.collect {
                updateAppMouseAppearanceUi()
            }
        }

        lifecycleScope.launch {
            AppMouseSettings.cursorSizePercent.collect {
                updateAppMouseAppearanceUi()
            }
        }

        lifecycleScope.launch {
            GeneralAppSettings.shakeToStopEnabled.collect { enabled ->
                updateShakeToStopSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            GeneralAppSettings.themeMode.collect { mode ->
                updateThemeSelectionUi(mode)
            }
        }

        lifecycleScope.launch {
            HoverRealtimeSettings.hoverRealtime.collect { enabled ->
                updateHoverRealtimeSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ClickModeSettings.clickMode.collect { clickMode ->
                updateClickModeSelection(clickMode)
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isControllerOn.collect {
                updateControllerUi()
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isManualControllerOn.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isAutoStandbyActive.collect {
                updateControllerUi()
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isAutoPaused.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.activeAutoGroupId.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isEditMode.collect {
                updateControllerUi()
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isUhidHardwareReady.collect {
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.inputModeLabel.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.cameraSensitivity.collect { sens ->
                updateCameraSensitivityUi(sens)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.buttonScalePercent.collect { scalePercent ->
                updateButtonScaleUi(scalePercent)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.hideFromRecording.collect { enabled ->
                updateHideControllerSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ControllerStateController.activeUhidMethod.collect { method ->
                updateUhidConnectionStatusDisplay(method)
            }
        }

        lifecycleScope.launch {
            ControllerStateController.helperErrorMessage.collect { errMsg ->
                updateHelperErrorUi(errMsg)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.uhidConnectionPreference.collect { pref ->
                updateUhidConnectionMethodUi(
                    pref,
                    ControllerConfigStore.rememberedUhidAutoMethod.value
                )
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.rememberedUhidAutoMethod.collect { remembered ->
                updateUhidConnectionMethodUi(
                    ControllerConfigStore.uhidConnectionPreference.value,
                    remembered
                )
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.buttons.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.activeLayoutDisplayName.collect { layoutName ->
                binding.tvControllerActiveLayout.text = layoutName
            }
        }

        lifecycleScope.launch {
            AppGroupStore.groups.collect { groups ->
                val appCount = groups.sumOf { it.packageNames.size }
                binding.tvApplicationsSubtitle.text =
                    "${groups.size} kelompok • $appCount aplikasi terpilih"
                updateControllerUi()
                updateModeWarnings()
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.uhidClickMode.collect { mode ->
                updateUhidClickModeUi(mode)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.uhidDoubleTapWaitMs.collect { waitMs ->
                updateUhidDoubleTapWaitUi(waitMs)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.systemTouchLockEnabled.collect { enabled ->
                updateSystemTouchLockSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.systemTouchLockForwardKeyboard.collect { enabled ->
                updateForwardKeyboardSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.systemTouchLockForwardEdges.collect { enabled ->
                updateForwardEdgesSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.systemTouchLockEdgeWidthDp.collect { widthDp ->
                updateTouchLockEdgeWidthUi(widthDp)
            }
        }
    }

    private fun updateUhidClickModeUi(mode: UhidClickMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = ContextCompat.getColor(this, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = ContextCompat.getColor(this, R.color.oneui_text_primary)

        val isInstant = (mode == UhidClickMode.INSTANT)
        binding.cardUhidClickDoubleTap.setCardBackgroundColor(if (!isInstant) selectedBg else unselectedBg)
        binding.tvUhidClickDoubleTap.setTextColor(if (!isInstant) selectedText else unselectedText)
        binding.cardUhidClickDoubleTap.isSelected = !isInstant

        binding.cardUhidClickInstant.setCardBackgroundColor(if (isInstant) selectedBg else unselectedBg)
        binding.tvUhidClickInstant.setTextColor(if (isInstant) selectedText else unselectedText)
        binding.cardUhidClickInstant.isSelected = isInstant

        binding.layoutUhidDoubleTapWait.visibility = if (isInstant) View.GONE else View.VISIBLE
    }

    private fun updateUhidDoubleTapWaitUi(waitMs: Int) {
        val progress = ((waitMs - ControllerConfigStore.MIN_UHID_DOUBLE_TAP_WAIT_MS) / 10)
            .coerceIn(0, 18)
        if (binding.seekUhidDoubleTapWait.progress != progress) {
            binding.seekUhidDoubleTapWait.progress = progress
        }
        binding.tvUhidDoubleTapWaitValue.text = getString(
            R.string.controller_double_tap_wait_value,
            waitMs
        )
    }

    private fun updateCameraSensitivityUi(sensitivity: Float) {
        val progress = ((sensitivity - ControllerConfigStore.MIN_CAMERA_SENSITIVITY) / 0.1f)
            .roundToInt()
            .coerceIn(0, 28)
        if (binding.seekCameraSensitivity.progress != progress) {
            binding.seekCameraSensitivity.progress = progress
        }
        binding.tvCameraSensitivityValue.text = String.format(
            Locale.US,
            getString(R.string.controller_camera_sensitivity_value),
            sensitivity
        )
    }

    private fun updateButtonScaleUi(scalePercent: Int) {
        val maxProgress =
            ControllerConfigStore.MAX_BUTTON_SCALE_PERCENT - ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT
        val progress = (scalePercent - ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT)
            .coerceIn(0, maxProgress)
        if (binding.seekButtonScale.progress != progress) {
            binding.seekButtonScale.progress = progress
        }
        binding.tvButtonScaleValue.text = getString(
            R.string.controller_button_scale_value,
            ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT + progress
        )
    }

    private fun updateHideControllerSwitch(enabled: Boolean) {
        isUpdatingHideControllerSwitch = true
        binding.switchHideControllerFromRecording.isChecked = enabled
        isUpdatingHideControllerSwitch = false
    }

    private fun updateUhidConnectionStatusDisplay(method: UhidActiveMethod) {
        when (method) {
            UhidActiveMethod.USER_SERVICE -> {
                binding.tvUhidConnectionStatus.text = getString(R.string.uhid_connection_userservice)
                binding.tvUhidConnectionStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvUhidConnectionStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_green_text)
                )
            }
            UhidActiveMethod.HELPER -> {
                binding.tvUhidConnectionStatus.text = getString(R.string.uhid_connection_helper)
                binding.tvUhidConnectionStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvUhidConnectionStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_green_text)
                )
            }
            UhidActiveMethod.NONE -> {
                binding.tvUhidConnectionStatus.text = getString(R.string.status_not_active)
                binding.tvUhidConnectionStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvUhidConnectionStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_red_text)
                )
            }
        }
    }

    private fun updateHelperErrorUi(errorMessage: String?) {
        val clean = errorMessage?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            binding.layoutHelperErrorBanner.visibility = View.VISIBLE
            binding.tvHelperErrorReason.text = clean
            binding.tvConnMethodHelperError.visibility = View.VISIBLE
            binding.tvConnMethodHelperError.text = getString(R.string.helper_error_inline_prefix, clean)
        } else {
            binding.layoutHelperErrorBanner.visibility = View.GONE
            binding.tvHelperErrorReason.text = ""
            binding.tvConnMethodHelperError.visibility = View.GONE
            binding.tvConnMethodHelperError.text = ""
        }
    }

    private fun updateUhidConnectionMethodUi(
        preference: UhidConnectionPreference,
        rememberedMethod: UhidActiveMethod
    ) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = resolveThemeAttrColor(R.attr.oneUiModeUnselectedColor, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = resolveThemeAttrColor(R.attr.oneUiTextPrimary, R.color.oneui_text_primary)

        fun applyChip(
            card: com.google.android.material.card.MaterialCardView,
            tv: android.widget.TextView,
            target: UhidConnectionPreference
        ) {
            val active = (preference == target)
            card.setCardBackgroundColor(if (active) selectedBg else unselectedBg)
            tv.setTextColor(if (active) selectedText else unselectedText)
            card.isSelected = active
        }

        applyChip(binding.cardConnModeAuto, binding.tvConnModeAuto, UhidConnectionPreference.AUTO)
        applyChip(binding.cardConnModeUserService, binding.tvConnModeUserService, UhidConnectionPreference.USER_SERVICE)
        applyChip(binding.cardConnModeHelper, binding.tvConnModeHelper, UhidConnectionPreference.HELPER)

        if (preference == UhidConnectionPreference.AUTO && rememberedMethod != UhidActiveMethod.NONE) {
            val methodName = if (rememberedMethod == UhidActiveMethod.HELPER) {
                getString(R.string.uhid_connection_helper)
            } else {
                getString(R.string.uhid_connection_userservice)
            }
            binding.tvConnMethodRemembered.text = getString(
                R.string.controller_connection_auto_remembered,
                methodName
            )
            binding.tvConnMethodRemembered.visibility = View.VISIBLE
        } else {
            binding.tvConnMethodRemembered.visibility = View.GONE
        }
    }

    private fun updateControllerUi() {
        val isManualOn = ControllerStateController.isManualControllerOn.value
        val isShown = ControllerStateController.isControllerOn.value
        val isEdit = ControllerStateController.isEditMode.value
        val isAutoStandby = ControllerStateController.isAutoStandbyActive.value ||
            AppGroupStore.hasStandbyEligibleGroup()
        val isAutoPaused = ControllerStateController.isAutoPaused.value
        val statusLabel = ControllerStateController.inputModeLabel.value

        binding.btnToggleController.text = getString(
            if (isManualOn) R.string.action_controller_off else R.string.action_controller_on
        )
        binding.btnEditController.text = getString(
            if (isEdit) R.string.action_controller_edit_done else R.string.action_controller_edit
        )

        val missingEdit = isShown && !ControllerConfigStore.hasEditButton(ControllerConfigStore.buttons.value)
        binding.layoutControllerNoEditWarning.visibility = if (missingEdit) View.VISIBLE else View.GONE

        when {
            isEdit -> {
                binding.tvControllerStatus.text = statusLabel
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_warn)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_warn_text)
                )
            }
            isShown -> {
                binding.tvControllerStatus.text = statusLabel
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_green_text)
                )
            }
            isAutoStandby && isAutoPaused -> {
                binding.tvControllerStatus.text = getString(R.string.controller_status_auto_paused)
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_warn)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_warn_text)
                )
            }
            isAutoStandby -> {
                binding.tvControllerStatus.text = getString(R.string.controller_status_standby)
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_green_text)
                )
            }
            else -> {
                binding.tvControllerStatus.text = getString(R.string.status_controller_off)
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_red_text)
                )
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    }

    private fun resolveThemeAttrColor(attrResId: Int, fallbackColorRes: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attrResId, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
        } else {
            ContextCompat.getColor(this, fallbackColorRes)
        }
    }

    private fun updateModeSelection(appMode: PointerAppMode) {
        val activeBg = ContextCompat.getColor(this, R.color.oneui_primary_container)
        val inactiveBg = resolveThemeAttrColor(R.attr.oneUiCardColor, R.color.oneui_card)
        val activeStrokeColor = ContextCompat.getColor(this, R.color.oneui_primary)
        val inactiveStrokeColor = resolveThemeAttrColor(R.attr.oneUiDividerColor, R.color.oneui_divider)
        val activeIconTint = ContextCompat.getColor(this, R.color.oneui_primary)
        val inactiveIconTint = resolveThemeAttrColor(R.attr.oneUiTextSecondary, R.color.oneui_text_secondary)
        val activeStrokePx = dpToPx(2)
        val inactiveStrokePx = dpToPx(1)

        fun applyCardState(
            card: com.google.android.material.card.MaterialCardView,
            icon: android.widget.ImageView,
            activeBadge: android.widget.TextView,
            isActive: Boolean
        ) {
            card.setCardBackgroundColor(if (isActive) activeBg else inactiveBg)
            card.strokeColor = if (isActive) activeStrokeColor else inactiveStrokeColor
            card.strokeWidth = if (isActive) activeStrokePx else inactiveStrokePx
            card.isSelected = isActive
            icon.setColorFilter(if (isActive) activeIconTint else inactiveIconTint)
            activeBadge.visibility = if (isActive) View.VISIBLE else View.INVISIBLE
        }

        applyCardState(
            binding.cardModeNormal,
            binding.ivModeNormalIcon,
            binding.tvModeNormalActiveBadge,
            appMode == PointerAppMode.NORMAL
        )
        applyCardState(
            binding.cardModeAppMouse,
            binding.ivModeAppMouseIcon,
            binding.tvModeAppMouseActiveBadge,
            appMode == PointerAppMode.APP_MOUSE
        )
        applyCardState(
            binding.cardModeSystemMouse,
            binding.ivModeSystemMouseIcon,
            binding.tvModeSystemMouseActiveBadge,
            appMode == PointerAppMode.SYSTEM_MOUSE
        )

        binding.layoutSettingsNormal.visibility =
            if (appMode == PointerAppMode.NORMAL) View.VISIBLE else View.GONE
        binding.layoutSettingsAppMouse.visibility =
            if (appMode == PointerAppMode.APP_MOUSE) View.VISIBLE else View.GONE
        binding.layoutSettingsSystemMouse.visibility =
            if (appMode == PointerAppMode.SYSTEM_MOUSE) View.VISIBLE else View.GONE

        updateModeWarnings(appMode)
    }

    private fun updateModeWarnings(appMode: PointerAppMode = PointerModeController.appMode.value) {
        val shizukuReady = PointerModeController.isShizukuReady()
        val pointerRunning = PointerServiceController.isServiceRunning.value
        val uhidReady = ControllerStateController.isUhidHardwareReady.value
        val hasStandbyGroup = AppGroupStore.hasStandbyEligibleGroup() ||
            ControllerStateController.isAutoStandbyActive.value
        val isAccessibilityActive = isAccessibilityServiceEnabled()

        binding.tvSystemMouseCardWarning.visibility =
            if (appMode == PointerAppMode.SYSTEM_MOUSE && !uhidReady) View.VISIBLE else View.GONE

        binding.layoutSystemMouseUhidWarning.visibility =
            if (!uhidReady) View.VISIBLE else View.GONE
        binding.tvSystemMouseUhidWarning.text = when {
            !shizukuReady -> getString(R.string.system_mouse_uhid_warn_no_shizuku)
            !pointerRunning -> getString(R.string.system_mouse_uhid_warn_pointer_stopped)
            else -> getString(R.string.system_mouse_uhid_warn_pending)
        }

        binding.tvAppMouseShizukuWarning.visibility =
            if (!shizukuReady) View.VISIBLE else View.GONE

        binding.layoutControllerAutoAccessibilityWarning.visibility =
            if (hasStandbyGroup && !isAccessibilityActive) View.VISIBLE else View.GONE
    }

    private fun updateNormalShowCursorSwitch(enabled: Boolean) {
        isUpdatingNormalShowCursorSwitch = true
        binding.switchNormalShowCursor.isChecked = enabled
        isUpdatingNormalShowCursorSwitch = false
    }

    private fun updateAppMouseAppearanceUi() {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = resolveThemeAttrColor(R.attr.oneUiModeUnselectedColor, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = resolveThemeAttrColor(R.attr.oneUiTextPrimary, R.color.oneui_text_primary)

        val style = AppMouseSettings.cursorStyle.value
        val isCircle = (style == AppCursorStyle.CIRCLE)
        binding.cardAppCursorArrow.setCardBackgroundColor(if (!isCircle) selectedBg else unselectedBg)
        binding.tvAppCursorArrow.setTextColor(if (!isCircle) selectedText else unselectedText)
        binding.cardAppCursorArrow.isSelected = !isCircle

        binding.cardAppCursorCircle.setCardBackgroundColor(if (isCircle) selectedBg else unselectedBg)
        binding.tvAppCursorCircle.setTextColor(if (isCircle) selectedText else unselectedText)
        binding.cardAppCursorCircle.isSelected = isCircle

        val color = AppMouseSettings.cursorColor.value
        fun applyColorChip(
            card: com.google.android.material.card.MaterialCardView,
            tv: android.widget.TextView,
            target: AppCursorColor
        ) {
            val active = (color == target)
            card.setCardBackgroundColor(if (active) selectedBg else unselectedBg)
            tv.setTextColor(if (active) selectedText else unselectedText)
            card.isSelected = active
        }
        applyColorChip(binding.cardAppColorWhite, binding.tvAppColorWhite, AppCursorColor.WHITE)
        applyColorChip(binding.cardAppColorBlue, binding.tvAppColorBlue, AppCursorColor.BLUE)
        applyColorChip(binding.cardAppColorGreen, binding.tvAppColorGreen, AppCursorColor.GREEN)
        applyColorChip(binding.cardAppColorYellow, binding.tvAppColorYellow, AppCursorColor.YELLOW)

        val sizePercent = AppMouseSettings.cursorSizePercent.value
        val maxProgress = AppMouseSettings.MAX_CURSOR_SIZE_PERCENT - AppMouseSettings.MIN_CURSOR_SIZE_PERCENT
        val progress = (sizePercent - AppMouseSettings.MIN_CURSOR_SIZE_PERCENT).coerceIn(0, maxProgress)
        if (binding.seekAppCursorSize.progress != progress) {
            binding.seekAppCursorSize.progress = progress
        }
        binding.tvAppCursorSizeValue.text = getString(
            R.string.app_mouse_cursor_size_value,
            AppMouseSettings.MIN_CURSOR_SIZE_PERCENT + progress
        )
    }

    private fun updateShakeToStopSwitch(enabled: Boolean) {
        isUpdatingShakeToStopSwitch = true
        binding.switchShakeToStop.isChecked = enabled
        isUpdatingShakeToStopSwitch = false
    }

    private fun updateThemeSelectionUi(themeMode: AppThemeMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = resolveThemeAttrColor(R.attr.oneUiModeUnselectedColor, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = resolveThemeAttrColor(R.attr.oneUiTextPrimary, R.color.oneui_text_primary)

        fun applyThemeChip(
            card: com.google.android.material.card.MaterialCardView,
            tv: android.widget.TextView,
            target: AppThemeMode
        ) {
            val active = (themeMode == target)
            card.setCardBackgroundColor(if (active) selectedBg else unselectedBg)
            tv.setTextColor(if (active) selectedText else unselectedText)
            card.isSelected = active
        }

        applyThemeChip(binding.cardThemeSystem, binding.tvThemeSystem, AppThemeMode.SYSTEM)
        applyThemeChip(binding.cardThemeLight, binding.tvThemeLight, AppThemeMode.LIGHT)
        applyThemeChip(binding.cardThemeDark, binding.tvThemeDark, AppThemeMode.DARK)
    }

    private fun updateClickModeSelection(clickMode: ClickMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = ContextCompat.getColor(this, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = ContextCompat.getColor(this, R.color.oneui_text_primary)

        val isFast = (clickMode == ClickMode.CEPAT)
        binding.cardClickModeBalanced.setCardBackgroundColor(if (!isFast) selectedBg else unselectedBg)
        binding.tvClickModeBalanced.setTextColor(if (!isFast) selectedText else unselectedText)
        binding.cardClickModeBalanced.isSelected = !isFast

        binding.cardClickModeFast.setCardBackgroundColor(if (isFast) selectedBg else unselectedBg)
        binding.tvClickModeFast.setTextColor(if (isFast) selectedText else unselectedText)
        binding.cardClickModeFast.isSelected = isFast
    }

    private fun updateHoverRealtimeSwitch(enabled: Boolean) {
        isUpdatingHoverRealtimeSwitch = true
        binding.switchHoverRealtime.isChecked = enabled
        isUpdatingHoverRealtimeSwitch = false
    }

    private fun updateSystemTouchLockSwitch(enabled: Boolean) {
        isUpdatingSystemTouchLockSwitch = true
        binding.switchSystemTouchLock.isChecked = enabled
        isUpdatingSystemTouchLockSwitch = false
    }

    private fun updateForwardKeyboardSwitch(enabled: Boolean) {
        isUpdatingForwardKeyboardSwitch = true
        binding.switchTouchLockForwardKeyboard.isChecked = enabled
        isUpdatingForwardKeyboardSwitch = false
    }

    private fun updateForwardEdgesSwitch(enabled: Boolean) {
        isUpdatingForwardEdgesSwitch = true
        binding.switchTouchLockForwardEdges.isChecked = enabled
        isUpdatingForwardEdgesSwitch = false
        binding.layoutTouchLockEdgeWidth.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun updateTouchLockEdgeWidthUi(widthDp: Int) {
        val maxProgress =
            ControllerConfigStore.MAX_TOUCH_LOCK_EDGE_WIDTH_DP - ControllerConfigStore.MIN_TOUCH_LOCK_EDGE_WIDTH_DP
        val progress = (widthDp - ControllerConfigStore.MIN_TOUCH_LOCK_EDGE_WIDTH_DP)
            .coerceIn(0, maxProgress)
        if (binding.seekTouchLockEdgeWidth.progress != progress) {
            binding.seekTouchLockEdgeWidth.progress = progress
        }
        binding.tvTouchLockEdgeWidthValue.text = getString(
            R.string.system_mouse_touch_lock_edge_width_value,
            ControllerConfigStore.MIN_TOUCH_LOCK_EDGE_WIDTH_DP + progress
        )
    }

    private fun updateBackendStatusDisplay(backend: InputBackend?) {
        val label = backend?.name ?: getString(R.string.status_none)
        binding.tvActiveBackend.text = label
        if (backend != null) {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }
    }

    private fun updateWindowTypeDisplay(statusText: String) {
        binding.tvWindowType.text = statusText
        when {
            statusText.startsWith("ACCESSIBILITY_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
            }
            statusText.startsWith("APPLICATION_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_warn)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_warn_text))
            }
            else -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
            }
        }
    }

    private fun updateAccessibilityStatus() {
        val isEnabled = isAccessibilityServiceEnabled()
        if (isEnabled) {
            binding.tvAccessibilityStatus.text = getString(R.string.status_accessibility_active)
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvAccessibilityStatus.text = getString(R.string.status_accessibility_inactive)
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }
        BackendSelector.evaluate()
        updateModeWarnings()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (KeyboardDetector.isServiceConnected.value) return true
        val expectedComponentName = ComponentName(this, KeyboardAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServices)
        while (colonSplitter.hasNext()) {
            val componentNameString = colonSplitter.next()
            val enabledComponent = ComponentName.unflattenFromString(componentNameString)
            if (enabledComponent != null && enabledComponent == expectedComponentName) {
                return true
            }
        }
        return false
    }
}
