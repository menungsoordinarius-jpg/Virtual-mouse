package com.sanny.pointertest

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcelable
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * Menyembunyikan seluruh jendela overlay controller dari rekaman layar:
 * - Metode utama: Cara B (SurfaceControl.Transaction.setSkipScreenshot di proses aplikasi via HiddenApiBypass)
 * - Cadangan otomatis jika Cara B gagal/error: Cara C (lewat Shizuku UserService)
 * - Jika keduanya gagal: menampilkan peringatan satu kali.
 * Selalu mengambil SurfaceControl terbaru dari ViewRootImpl tanpa menyimpan cache lama.
 */
class ControllerRecordHideHelper(
    context: Context,
    private val activeViewsProvider: () -> List<View>
) {

    private enum class MethodChoice {
        METHOD_B_APP,
        METHOD_C_SHIZUKU,
        FAILED_BOTH
    }

    companion object {
        private const val TAG = "ControllerHide"
        private const val USER_SERVICE_SUFFIX = "controller_record_hide"
        private const val BIND_TIMEOUT_MS = 4500L
        private const val PERIODIC_REAPPLY_MS = 1000L
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activeMethod = MethodChoice.METHOD_B_APP
    private var isControllerVisible = false
    private var hasAppliedAnyInSession = false
    private var hasLoggedMethodReady = false
    private var hasShownBothFailedWarning = false
    private var failureCountB = 0
    private var failureCountC = 0
    private var lastErrorB = ""
    private var lastErrorC = ""
    private var isShizukuApplyInFlight = false
    private var pendingShizukuReapply = false

    private val shizukuLock = Any()
    private var boundService: IControllerUhidService? = null
    private var boundArgs: Shizuku.UserServiceArgs? = null
    private var boundConn: ServiceConnection? = null

    // Melacak listener per View tanpa membocorkan View atau menyimpan SurfaceControl
    private val trackedLayoutViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val pendingPreDrawMap = IdentityHashMap<View, ViewTreeObserver.OnPreDrawListener>()

    // Cache refleksi Class/Method (bukan instance SurfaceControl) agar ringan saat reapply 1 detik
    private var hiddenApiBypassAttempted = false
    private var reflectionResolved = false
    private var reflectionError = ""
    private var mGetViewRootImpl: Method? = null
    private var mGetSurfaceControl: Method? = null
    private var fSurfaceControl: Field? = null
    private var cSurfaceControl: Class<*>? = null
    private var mScIsValid: Method? = null
    private var cTransaction: Class<*>? = null
    private var ctorTransaction: Constructor<*>? = null
    private var mSetSkipScreenshot: Method? = null
    private var mTxApply: Method? = null
    private var mTxClose: Method? = null

    private val layoutChangeListener = View.OnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (!shouldHideNow()) return@OnLayoutChangeListener
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
            scheduleProtectionForView(v)
        }
    }

    private val periodicReapplyRunnable = object : Runnable {
        override fun run() {
            if (!shouldHideNow()) return
            reapplyAllActiveViews()
            if (shouldHideNow()) {
                mainHandler.postDelayed(this, PERIODIC_REAPPLY_MS)
            }
        }
    }

    private fun shouldHideNow(): Boolean {
        return isControllerVisible && ControllerConfigStore.hideFromRecording.value
    }

    fun startOrRefreshSession() {
        isControllerVisible = true
        if (!ControllerConfigStore.hideFromRecording.value) {
            stopPeriodicTicker()
            return
        }
        startPeriodicTicker()
        reapplyAllActiveViews()
    }

    fun onHideSettingChanged(enabled: Boolean) {
        if (!isControllerVisible) {
            if (!enabled) {
                resetSessionStateAndUnbind()
            }
            return
        }

        if (enabled) {
            hasShownBothFailedWarning = false
            hasLoggedMethodReady = false
            activeMethod = MethodChoice.METHOD_B_APP
            startPeriodicTicker()
            val views = activeViewsProvider()
            for (v in views) {
                scheduleProtectionForView(v)
            }
        } else {
            restoreAllActiveViewsToNormal(isShuttingDownController = false)
        }
    }

    fun onControllerHidden() {
        isControllerVisible = false
        restoreAllActiveViewsToNormal(isShuttingDownController = true)
    }

    fun protectNewWindow(view: View) {
        attachLayoutTracker(view)
        if (!shouldHideNow()) return
        scheduleProtectionForView(view)
    }

    fun protectUpdatedWindow(view: View) {
        attachLayoutTracker(view)
        if (!shouldHideNow()) return
        scheduleProtectionForView(view)
    }

    fun reapplyAllActiveViews() {
        if (!shouldHideNow()) return
        val views = activeViewsProvider()
        if (views.isEmpty()) return

        for (v in views) {
            attachLayoutTracker(v)
        }

        val freshControls = ArrayList<Any>(views.size)
        for (v in views) {
            val sc = extractFreshValidSurfaceControl(v)
            if (sc != null) {
                freshControls.add(sc)
            } else {
                ensurePreDrawHook(v)
            }
        }
        if (freshControls.isNotEmpty()) {
            applySkipToFreshSurfaceControls(freshControls, skip = true)
        }
    }

    fun scheduleReapplyAllActiveViews() {
        if (!shouldHideNow()) return
        val views = activeViewsProvider()
        for (v in views) {
            scheduleProtectionForView(v)
        }
    }

    private fun attachLayoutTracker(view: View) {
        if (trackedLayoutViews.add(view)) {
            view.addOnLayoutChangeListener(layoutChangeListener)
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (shouldHideNow()) {
                        scheduleProtectionForView(v)
                    }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    clearPreDrawHook(v)
                }
            })
        }
    }

    private fun scheduleProtectionForView(view: View) {
        if (!shouldHideNow()) return
        // Terapkan langsung jika SurfaceControl saat ini sudah valid,
        // lalu pasang hook OnPreDrawListener agar SurfaceControl baru setelah traversal/relayout juga langsung tersembunyi sebelum frame pertama digambar.
        val sc = extractFreshValidSurfaceControl(view)
        if (sc != null) {
            applySkipToFreshSurfaceControls(listOf(sc), skip = true)
        }
        ensurePreDrawHook(view)
    }

    private fun ensurePreDrawHook(view: View) {
        if (!shouldHideNow()) return
        if (pendingPreDrawMap.containsKey(view)) return
        val vto = view.viewTreeObserver
        if (!vto.isAlive) return

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val curVto = view.viewTreeObserver
                if (!shouldHideNow()) {
                    pendingPreDrawMap.remove(view)
                    if (curVto.isAlive) curVto.removeOnPreDrawListener(this)
                    return true
                }
                val sc = extractFreshValidSurfaceControl(view)
                if (sc != null) {
                    pendingPreDrawMap.remove(view)
                    if (curVto.isAlive) curVto.removeOnPreDrawListener(this)
                    applySkipToFreshSurfaceControls(listOf(sc), skip = true)
                }
                return true
            }
        }
        pendingPreDrawMap[view] = listener
        vto.addOnPreDrawListener(listener)
    }

    private fun clearPreDrawHook(view: View) {
        val listener = pendingPreDrawMap.remove(view) ?: return
        val vto = view.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun clearAllPreDrawHooks() {
        val entries = pendingPreDrawMap.entries.toList()
        pendingPreDrawMap.clear()
        for ((view, listener) in entries) {
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(listener)
            }
        }
    }

    private fun startPeriodicTicker() {
        mainHandler.removeCallbacks(periodicReapplyRunnable)
        if (shouldHideNow()) {
            mainHandler.postDelayed(periodicReapplyRunnable, PERIODIC_REAPPLY_MS)
        }
    }

    private fun stopPeriodicTicker() {
        mainHandler.removeCallbacks(periodicReapplyRunnable)
    }

    private fun restoreAllActiveViewsToNormal(isShuttingDownController: Boolean) {
        stopPeriodicTicker()
        clearAllPreDrawHooks()

        val views = activeViewsProvider()
        val freshControls = if (hasAppliedAnyInSession && views.isNotEmpty()) {
            views.mapNotNull { extractFreshValidSurfaceControl(it) }
        } else {
            emptyList()
        }

        val hadSession = hasAppliedAnyInSession || hasLoggedMethodReady || (failureCountB + failureCountC) > 0
        val methodSummary = currentMethodLabel()
        val failB = failureCountB
        val failC = failureCountC

        if (freshControls.isEmpty()) {
            if (hadSession) {
                Logger.log(
                    TAG,
                    "Ringkasan sembunyikan rekaman: metode=$methodSummary | gagalB=$failB | gagalC=$failC | totalGagal=${failB + failC} | status=Normal"
                )
            }
            resetSessionStateAndUnbind()
            return
        }

        // Coba matikan via B dulu jika B aktif, atau langsung via C jika C aktif
        if (activeMethod == MethodChoice.METHOD_B_APP) {
            val errB = invokeAppProcessSkipBatch(freshControls, skip = false)
            if (errB == null) {
                if (hadSession) {
                    Logger.log(
                        TAG,
                        "Ringkasan sembunyikan rekaman: metode=$methodSummary | gagalB=$failB | gagalC=$failC | totalGagal=${failB + failC} | status=Normal"
                    )
                }
                resetSessionStateAndUnbind()
                return
            }
        }

        val bundle = buildSurfaceControlsBundle(freshControls)
        if (bundle != null) {
            val existingSvc = synchronized(shizukuLock) {
                boundService?.takeIf {
                    try {
                        it.asBinder().isBinderAlive
                    } catch (_: Throwable) {
                        false
                    }
                }
            }
            if (existingSvc != null) {
                try {
                    existingSvc.setSurfaceControlSkipScreenshot(bundle, false)
                } catch (_: Throwable) {
                }
                if (hadSession) {
                    Logger.log(
                        TAG,
                        "Ringkasan sembunyikan rekaman: metode=$methodSummary | gagalB=$failB | gagalC=$failC | totalGagal=${failB + failC} | status=Normal"
                    )
                }
                resetSessionStateAndUnbind()
                return
            }

            if (!isShuttingDownController && isShizukuReady()) {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        callShizukuSkipBatch(bundle, skip = false)
                    }
                    if (hadSession) {
                        Logger.log(
                            TAG,
                            "Ringkasan sembunyikan rekaman: metode=$methodSummary | gagalB=$failB | gagalC=$failC | totalGagal=${failB + failC} | status=Normal"
                        )
                    }
                    resetSessionStateAndUnbind()
                }
                return
            }
        }

        if (hadSession) {
            Logger.log(
                TAG,
                "Ringkasan sembunyikan rekaman: metode=$methodSummary | gagalB=$failB | gagalC=$failC | totalGagal=${failB + failC} | status=Normal"
            )
        }
        resetSessionStateAndUnbind()
    }

    private fun resetSessionStateAndUnbind() {
        hasAppliedAnyInSession = false
        hasLoggedMethodReady = false
        hasShownBothFailedWarning = false
        failureCountB = 0
        failureCountC = 0
        lastErrorB = ""
        lastErrorC = ""
        activeMethod = MethodChoice.METHOD_B_APP
        pendingShizukuReapply = false
        isShizukuApplyInFlight = false
        scope.launch(Dispatchers.IO) {
            unbindUserServiceInternal()
        }
    }

    private fun applySkipToFreshSurfaceControls(controls: List<Any>, skip: Boolean) {
        if (controls.isEmpty()) return

        if (activeMethod == MethodChoice.METHOD_B_APP) {
            val errB = invokeAppProcessSkipBatch(controls, skip)
            if (errB == null) {
                hasAppliedAnyInSession = true
                if (!hasLoggedMethodReady) {
                    hasLoggedMethodReady = true
                    Logger.log(
                        TAG,
                        "Sembunyikan controller dari rekaman: metode=Cara B (Proses Aplikasi) | totalGagal=${failureCountB + failureCountC}"
                    )
                }
                return
            }

            // Cara B gagal -> catat kegagalan dan otomatis beralih ke Cara C
            failureCountB++
            lastErrorB = errB
            activeMethod = MethodChoice.METHOD_C_SHIZUKU
            hasLoggedMethodReady = false
            Logger.log(
                TAG,
                "Cara B gagal ($errB); beralih otomatis ke Cara C (UserService Shizuku)."
            )
        }

        if (activeMethod == MethodChoice.METHOD_C_SHIZUKU) {
            applyViaMethodC(controls, skip)
        } else if (activeMethod == MethodChoice.FAILED_BOTH && isShizukuReady()) {
            // Jika Shizuku baru diaktifkan pengguna belakangan, coba pulihkan lewat Cara C tanpa spam peringatan
            applyViaMethodC(controls, skip)
        }
    }

    private fun applyViaMethodC(controls: List<Any>, skip: Boolean) {
        if (!isShizukuReady()) {
            val err = "Shizuku belum berjalan atau belum diberi izin."
            onMethodCFailed(err)
            return
        }

        val bundle = buildSurfaceControlsBundle(controls)
        if (bundle == null) {
            onMethodCFailed("SurfaceControl tidak dapat dikirim lewat Bundle (butuh Android 10+ / Parcelable).")
            return
        }

        // Fast-path sinkron saat UserService sudah terikat agar jendela baru langsung tersembunyi sejak frame pertama
        val liveSvc = synchronized(shizukuLock) {
            boundService?.takeIf {
                try {
                    it.asBinder().isBinderAlive
                } catch (_: Throwable) {
                    false
                }
            }
        }
        if (liveSvc != null) {
            val errC = invokeServiceSkip(liveSvc, bundle, skip)
            if (errC == null) {
                onMethodCSucceeded()
                return
            } else {
                // Coba re-bind asinkron bila binder bermasalah
                synchronized(shizukuLock) {
                    boundService = null
                }
            }
        }

        if (isShizukuApplyInFlight) {
            pendingShizukuReapply = true
            return
        }
        isShizukuApplyInFlight = true
        scope.launch {
            val errC = withContext(Dispatchers.IO) {
                callShizukuSkipBatch(bundle, skip)
            }
            isShizukuApplyInFlight = false
            if (errC == null) {
                onMethodCSucceeded()
                if (pendingShizukuReapply && shouldHideNow()) {
                    pendingShizukuReapply = false
                    reapplyAllActiveViews()
                } else {
                    pendingShizukuReapply = false
                }
            } else {
                pendingShizukuReapply = false
                onMethodCFailed(errC)
            }
        }
    }

    private fun onMethodCSucceeded() {
        hasAppliedAnyInSession = true
        activeMethod = MethodChoice.METHOD_C_SHIZUKU
        if (!hasLoggedMethodReady) {
            hasLoggedMethodReady = true
            Logger.log(
                TAG,
                "Sembunyikan controller dari rekaman: metode=Cara C (UserService Shizuku) | gagalB=$failureCountB | gagalC=$failureCountC"
            )
        }
    }

    private fun onMethodCFailed(err: String) {
        failureCountC++
        lastErrorC = err
        activeMethod = MethodChoice.FAILED_BOTH
        if (!hasShownBothFailedWarning) {
            hasShownBothFailedWarning = true
            Logger.log(
                TAG,
                "PERINGATAN: Metode B & C gagal menyembunyikan controller (gagalB=$failureCountB, gagalC=$failureCountC) | errB=$lastErrorB | errC=$lastErrorC"
            )
            mainHandler.post {
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.controller_hide_recording_failed_warning),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun currentMethodLabel(): String {
        return when (activeMethod) {
            MethodChoice.METHOD_B_APP -> "Cara B (Proses Aplikasi)"
            MethodChoice.METHOD_C_SHIZUKU -> "Cara C (UserService Shizuku)"
            MethodChoice.FAILED_BOTH -> "Gagal (B & C error)"
        }
    }

    private fun ensureReflectionReady(): Boolean {
        if (!hiddenApiBypassAttempted) {
            hiddenApiBypassAttempted = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    HiddenApiBypass.addHiddenApiExemptions("")
                } catch (_: Throwable) {
                }
            }
        }
        if (reflectionResolved) {
            return reflectionError.isEmpty()
        }
        reflectionResolved = true
        try {
            mGetViewRootImpl = try {
                View::class.java.getMethod("getViewRootImpl")
            } catch (_: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.getDeclaredMethod(View::class.java, "getViewRootImpl")
                } else {
                    View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
                }
            }

            val scClass = Class.forName("android.view.SurfaceControl")
            cSurfaceControl = scClass
            mScIsValid = try {
                scClass.getMethod("isValid")
            } catch (_: Throwable) {
                null
            }

            val txClass = Class.forName("android.view.SurfaceControl\$Transaction")
            cTransaction = txClass
            ctorTransaction = txClass.getDeclaredConstructor().apply { isAccessible = true }
            mSetSkipScreenshot = try {
                txClass.getDeclaredMethod("setSkipScreenshot", scClass, Boolean::class.javaPrimitiveType).apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.getDeclaredMethods(txClass)
                        .filterIsInstance<Method>()
                        .firstOrNull { it.name == "setSkipScreenshot" && it.parameterTypes.size == 2 }
                        ?.apply { isAccessible = true }
                } else {
                    null
                }
            }
            if (mSetSkipScreenshot == null) {
                reflectionError = "NoSuchMethodException: SurfaceControl.Transaction.setSkipScreenshot tidak ditemukan (API ${Build.VERSION.SDK_INT})"
                return false
            }
            mTxApply = txClass.getMethod("apply")
            mTxClose = try {
                txClass.getMethod("close")
            } catch (_: Throwable) {
                null
            }
            return true
        } catch (t: Throwable) {
            reflectionError = formatThrowable(t)
            return false
        }
    }

    /**
     * Selalu mengambil SurfaceControl terbaru dari ViewRootImpl view terkait,
     * tidak pernah menyimpan instance SurfaceControl lama.
     */
    private fun extractFreshValidSurfaceControl(view: View): Any? {
        if (!ensureReflectionReady()) return null
        val getVr = mGetViewRootImpl ?: return null
        return try {
            val viewRootImpl = getVr.invoke(view) ?: return null
            val vrClass = viewRootImpl.javaClass
            var mGetSc = mGetSurfaceControl
            var fSc = fSurfaceControl
            if (mGetSc == null && fSc == null) {
                mGetSc = try {
                    vrClass.getMethod("getSurfaceControl")
                } catch (_: Throwable) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            HiddenApiBypass.getDeclaredMethod(vrClass, "getSurfaceControl")
                        } else {
                            vrClass.getDeclaredMethod("getSurfaceControl").apply { isAccessible = true }
                        }
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (mGetSc != null) {
                    mGetSurfaceControl = mGetSc
                } else {
                    fSc = vrClass.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
                    fSurfaceControl = fSc
                }
            }

            val sc = if (mGetSc != null) mGetSc.invoke(viewRootImpl) else fSc?.get(viewRootImpl)
            if (sc == null) return null
            val isValidMethod = mScIsValid
            if (isValidMethod != null) {
                val valid = isValidMethod.invoke(sc) as? Boolean
                if (valid == false) return null
            }
            sc
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeAppProcessSkipBatch(controls: List<Any>, skip: Boolean): String? {
        if (!ensureReflectionReady()) {
            return reflectionError.ifBlank { "Refleksi SurfaceControl gagal." }
        }
        val ctor = ctorTransaction ?: return "Constructor Transaction tidak tersedia."
        val setSkip = mSetSkipScreenshot ?: return "setSkipScreenshot tidak tersedia."
        val applyMethod = mTxApply ?: return "Transaction.apply tidak tersedia."

        var tx: Any? = null
        return try {
            tx = ctor.newInstance()
            for (sc in controls) {
                setSkip.invoke(tx, sc, skip)
            }
            applyMethod.invoke(tx)
            null
        } catch (t: Throwable) {
            formatThrowable(t)
        } finally {
            if (tx != null) {
                try {
                    mTxClose?.invoke(tx)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildSurfaceControlsBundle(controls: List<Any>): Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val list = ArrayList<Parcelable>(controls.size)
        for (sc in controls) {
            if (sc is Parcelable) {
                list.add(sc)
            }
        }
        if (list.isEmpty()) return null
        return Bundle().apply {
            putParcelableArrayList("surfaceControls", list)
        }
    }

    private fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun invokeServiceSkip(svc: IControllerUhidService, bundle: Bundle, skip: Boolean): String? {
        return try {
            val raw = svc.setSurfaceControlSkipScreenshot(bundle, skip)
            val json = JSONObject(raw)
            if (json.optBoolean("success", false)) {
                null
            } else {
                json.optString("error", "Error UserService: $raw")
            }
        } catch (t: Throwable) {
            formatThrowable(t)
        }
    }

    private suspend fun callShizukuSkipBatch(bundle: Bundle, skip: Boolean): String? {
        val svc = bindOrGetUserService()
            ?: return "Gagal menyambungkan Shizuku UserService (timeout/ditolak)."
        val err = invokeServiceSkip(svc, bundle, skip)
        if (err != null && err.contains("DeadObjectException", ignoreCase = true)) {
            unbindUserServiceInternal()
        }
        return err
    }

    private suspend fun bindOrGetUserService(): IControllerUhidService? {
        synchronized(shizukuLock) {
            val existing = boundService
            if (existing != null) {
                val alive = try {
                    existing.asBinder().isBinderAlive && existing.asBinder().pingBinder()
                } catch (_: Throwable) {
                    false
                }
                if (alive) return existing
                boundService = null
            }
        }

        val deferred = CompletableDeferred<IControllerUhidService?>()
        val component = ComponentName(
            BuildConfig.APPLICATION_ID,
            ControllerUhidUserService::class.java.name
        )
        val args = Shizuku.UserServiceArgs(component)
            .daemon(false)
            .processNameSuffix(USER_SERVICE_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + 13)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                synchronized(shizukuLock) {
                    boundService = stub
                }
                if (!deferred.isCompleted) deferred.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(shizukuLock) {
                    boundService = null
                }
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onBindingDied(name: ComponentName?) {
                synchronized(shizukuLock) {
                    boundService = null
                }
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onNullBinding(name: ComponentName?) {
                synchronized(shizukuLock) {
                    boundService = null
                }
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        synchronized(shizukuLock) {
            boundArgs = args
            boundConn = conn
        }

        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            synchronized(shizukuLock) {
                boundArgs = null
                boundConn = null
                boundService = null
            }
            return null
        }

        val svc = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            deferred.await()
        }
        if (svc == null) {
            unbindUserServiceInternal()
        }
        return svc
    }

    private fun unbindUserServiceInternal() {
        val args: Shizuku.UserServiceArgs?
        val conn: ServiceConnection?
        synchronized(shizukuLock) {
            boundService = null
            args = boundArgs
            conn = boundConn
            boundArgs = null
            boundConn = null
        }
        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {
            }
        }
    }

    private fun formatThrowable(t: Throwable): String {
        var root: Throwable = t
        while (root is InvocationTargetException && root.targetException != null) {
            root = root.targetException
        }
        val causeSuffix = root.cause?.let { c ->
            " | cause=${c.javaClass.simpleName}: ${c.message ?: "-"}"
        } ?: ""
        return "${root.javaClass.simpleName}: ${root.message ?: "(tanpa pesan)"}$causeSuffix"
    }
}
