package com.sanny.pointertest

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sanny.pointertest.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_POINTER_FROM_TILE = "com.sanny.pointertest.EXTRA_START_POINTER_FROM_TILE"
        const val logMaxLines: Int = 20_000
        const val logVisibleLines: Int = 200
        const val logFlushIntervalMs: Long = 500L
        const val logStatsIntervalMs: Long = 10_000L
    }

    private lateinit var binding: ActivityMainBinding
    private var countdownJob: Job? = null
    private val SHIZUKU_REQ_CODE = 1001
    private var isUpdatingMouseModeSwitch = false
    private var isUpdatingHoverRealtimeSwitch = false

    private val logBuffer = ArrayDeque<String>()
    private val pendingLogQueue = ConcurrentLinkedQueue<String>()
    private val pendingLogQueueCount = AtomicInteger(0)
    private val logConsoleHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var isLogConsoleVisible = false
    private var isLogFlushScheduled = false
    private var isLogStatsScheduled = false
    private var consoleFlushCount = 0
    private var consoleFlushTotalNs = 0L
    private var consoleFlushMaxNs = 0L
    private val consoleMaxQueueSeen = AtomicInteger(0)

    private val logFlushRunnable = object : Runnable {
        override fun run() {
            isLogFlushScheduled = false
            if (!isLogConsoleVisible || isDestroyed || isFinishing) return
            flushLogQueueToConsole(forceRefresh = false)
            if (isLogConsoleVisible) {
                scheduleNextLogFlush()
            }
        }
    }

    private val logStatsRunnable = object : Runnable {
        override fun run() {
            isLogStatsScheduled = false
            if (!isLogConsoleVisible || isDestroyed || isFinishing) return
            val flushes = consoleFlushCount
            val avgMs = if (flushes > 0) (consoleFlushTotalNs / 1_000_000.0) / flushes else 0.0
            val maxMs = if (flushes > 0) consoleFlushMaxNs / 1_000_000.0 else 0.0
            val bufferLines = logBuffer.size
            val maxQueue = maxOf(consoleMaxQueueSeen.getAndSet(0), pendingLogQueueCount.get())

            consoleFlushCount = 0
            consoleFlushTotalNs = 0L
            consoleFlushMaxNs = 0L

            Logger.log(
                "LogConsole",
                String.format(
                    Locale.US,
                    "flush=%d | %.2f/%.2f ms | barisBuffer=%d | antreanMaks=%d",
                    flushes,
                    avgMs,
                    maxMs,
                    bufferLines,
                    maxQueue
                )
            )
            if (isLogConsoleVisible) {
                scheduleNextLogStats()
            }
        }
    }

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

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Logger.log("Notification", "Izin POST_NOTIFICATIONS: ${if (isGranted) "Diberikan" else "Ditolak"}")
        if (isGranted) {
            startPointerServiceInternal()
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
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        BackendSelector.init(this)

        setupShizukuListeners()
        setupPointerServiceControls()
        setupDeviceInfo()
        setupCoordinateInputs()
        setupLogConsole()
        setupTestButtons()
        setupOverlayCallback()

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

    override fun onStart() {
        super.onStart()
        isLogConsoleVisible = true
        flushLogQueueToConsole(forceRefresh = true)
        scheduleNextLogFlush()
        scheduleNextLogStats()
    }

    override fun onResume() {
        super.onResume()
        updateShizukuStatus()
        updateOverlayButtonText()
        updateAccessibilityStatus()
        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
    }

    override fun onStop() {
        isLogConsoleVisible = false
        cancelLogConsoleCallbacks()
        drainPendingLogsToBuffer()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        isLogConsoleVisible = false
        cancelLogConsoleCallbacks()
        countdownJob?.cancel()
        removeShizukuListeners()
        Logger.setEntryListener(null, null)
        Logger.setListener(null)
        OverlayManager.onOverlayStateChanged = null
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
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
        } else {
            binding.tvShizukuRunning.text = "Tidak Berjalan"
            binding.tvShizukuRunning.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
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
            binding.tvShizukuPermission.text = "Diberikan"
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
            binding.btnRequestPermission.isEnabled = false
            binding.btnRequestPermission.text = "Izin Telah Diberikan"
        } else {
            binding.tvShizukuPermission.text = "Belum Diberikan"
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
            binding.btnRequestPermission.isEnabled = isPingSuccess
            binding.btnRequestPermission.text = "Minta Izin Shizuku"
        }

        Logger.log(
            "Status",
            "Shizuku: ${if (isPingSuccess) "Berjalan" else "Mati"} | Izin: ${if (hasPermission) "Diberikan" else "Belum"}"
        )
        BackendSelector.evaluate()
        if (!PointerServiceController.isServiceRunning.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !(isPingSuccess && hasPermission)
        ) {
            PointerModeController.forceReturnToNormalFromShizukuLoss()
        }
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
        binding.btnStartPointer.setOnClickListener {
            startPointer()
        }

        binding.btnStopPointer.setOnClickListener {
            stopPointer()
        }

        binding.btnOpenAccessibility.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                startActivity(intent)
                Logger.log("Main", "Membuka Pengaturan Aksesibilitas sistem.")
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal membuka pengaturan aksesibilitas: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchForceAccessibility.isChecked = BackendSelector.forceAccessibility.value
        binding.switchForceAccessibility.setOnCheckedChangeListener { _, isChecked ->
            BackendSelector.setForceAccessibility(this, isChecked)
        }

        updateMouseModeSwitch(PointerModeController.mode.value)
        binding.switchMouseMode.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingMouseModeSwitch) return@setOnCheckedChangeListener
            val target = if (isChecked) PointerMode.MOUSE else PointerMode.NORMAL
            val accepted = PointerModeController.setMode(this, target)
            if (!accepted) {
                updateMouseModeSwitch(PointerModeController.mode.value)
            }
        }

        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
        binding.switchHoverRealtime.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingHoverRealtimeSwitch) return@setOnCheckedChangeListener
            HoverRealtimeSettings.set(this, isChecked)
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
                    binding.tvPointerServiceStatus.text = "Aktif Berjalan"
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                    binding.tvPointerServiceStatus.setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.holo_green_dark))
                    binding.btnStartPointer.isEnabled = false
                    binding.btnStopPointer.isEnabled = true
                } else {
                    binding.tvPointerServiceStatus.text = "Tidak Aktif"
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                    binding.tvPointerServiceStatus.setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.holo_red_dark))
                    binding.btnStartPointer.isEnabled = true
                    binding.btnStopPointer.isEnabled = false
                }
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
            PointerModeController.mode.collect { mode ->
                updateMouseModeSwitch(mode)
            }
        }

        lifecycleScope.launch {
            HoverRealtimeSettings.hoverRealtime.collect { enabled ->
                updateHoverRealtimeSwitch(enabled)
            }
        }
    }

    private fun updateMouseModeSwitch(mode: PointerMode) {
        isUpdatingMouseModeSwitch = true
        binding.switchMouseMode.isChecked = (mode == PointerMode.MOUSE)
        isUpdatingMouseModeSwitch = false
    }

    private fun updateHoverRealtimeSwitch(enabled: Boolean) {
        isUpdatingHoverRealtimeSwitch = true
        binding.switchHoverRealtime.isChecked = enabled
        isUpdatingHoverRealtimeSwitch = false
    }

    private fun updateBackendStatusDisplay(backend: InputBackend?) {
        val label = backend?.name ?: "Tidak ada"
        binding.tvActiveBackend.text = label
        if (backend != null) {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
        } else {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
        }
    }

    private fun updateWindowTypeDisplay(statusText: String) {
        binding.tvWindowType.text = statusText
        when {
            statusText.startsWith("ACCESSIBILITY_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
            }
            statusText.startsWith("APPLICATION_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, android.R.color.holo_orange_dark))
            }
            else -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
            }
        }
    }

    private fun updateAccessibilityStatus() {
        val isEnabled = isAccessibilityServiceEnabled()
        if (isEnabled) {
            binding.tvAccessibilityStatus.text = "Aktif (Membaca IME)"
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
        } else {
            binding.tvAccessibilityStatus.text = "Belum Aktif"
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
        }
        BackendSelector.evaluate()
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

    // ==========================================
    // Device Info & Coordinate Setup
    // ==========================================

    private fun setupDeviceInfo() {
        val dm = resources.displayMetrics
        val widthPx = dm.widthPixels
        val heightPx = dm.heightPixels
        val density = dm.density
        val densityDpi = dm.densityDpi
        val widthDp = (widthPx / density).toInt()
        val heightDp = (heightPx / density).toInt()

        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        val rotationStr = when (rotation) {
            Surface.ROTATION_0 -> "0° (Tegak)"
            Surface.ROTATION_90 -> "90° (Lanskap)"
            Surface.ROTATION_180 -> "180°"
            Surface.ROTATION_270 -> "270° (Lanskap Terbalik)"
            else -> "$rotation"
        }

        val androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"

        val infoText = "Layar: ${widthPx}x${heightPx} px (${widthDp}x${heightDp} dp)\n" +
                "Density: ${densityDpi} dpi (x$density) | Rotasi: $rotationStr\n" +
                "Perangkat: $deviceModel | $androidVersion"

        binding.tvDeviceInfo.text = infoText
        Logger.log("DeviceInfo", "Ukuran Layar: ${widthPx}x${heightPx} px | Density: ${densityDpi} dpi | Rotasi: $rotationStr")
        Logger.log("DeviceInfo", "Sistem: $androidVersion | Perangkat: $deviceModel")
    }

    private fun setupCoordinateInputs() {
        val dm = resources.displayMetrics
        val centerX = dm.widthPixels / 2
        val centerY = dm.heightPixels / 2

        binding.etCoordX.setText(centerX.toString())
        binding.etCoordY.setText(centerY.toString())

        binding.btnResetCenter.setOnClickListener {
            val metrics = resources.displayMetrics
            binding.etCoordX.setText((metrics.widthPixels / 2).toString())
            binding.etCoordY.setText((metrics.heightPixels / 2).toString())
            Toast.makeText(this, "Koordinat direset ke tengah (${metrics.widthPixels / 2}, ${metrics.heightPixels / 2})", Toast.LENGTH_SHORT).show()
        }
    }

    private fun getTargetCoordinates(): Pair<Float, Float>? {
        val xStr = binding.etCoordX.text.toString().trim()
        val yStr = binding.etCoordY.text.toString().trim()
        val x = xStr.toFloatOrNull()
        val y = yStr.toFloatOrNull()
        if (x == null || y == null) {
            Toast.makeText(this, "Koordinat X atau Y tidak valid!", Toast.LENGTH_SHORT).show()
            return null
        }
        return Pair(x, y)
    }

    // ==========================================
    // BAGIAN 3: Countdown & Test Buttons
    // ==========================================

    private fun setupTestButtons() {
        binding.btnCancelCountdown.setOnClickListener {
            cancelCountdown("Dibatalkan pengguna")
        }

        binding.btnTestHover.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Hover Mouse (400px)") {
                executeMouseHover(coords.first, coords.second)
            }
        }

        binding.btnTestLeftClick.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik Kiri Mouse") {
                executeMouseLeftClick(coords.first, coords.second)
            }
        }

        binding.btnTestRightClick.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik Kanan Mouse") {
                executeMouseRightClick(coords.first, coords.second)
            }
        }

        binding.btnTestScrollUp.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Scroll Mouse Ke Atas (+)") {
                executeMouseScroll(coords.first, coords.second, 1.0f)
            }
        }

        binding.btnTestScrollDown.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Scroll Mouse Ke Bawah (-)") {
                executeMouseScroll(coords.first, coords.second, -1.0f)
            }
        }

        binding.btnTestTouchTap.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Tap Jari Touchscreen") {
                executeTouchTap(coords.first, coords.second)
            }
        }

        binding.btnTestTouchLongPress.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Long Press Jari (600ms)") {
                executeTouchLongPress(coords.first, coords.second)
            }
        }

        binding.btnTestOverlay.setOnClickListener {
            toggleOverlay()
        }

        // ==========================================
        // Varian Investigasi Klik Kiri (A - E)
        // ==========================================

        binding.btnVariantA.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian A") {
                executeVariantA(coords.first, coords.second)
            }
        }

        binding.btnVariantB.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian B") {
                executeVariantB(coords.first, coords.second)
            }
        }

        binding.btnVariantC.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian C") {
                executeVariantC(coords.first, coords.second)
            }
        }

        binding.btnVariantD.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian D") {
                executeVariantD(coords.first, coords.second)
            }
        }

        binding.btnVariantE.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian E") {
                executeVariantE(coords.first, coords.second)
            }
        }
    }

    private fun startCountdown(testName: String, action: suspend () -> Unit) {
        countdownJob?.cancel()

        binding.cardCountdown.visibility = View.VISIBLE
        Logger.log("Countdown", "Memulai hitung mundur 5 detik untuk: $testName")

        countdownJob = lifecycleScope.launch {
            try {
                for (sec in 5 downTo 1) {
                    binding.tvCountdown.text = "Menyuntik [$testName] dalam $sec detik... Beralih ke aplikasi target!"
                    Toast.makeText(
                        applicationContext,
                        "PointerTest: [$testName] dalam $sec detik...",
                        Toast.LENGTH_SHORT
                    ).show()
                    delay(1000L)
                }

                binding.tvCountdown.text = "Menyuntikkan [$testName] sekarang!"
                Toast.makeText(applicationContext, "PointerTest: Menyuntikkan [$testName] sekarang!", Toast.LENGTH_SHORT).show()
                delay(200L)

                binding.cardCountdown.visibility = View.GONE
                Logger.log("TestExec", "Mengeksekusi suntikan: $testName")

                withContext(Dispatchers.IO) {
                    action()
                }

                Toast.makeText(applicationContext, "PointerTest: Selesai [$testName]", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                Logger.log("Countdown", "Hitung mundur [$testName] dibatalkan.")
            } catch (t: Throwable) {
                Logger.log("TestExec", "Error eksekusi [$testName]: ${t.message}")
            } finally {
                binding.cardCountdown.visibility = View.GONE
            }
        }
    }

    private fun cancelCountdown(reason: String) {
        countdownJob?.cancel()
        binding.cardCountdown.visibility = View.GONE
        Logger.log("Countdown", "Hitung mundur dihentikan: $reason")
        Toast.makeText(this, "Hitung mundur dibatalkan", Toast.LENGTH_SHORT).show()
    }

    // ==========================================
    // Test Implementations
    // ==========================================

    private suspend fun executeMouseHover(startX: Float, startY: Float) {
        val totalDistance = 400f
        val durationMs = 2000L
        val steps = 80
        val stepInterval = durationMs / steps
        val stepDx = totalDistance / steps

        Logger.log("Hover", "Mulai hover mouse dari ($startX, $startY) sejauh +400px selama 2 detik")

        val enterEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_ENTER, startX, startY)
        EventInjector.injectEvent(enterEvent)
        enterEvent.recycle()

        for (i in 0..steps) {
            val curX = startX + (i * stepDx)
            val moveEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_MOVE, curX, startY)
            val result = EventInjector.injectEvent(moveEvent)
            moveEvent.recycle()
            if (!result.success && i == 0) {
                Logger.log("Hover", "Gagal pada suntikan pertama hover: ${result.details}")
            }
            delay(stepInterval)
        }

        val exitEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_EXIT, startX + totalDistance, startY)
        EventInjector.injectEvent(exitEvent)
        exitEvent.recycle()

        Logger.log("Hover", "Selesai hover mouse sejauh 400px (${steps} frame)")
    }

    private suspend fun executeMouseLeftClick(x: Float, y: Float) {
        Logger.log("LeftClick", "Menyuntik klik kiri mouse di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("LeftClick", "Hasil Klik Kiri: Down=${resDown.success}, Up=${resUp.success}")
    }

    private suspend fun executeVariantA(x: Float, y: Float) {
        Logger.log("VarianA", "=== Tes Klik Kiri Varian A (Tanpa setActionButton) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianA",
            "ACTION_DOWN: ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianA",
            "ACTION_UP: ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantB(x: Float, y: Float) {
        Logger.log("VarianB", "=== Tes Klik Kiri Varian B (HOVER_MOVE -> HOVER_EXIT -> Jeda 50ms -> DOWN/UP) ===")

        val hoverMoveEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_MOVE, x, y)
        val resHoverMove = EventInjector.injectEvent(hoverMoveEvent)
        hoverMoveEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_HOVER_MOVE: ${if (resHoverMove.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resHoverMove.details}"
        )

        val hoverExitEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_EXIT, x, y)
        val resHoverExit = EventInjector.injectEvent(hoverExitEvent)
        hoverExitEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_HOVER_EXIT: ${if (resHoverExit.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resHoverExit.details}"
        )

        delay(50L)

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_DOWN: ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_UP: ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantC(x: Float, y: Float) {
        Logger.log("VarianC", "=== Tes Klik Kiri Varian C (deviceId = -1 Virtual) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            deviceId = -1,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianC",
            "ACTION_DOWN (deviceId=-1): ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            deviceId = -1,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianC",
            "ACTION_UP (deviceId=-1): ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantD(x: Float, y: Float) {
        Logger.log("VarianD", "=== Tes Klik Kiri Varian D (setDisplayId(0) via Reflection) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val downSetDisplay = EventInjector.setDisplayId(downEvent, 0)
        Logger.log("VarianD", "Refleksi setDisplayId(0) pada DOWN: berhasil=$downSetDisplay")

        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianD",
            "ACTION_DOWN (displayId=0): ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val upSetDisplay = EventInjector.setDisplayId(upEvent, 0)
        Logger.log("VarianD", "Refleksi setDisplayId(0) pada UP: berhasil=$upSetDisplay")

        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianD",
            "ACTION_UP (displayId=0): ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private fun executeVariantE(x: Float, y: Float) {
        Logger.log("VarianE", "=== Tes Klik Kiri Varian E (Perintah Shell via Shizuku) ===")
        val cmd = "input mouse tap ${x.toInt()} ${y.toInt()}"
        Logger.log("VarianE", "Menjalankan perintah: '$cmd'")

        val (exitCode, output) = EventInjector.executeShellCommand(cmd)
        Logger.log("VarianE", "Hasil Eksekusi: Exit Code = $exitCode")
        Logger.log("VarianE", "Output:\n$output")
    }

    private suspend fun executeMouseRightClick(x: Float, y: Float) {
        Logger.log("RightClick", "Menyuntik klik kanan mouse di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_SECONDARY,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = downTime
        )
        EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        val pressEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_BUTTON_PRESS,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_SECONDARY,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = downTime + 10
        )
        EventInjector.injectEvent(pressEvent)
        pressEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()

        val releaseEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_BUTTON_RELEASE,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = upTime - 5
        )
        EventInjector.injectEvent(releaseEvent)
        releaseEvent.recycle()

        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("RightClick", "Hasil Klik Kanan lengkap selesai: Up=${resUp.success}")
    }

    private fun executeMouseScroll(x: Float, y: Float, scrollValue: Float) {
        Logger.log("Scroll", "Menyuntik scroll mouse di ($x, $y) dengan nilai AXIS_VSCROLL = $scrollValue")
        val scrollEvent = EventInjector.createMouseScrollEvent(x, y, scrollValue)
        val res = EventInjector.injectEvent(scrollEvent)
        scrollEvent.recycle()
        Logger.log("Scroll", "Hasil Scroll (VScroll=$scrollValue): ${res.details}")
    }

    private suspend fun executeTouchTap(x: Float, y: Float) {
        Logger.log("TouchTap", "Menyuntik tap jari di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_DOWN, x, y, downTime, downTime)
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_UP, x, y, downTime, upTime)
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("TouchTap", "Hasil Tap Jari: Down=${resDown.success}, Up=${resUp.success}")
    }

    private suspend fun executeTouchLongPress(x: Float, y: Float) {
        Logger.log("LongPress", "Menyuntik long press jari di ($x, $y) selama 600ms")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_DOWN, x, y, downTime, downTime)
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(600L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_UP, x, y, downTime, upTime)
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("LongPress", "Hasil Long Press Jari: Down=${resDown.success}, Up=${resUp.success}")
    }

    private fun toggleOverlay() {
        if (OverlayManager.isOverlayShowing) {
            OverlayManager.hideOverlay()
            updateOverlayButtonText()
            Toast.makeText(this, "Overlay ditutup", Toast.LENGTH_SHORT).show()
        } else {
            if (!OverlayManager.canDrawOverlays(this)) {
                Logger.log("Overlay", "Membuka halaman pengaturan izin tampil di atas aplikasi lain...")
                Toast.makeText(this, "Mohon berikan izin 'Tampil di atas aplikasi lain'", Toast.LENGTH_LONG).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            } else {
                OverlayManager.showOverlay(this)
                updateOverlayButtonText()
                Toast.makeText(this, "Overlay aktif! Sentuhan & IME akan dicatat.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupOverlayCallback() {
        OverlayManager.onOverlayStateChanged = {
            runOnUiThread {
                updateOverlayButtonText()
            }
        }
    }

    private fun updateOverlayButtonText() {
        if (OverlayManager.isOverlayShowing) {
            binding.btnTestOverlay.text = "7. Sembunyikan Overlay Tes"
        } else {
            binding.btnTestOverlay.text = "7. Buka Overlay Tes"
        }
    }

    // ==========================================
    // Log Console Setup
    // ==========================================

    private fun enqueueLogLine(line: String) {
        pendingLogQueue.add(line)
        val qSize = pendingLogQueueCount.incrementAndGet()
        while (true) {
            val prev = consoleMaxQueueSeen.get()
            if (qSize <= prev || consoleMaxQueueSeen.compareAndSet(prev, qSize)) break
        }
        if (!isLogConsoleVisible && qSize > logMaxLines) {
            if (pendingLogQueue.poll() != null) {
                pendingLogQueueCount.decrementAndGet()
            }
        }
    }

    private fun scheduleNextLogFlush() {
        if (!isLogConsoleVisible || isLogFlushScheduled) return
        isLogFlushScheduled = true
        logConsoleHandler.postDelayed(logFlushRunnable, logFlushIntervalMs)
    }

    private fun scheduleNextLogStats() {
        if (!isLogConsoleVisible || isLogStatsScheduled) return
        isLogStatsScheduled = true
        logConsoleHandler.postDelayed(logStatsRunnable, logStatsIntervalMs)
    }

    private fun cancelLogConsoleCallbacks() {
        isLogFlushScheduled = false
        isLogStatsScheduled = false
        logConsoleHandler.removeCallbacks(logFlushRunnable)
        logConsoleHandler.removeCallbacks(logStatsRunnable)
    }

    private fun drainPendingLogsToBuffer(): Int {
        val snapshotSize = pendingLogQueueCount.get()
        if (snapshotSize > 0) {
            while (true) {
                val prev = consoleMaxQueueSeen.get()
                if (snapshotSize <= prev || consoleMaxQueueSeen.compareAndSet(prev, snapshotSize)) break
            }
        }
        var drained = 0
        while (true) {
            val line = pendingLogQueue.poll() ?: break
            pendingLogQueueCount.decrementAndGet()
            drained++
            logBuffer.addLast(line)
            while (logBuffer.size > logMaxLines) {
                logBuffer.removeFirst()
            }
        }
        return drained
    }

    private fun buildVisibleLogText(): String {
        val size = logBuffer.size
        if (size == 0) return ""
        val startIdx = (size - logVisibleLines).coerceAtLeast(0)
        val sb = StringBuilder()
        for (i in startIdx until size) {
            if (i > startIdx) sb.append('\n')
            sb.append(logBuffer[i])
        }
        return sb.toString()
    }

    private fun buildFullLogText(): String {
        if (logBuffer.isEmpty()) return ""
        val sb = StringBuilder()
        for (i in 0 until logBuffer.size) {
            if (i > 0) sb.append('\n')
            sb.append(logBuffer[i])
        }
        return sb.toString()
    }

    private fun isScrollViewAtBottom(): Boolean {
        val scrollView = binding.scrollLog
        if (scrollView.childCount == 0) return true
        val child = scrollView.getChildAt(0)
        val diff = child.bottom - (scrollView.height + scrollView.scrollY)
        return diff <= 24
    }

    private fun flushLogQueueToConsole(forceRefresh: Boolean) {
        val drained = drainPendingLogsToBuffer()
        if (!isLogConsoleVisible) return
        if (drained == 0 && !forceRefresh) return

        val wasAtBottom = isScrollViewAtBottom()
        val startNs = System.nanoTime()
        binding.tvLogContent.text = buildVisibleLogText()
        if (wasAtBottom) {
            binding.scrollLog.post {
                if (isLogConsoleVisible && !isDestroyed && !isFinishing) {
                    binding.scrollLog.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
        val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        consoleFlushCount++
        consoleFlushTotalNs += elapsedNs
        if (elapsedNs > consoleFlushMaxNs) {
            consoleFlushMaxNs = elapsedNs
        }
    }

    private fun setupLogConsole() {
        (binding.tvLogContent as? AppCompatTextView)?.isEmojiCompatEnabled = false

        val initialSnapshot = Logger.setEntryListener(
            onLine = { line ->
                enqueueLogLine(line)
            },
            onCleared = {
                pendingLogQueue.clear()
                pendingLogQueueCount.set(0)
                logConsoleHandler.post {
                    logBuffer.clear()
                    if (isLogConsoleVisible && !isDestroyed && !isFinishing) {
                        binding.tvLogContent.text = ""
                    }
                }
            }
        )
        logBuffer.clear()
        for (line in initialSnapshot) {
            logBuffer.addLast(line)
            while (logBuffer.size > logMaxLines) {
                logBuffer.removeFirst()
            }
        }

        binding.btnCopyLog.setOnClickListener {
            drainPendingLogsToBuffer()
            val logs = buildFullLogText()
            if (logs.isBlank()) {
                Toast.makeText(this, "Log masih kosong", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("PointerTest_Logs", logs)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Log berhasil disalin ke papan klip!", Toast.LENGTH_SHORT).show()
            Logger.log("Console", "Semua baris log berhasil disalin ke clipboard.")
        }

        binding.btnClearLog.setOnClickListener {
            pendingLogQueue.clear()
            pendingLogQueueCount.set(0)
            logBuffer.clear()
            Logger.clear()
            binding.tvLogContent.text = ""
            Toast.makeText(this, "Log dibersihkan", Toast.LENGTH_SHORT).show()
        }
    }
}
