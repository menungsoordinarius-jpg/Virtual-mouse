package com.sanny.pointertest

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Mendeteksi paket aplikasi yang sedang berada di depan.
 * - Sumber utama: KeyboardAccessibilityService (TYPE_WINDOW_STATE_CHANGED).
 * - Cadangan: polling Shizuku tiap 1 detik saat Aksesibilitas tidak aktif.
 * - Mengabaikan paket sementara: SystemUI, keyboard/IME, dan aplikasi ini sendiri.
 */
object ForegroundAppMonitor {

    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val SHIZUKU_POLL_INTERVAL_MS = 1000L
    private const val IME_CACHE_TTL_MS = 5000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    private val _isShizukuPollingActive = MutableStateFlow(false)
    val isShizukuPollingActive: StateFlow<Boolean> = _isShizukuPollingActive.asStateFlow()

    private val stateLock = Any()
    private var monitoringEnabled = false
    private var pollJob: Job? = null

    @Volatile
    private var cachedImePackages: Set<String> = emptySet()

    @Volatile
    private var lastImeRefreshMs: Long = 0L

    @Volatile
    private var cachedTaskMgr: Any? = null

    @Volatile
    private var cachedGetTasksMethod: Method? = null

    @Volatile
    private var binderTaskQueryFailed = false

    private val activityRecordPackageRegex = Regex("""\bu\d+\s+([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)/""")

    fun resetBinderCache() {
        cachedTaskMgr = null
        cachedGetTasksMethod = null
        binderTaskQueryFailed = false
    }

    fun onAccessibilityConnectedStateChanged(context: Context, connected: Boolean) {
        val appCtx = context.applicationContext
        if (connected) {
            stopPollingInternal()
        } else {
            val shouldPoll = synchronized(stateLock) { monitoringEnabled }
            if (shouldPoll) {
                startPollingInternal(appCtx)
            }
        }
    }

    fun setMonitoringEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        synchronized(stateLock) {
            monitoringEnabled = enabled
        }
        if (!enabled) {
            stopPollingInternal()
            _foregroundPackage.value = null
            return
        }

        if (KeyboardAccessibilityService.isConnected.value) {
            stopPollingInternal()
            KeyboardAccessibilityService.instance?.refreshCurrentForegroundApp()
        } else {
            startPollingInternal(appCtx)
        }
    }

    fun onAccessibilityWindowEvent(
        context: Context,
        rawPackageName: String?,
        isTransientWindowType: Boolean = false
    ) {
        if (isTransientPackage(context, rawPackageName, isTransientWindowType)) return
        val pkg = rawPackageName!!.trim()
        updateForegroundPackage(pkg, source = "Aksesibilitas")
    }

    fun isTransientPackage(
        context: Context,
        packageName: String?,
        isTransientWindowType: Boolean = false
    ): Boolean {
        if (isTransientWindowType) return true
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return true
        if (pkg == context.applicationContext.packageName) return true
        if (pkg == SYSTEM_UI_PACKAGE) return true
        if (pkg in resolveImePackages(context)) return true
        return false
    }

    private fun updateForegroundPackage(pkg: String, source: String) {
        val prev = _foregroundPackage.value
        if (prev != pkg) {
            _foregroundPackage.value = pkg
            Logger.log("AutoApp", "Aplikasi depan ($source): $pkg")
        }
    }

    private fun startPollingInternal(appCtx: Context) {
        synchronized(stateLock) {
            if (!monitoringEnabled) return
            if (KeyboardAccessibilityService.isConnected.value) return
            if (pollJob?.isActive == true) return
            _isShizukuPollingActive.value = true
            pollJob = scope.launch {
                Logger.log("AutoApp", "Polling Shizuku tiap 1 detik dimulai (Aksesibilitas nonaktif).")
                var loggedNoShizuku = false
                try {
                    while (isActive) {
                        val active = synchronized(stateLock) {
                            monitoringEnabled && !KeyboardAccessibilityService.isConnected.value
                        }
                        if (!active) break

                        if (PointerModeController.isShizukuReady()) {
                            loggedNoShizuku = false
                            val topPkg = queryForegroundPackageViaShizuku()
                            if (!isTransientPackage(appCtx, topPkg)) {
                                updateForegroundPackage(topPkg!!.trim(), source = "Shizuku")
                            }
                        } else if (!loggedNoShizuku) {
                            loggedNoShizuku = true
                            Logger.log("AutoApp", "Cadangan polling menunggu Shizuku berjalan & diberi izin.")
                        }
                        delay(SHIZUKU_POLL_INTERVAL_MS)
                    }
                } finally {
                    _isShizukuPollingActive.value = false
                    Logger.log("AutoApp", "Polling Shizuku dihentikan.")
                }
            }
        }
    }

    private fun stopPollingInternal() {
        val jobToCancel: Job?
        synchronized(stateLock) {
            jobToCancel = pollJob
            pollJob = null
        }
        jobToCancel?.cancel()
        _isShizukuPollingActive.value = false
    }

    private fun resolveImePackages(context: Context): Set<String> {
        val now = SystemClock.uptimeMillis()
        val cached = cachedImePackages
        if (cached.isNotEmpty() && (now - lastImeRefreshMs) < IME_CACHE_TTL_MS) {
            return cached
        }
        val appCtx = context.applicationContext
        val result = HashSet<String>()
        try {
            val imm = appCtx.getSystemService(InputMethodManager::class.java)
            imm?.enabledInputMethodList?.forEach { info ->
                info.packageName?.takeIf { it.isNotBlank() }?.let { result.add(it) }
            }
            imm?.inputMethodList?.forEach { info ->
                info.packageName?.takeIf { it.isNotBlank() }?.let { result.add(it) }
            }
        } catch (_: Throwable) {}
        try {
            val defaultIme = Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )
            if (!defaultIme.isNullOrBlank()) {
                ComponentName.unflattenFromString(defaultIme)?.packageName?.let {
                    if (it.isNotBlank()) result.add(it)
                }
            }
        } catch (_: Throwable) {}

        cachedImePackages = result
        lastImeRefreshMs = now
        return result
    }

    private fun queryForegroundPackageViaShizuku(): String? {
        queryViaBinderTasks()?.let { return it }
        return queryViaDumpsysShell()
    }

    private fun queryViaBinderTasks(): String? {
        if (binderTaskQueryFailed) return null
        return try {
            val (mgr, method) = getOrInitTaskManager() ?: run {
                binderTaskQueryFailed = true
                return null
            }
            val paramTypes = method.parameterTypes
            val rawResult = when (paramTypes.size) {
                1 -> method.invoke(mgr, 1)
                3 -> method.invoke(mgr, 1, false, false)
                4 -> method.invoke(mgr, 1, false, false, Display.DEFAULT_DISPLAY)
                else -> return null
            }
            val list = rawResult as? List<*> ?: return null
            val firstTask = list.firstOrNull() as? ActivityManager.RunningTaskInfo ?: return null
            firstTask.topActivity?.packageName
        } catch (_: Throwable) {
            resetBinderCache()
            binderTaskQueryFailed = true
            null
        }
    }

    private fun getOrInitTaskManager(): Pair<Any, Method>? {
        val existingMgr = cachedTaskMgr
        val existingMethod = cachedGetTasksMethod
        if (existingMgr != null && existingMethod != null) {
            return Pair(existingMgr, existingMethod)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val rawBinder = SystemServiceHelper.getSystemService("activity_task")
                if (rawBinder != null) {
                    val wrapped = ShizukuBinderWrapper(rawBinder)
                    val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
                    val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                    val mgr = asInterface.invoke(null, wrapped)
                    if (mgr != null) {
                        val method = findCompatibleGetTasksMethod(mgr.javaClass)
                        if (method != null) {
                            cachedTaskMgr = mgr
                            cachedGetTasksMethod = method
                            return Pair(mgr, method)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        try {
            val rawBinder = SystemServiceHelper.getSystemService("activity")
            if (rawBinder != null) {
                val wrapped = ShizukuBinderWrapper(rawBinder)
                val stubClass = Class.forName("android.app.IActivityManager\$Stub")
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                val mgr = asInterface.invoke(null, wrapped)
                if (mgr != null) {
                    val method = findCompatibleGetTasksMethod(mgr.javaClass)
                    if (method != null) {
                        cachedTaskMgr = mgr
                        cachedGetTasksMethod = method
                        return Pair(mgr, method)
                    }
                }
            }
        } catch (_: Throwable) {}

        return null
    }

    private fun findCompatibleGetTasksMethod(clazz: Class<*>): Method? {
        val candidates = clazz.methods.filter { it.name == "getTasks" }
        val intType = Int::class.javaPrimitiveType
        val boolType = Boolean::class.javaPrimitiveType
        return candidates.firstOrNull { m ->
            val p = m.parameterTypes
            when (p.size) {
                1 -> p[0] == intType
                3 -> p[0] == intType && p[1] == boolType && p[2] == boolType
                4 -> p[0] == intType && p[1] == boolType && p[2] == boolType && p[3] == intType
                else -> false
            }
        }?.apply { isAccessible = true }
    }

    private fun queryViaDumpsysShell(): String? {
        val (exitCode, output) = EventInjector.executeShellCommand(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 5"
        )
        if (exitCode != 0 && output.startsWith("Exception:")) {
            return null
        }
        val match = activityRecordPackageRegex.find(output)
        if (match != null) {
            return match.groupValues[1]
        }
        return null
    }
}
