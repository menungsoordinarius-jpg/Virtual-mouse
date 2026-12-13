package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcelable
import android.os.Process
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.math.roundToInt

enum class HideMethodStatus {
    UNTESTED,
    ACTIVE,
    DISABLED,
    ERROR
}

data class HideMethodResult(
    val status: HideMethodStatus = HideMethodStatus.UNTESTED,
    val message: String = "Belum diuji",
    val errorDetail: String = ""
)

data class ScreenRecordHideUiState(
    val androidVersionLabel: String = "",
    val brandDeviceLabel: String = "",
    val isBoxShowing: Boolean = false,
    val windowTypeLabel: String = "-",
    val isBusy: Boolean = false,
    val lastActionSummary: String = "Kotak uji belum ditampilkan.",
    val methodA: HideMethodResult = HideMethodResult(),
    val methodB: HideMethodResult = HideMethodResult(),
    val methodC: HideMethodResult = HideMethodResult()
)

@SuppressLint("StaticFieldLeak")
object ScreenRecordHideTestManager {

    private const val TAG = "RecordHideTest"
    private const val USER_SERVICE_SUFFIX = "record_hide_test"
    private const val BIND_TIMEOUT_MS = 5000L
    private const val BOX_SIZE_DP = 200

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<ScreenRecordHideUiState> = _uiState.asStateFlow()

    private var overlayView: LinearLayout? = null
    private var overlayStatusText: TextView? = null
    private var overlayWindowTypeText: TextView? = null
    private var overlayWm: WindowManager? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var overlayLayoutFlag: Int = 0
    private var appContextRef: Context? = null

    private val shizukuLock = Any()
    private var boundService: IControllerUhidService? = null
    private var boundArgs: Shizuku.UserServiceArgs? = null
    private var boundConn: ServiceConnection? = null

    private fun buildInitialState(): ScreenRecordHideUiState {
        return ScreenRecordHideUiState(
            androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, Patch ${Build.VERSION.SECURITY_PATCH})",
            brandDeviceLabel = "${Build.BRAND} / ${Build.MANUFACTURER} ${Build.MODEL}"
        )
    }

    fun refreshEnvironmentInfo() {
        val (_, layoutFlag) = resolveTarget(appContextRef)
        _uiState.value = _uiState.value.copy(
            androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, Patch ${Build.VERSION.SECURITY_PATCH})",
            brandDeviceLabel = "${Build.BRAND} / ${Build.MANUFACTURER} ${Build.MODEL}",
            windowTypeLabel = if (overlayView != null) {
                layoutFlagName(overlayLayoutFlag)
            } else {
                "${layoutFlagName(layoutFlag)} (calon jendela controller)"
            }
        )
    }

    /**
     * Menampilkan kotak uji 200x200 dp menggunakan jenis jendela overlay yang sama persis
     * dengan tombol controller (TYPE_ACCESSIBILITY_OVERLAY jika aksesibilitas aktif,
     * atau TYPE_APPLICATION_OVERLAY jika belum).
     * Mengembalikan false jika izin overlay belum diberikan (dan aksesibilitas mati).
     */
    fun showTestBox(context: Context): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx

        val (targetWm, layoutFlag) = resolveTarget(appCtx)
        val flagName = layoutFlagName(layoutFlag)

        if (layoutFlag != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY &&
            !OverlayManager.canDrawOverlays(appCtx)
        ) {
            val err = "Izin 'Tampil di atas aplikasi lain' belum aktif dan Aksesibilitas mati ($flagName)."
            Logger.log(TAG, "Gagal tampilkan kotak uji: $err")
            _uiState.value = _uiState.value.copy(
                androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, Patch ${Build.VERSION.SECURITY_PATCH})",
                brandDeviceLabel = "${Build.BRAND} / ${Build.MANUFACTURER} ${Build.MODEL}",
                isBoxShowing = false,
                windowTypeLabel = flagName,
                lastActionSummary = err
            )
            return false
        }

        if (targetWm == null) {
            val err = "WindowManager tidak tersedia untuk $flagName."
            Logger.log(TAG, "Gagal tampilkan kotak uji: $err")
            _uiState.value = _uiState.value.copy(
                isBoxShowing = false,
                windowTypeLabel = flagName,
                lastActionSummary = err
            )
            return false
        }

        val dm = appCtx.resources.displayMetrics
        val sizePx = (BOX_SIZE_DP * dm.density).roundToInt().coerceAtLeast(100)
        val centerX = ((dm.widthPixels - sizePx) / 2).coerceAtLeast(0)
        val centerY = ((dm.heightPixels - sizePx) / 2).coerceAtLeast(0)

        val existing = overlayView
        val existingWm = overlayWm
        val existingLp = overlayLp
        if (existing != null && existingWm != null && existingLp != null &&
            existingWm === targetWm && existingLp.type == layoutFlag
        ) {
            existingLp.width = sizePx
            existingLp.height = sizePx
            existingLp.x = centerX
            existingLp.y = centerY
            try {
                existingWm.updateViewLayout(existing, existingLp)
            } catch (_: Throwable) {
            }
            updateFloatingBoxLabels()
            _uiState.value = _uiState.value.copy(
                isBoxShowing = true,
                windowTypeLabel = flagName,
                lastActionSummary = "Kotak uji (200x200 dp) sudah tampil dan diposisikan ke tengah ($flagName)."
            )
            return true
        }

        // Jika jenis jendela berubah (mis. Aksesibilitas baru nyala/mati), pasang ulang bersih
        if (existing != null) {
            removeOverlayViewOnly()
        }

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = centerX
            y = centerY
        }

        val boxView = createOverlayBoxView(appCtx, flagName)
        return try {
            targetWm.addView(boxView, lp)
            overlayView = boxView
            overlayWm = targetWm
            overlayLp = lp
            overlayLayoutFlag = layoutFlag
            Logger.log(TAG, "Kotak uji 200x200 dp ditampilkan ($flagName).")
            _uiState.value = _uiState.value.copy(
                androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, Patch ${Build.VERSION.SECURITY_PATCH})",
                brandDeviceLabel = "${Build.BRAND} / ${Build.MANUFACTURER} ${Build.MODEL}",
                isBoxShowing = true,
                windowTypeLabel = flagName,
                lastActionSummary = "Kotak uji tampil (200x200 dp, $flagName). Pilih metode a, b, atau c untuk menguji.",
                methodA = HideMethodResult(),
                methodB = HideMethodResult(),
                methodC = HideMethodResult()
            )
            updateFloatingBoxLabels()
            true
        } catch (t: Throwable) {
            val err = formatThrowable(t)
            Logger.log(TAG, "Gagal memasang kotak uji ($flagName): $err")
            overlayView = null
            overlayWm = null
            overlayLp = null
            overlayStatusText = null
            overlayWindowTypeText = null
            _uiState.value = _uiState.value.copy(
                isBoxShowing = false,
                windowTypeLabel = flagName,
                lastActionSummary = "Gagal menampilkan kotak uji ($flagName): $err"
            )
            false
        }
    }

    fun hideTestBox() {
        removeOverlayViewOnly()
        scope.launch(Dispatchers.IO) {
            unbindUserServiceInternal()
        }
        Logger.log(TAG, "Kotak uji ditutup.")
        _uiState.value = _uiState.value.copy(
            isBoxShowing = false,
            lastActionSummary = "Kotak uji ditutup.",
            methodA = HideMethodResult(),
            methodB = HideMethodResult(),
            methodC = HideMethodResult()
        )
    }

    fun applyFlagSecure(context: Context) {
        appContextRef = context.applicationContext
        val view = overlayView
        val wm = overlayWm
        val lp = overlayLp
        if (view == null || wm == null || lp == null) {
            val err = "Kotak uji belum ditampilkan. Tekan 'Tampilkan kotak uji' terlebih dahulu."
            _uiState.value = _uiState.value.copy(
                lastActionSummary = err,
                methodA = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Gagal",
                    errorDetail = err
                )
            )
            Logger.log(TAG, "Metode a (FLAG_SECURE) gagal: $err")
            return
        }

        try {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_SECURE
            wm.updateViewLayout(view, lp)
            val msg = "FLAG_SECURE dipasang pada WindowManager.LayoutParams (${layoutFlagName(overlayLayoutFlag)})."
            Logger.log(TAG, "Metode a BERHASIL: $msg")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode a (FLAG_SECURE) berhasil diterapkan.",
                methodA = HideMethodResult(
                    status = HideMethodStatus.ACTIVE,
                    message = msg,
                    errorDetail = ""
                )
            )
            updateFloatingBoxLabels()
        } catch (t: Throwable) {
            val err = formatThrowable(t)
            Logger.log(TAG, "Metode a ERROR: $err")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode a (FLAG_SECURE) error: $err",
                methodA = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Error",
                    errorDetail = err
                )
            )
        }
    }

    fun applyAppProcessSkipScreenshot(context: Context) {
        appContextRef = context.applicationContext
        val view = overlayView
        if (view == null) {
            val err = "Kotak uji belum ditampilkan. Tekan 'Tampilkan kotak uji' terlebih dahulu."
            _uiState.value = _uiState.value.copy(
                lastActionSummary = err,
                methodB = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Gagal",
                    errorDetail = err
                )
            )
            Logger.log(TAG, "Metode b (App setSkipScreenshot) gagal: $err")
            return
        }

        val outcome = invokeAppSkipScreenshot(view, skip = true)
        if (outcome.success) {
            Logger.log(TAG, "Metode b BERHASIL: ${outcome.detail}")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode b (setSkipScreenshot di proses aplikasi) selesai dipanggil tanpa exception.",
                methodB = HideMethodResult(
                    status = HideMethodStatus.ACTIVE,
                    message = outcome.detail,
                    errorDetail = ""
                )
            )
        } else {
            Logger.log(TAG, "Metode b ERROR: ${outcome.error}")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode b (proses aplikasi) error: ${outcome.error}",
                methodB = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Error",
                    errorDetail = outcome.error
                )
            )
        }
        updateFloatingBoxLabels()
    }

    fun applyShizukuSkipScreenshot(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        val view = overlayView
        if (view == null) {
            val err = "Kotak uji belum ditampilkan. Tekan 'Tampilkan kotak uji' terlebih dahulu."
            _uiState.value = _uiState.value.copy(
                lastActionSummary = err,
                methodC = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Gagal",
                    errorDetail = err
                )
            )
            Logger.log(TAG, "Metode c (Shizuku setSkipScreenshot) gagal: $err")
            return
        }

        if (_uiState.value.isBusy) return

        val shizukuRunning = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
        val shizukuGranted = try {
            shizukuRunning && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!shizukuRunning || !shizukuGranted) {
            val err = if (!shizukuRunning) {
                "Shizuku tidak berjalan. Jalankan Shizuku terlebih dahulu."
            } else {
                "Izin Shizuku belum diberikan untuk aplikasi ini."
            }
            Logger.log(TAG, "Metode c ERROR: $err")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode c gagal: $err",
                methodC = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Error",
                    errorDetail = err
                )
            )
            return
        }

        val extractResult = extractSurfaceControlBundle(view)
        if (!extractResult.success || extractResult.bundle == null) {
            Logger.log(TAG, "Metode c ERROR ambil SurfaceControl: ${extractResult.error}")
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Metode c gagal mengambil SurfaceControl: ${extractResult.error}",
                methodC = HideMethodResult(
                    status = HideMethodStatus.ERROR,
                    message = "Error",
                    errorDetail = extractResult.error
                )
            )
            return
        }

        val bundle = extractResult.bundle
        _uiState.value = _uiState.value.copy(
            isBusy = true,
            lastActionSummary = "Mengirim SurfaceControl ke Shizuku UserService..."
        )

        scope.launch {
            val rpcResult = withContext(Dispatchers.IO) {
                callUserServiceSetSkipScreenshot(bundle, skip = true)
            }
            _uiState.value = if (rpcResult.success) {
                Logger.log(TAG, "Metode c BERHASIL: ${rpcResult.detail}")
                _uiState.value.copy(
                    isBusy = false,
                    lastActionSummary = "Metode c (UserService Shizuku) berhasil dijalankan.",
                    methodC = HideMethodResult(
                        status = HideMethodStatus.ACTIVE,
                        message = rpcResult.detail,
                        errorDetail = ""
                    )
                )
            } else {
                Logger.log(TAG, "Metode c ERROR: ${rpcResult.error}")
                _uiState.value.copy(
                    isBusy = false,
                    lastActionSummary = "Metode c (UserService Shizuku) error: ${rpcResult.error}",
                    methodC = HideMethodResult(
                        status = HideMethodStatus.ERROR,
                        message = "Error",
                        errorDetail = rpcResult.error
                    )
                )
            }
            updateFloatingBoxLabels()
        }
    }

    fun disableAllMethods(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        val view = overlayView
        val wm = overlayWm
        val lp = overlayLp

        if (view == null || wm == null || lp == null) {
            _uiState.value = _uiState.value.copy(
                lastActionSummary = "Semua metode direset ke normal (kotak uji sedang tidak tampil).",
                methodA = HideMethodResult(HideMethodStatus.DISABLED, "Dimatikan"),
                methodB = HideMethodResult(HideMethodStatus.DISABLED, "Dimatikan"),
                methodC = HideMethodResult(HideMethodStatus.DISABLED, "Dimatikan")
            )
            Logger.log(TAG, "Matikan semua metode: kotak uji tidak tampil.")
            return
        }

        if (_uiState.value.isBusy) return
        _uiState.value = _uiState.value.copy(isBusy = true)

        // 1. Matikan FLAG_SECURE
        val nextA = try {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            wm.updateViewLayout(view, lp)
            HideMethodResult(HideMethodStatus.DISABLED, "FLAG_SECURE dihapus dari window.")
        } catch (t: Throwable) {
            val err = formatThrowable(t)
            HideMethodResult(HideMethodStatus.ERROR, "Error saat mematikan FLAG_SECURE", err)
        }

        // 2. Matikan setSkipScreenshot dari proses aplikasi (jika pernah dicoba/aktif)
        val prevB = _uiState.value.methodB
        val nextB = if (prevB.status == HideMethodStatus.ACTIVE) {
            val offB = invokeAppSkipScreenshot(view, skip = false)
            if (offB.success) {
                HideMethodResult(HideMethodStatus.DISABLED, "setSkipScreenshot(false) diterapkan di proses aplikasi.")
            } else {
                HideMethodResult(HideMethodStatus.ERROR, "Error mematikan di proses aplikasi", offB.error)
            }
        } else {
            HideMethodResult(HideMethodStatus.DISABLED, "Dimatikan (tidak aktif)")
        }

        // 3. Matikan setSkipScreenshot lewat Shizuku UserService jika pernah aktif
        val prevC = _uiState.value.methodC
        scope.launch {
            val nextC = if (prevC.status == HideMethodStatus.ACTIVE) {
                val extract = extractSurfaceControlBundle(view)
                if (!extract.success || extract.bundle == null) {
                    HideMethodResult(HideMethodStatus.ERROR, "Error ambil SurfaceControl saat reset", extract.error)
                } else {
                    val rpcOff = withContext(Dispatchers.IO) {
                        callUserServiceSetSkipScreenshot(extract.bundle, skip = false)
                    }
                    if (rpcOff.success) {
                        HideMethodResult(HideMethodStatus.DISABLED, "setSkipScreenshot(false) diterapkan di UserService Shizuku.")
                    } else {
                        HideMethodResult(HideMethodStatus.ERROR, "Error mematikan di UserService Shizuku", rpcOff.error)
                    }
                }
            } else {
                HideMethodResult(HideMethodStatus.DISABLED, "Dimatikan (tidak aktif)")
            }

            val errors = listOfNotNull(
                nextA.errorDetail.takeIf { it.isNotBlank() }?.let { "a: $it" },
                nextB.errorDetail.takeIf { it.isNotBlank() }?.let { "b: $it" },
                nextC.errorDetail.takeIf { it.isNotBlank() }?.let { "c: $it" }
            )
            val summary = if (errors.isEmpty()) {
                "Semua metode dimatikan; kotak uji dikembalikan ke normal."
            } else {
                "Reset selesai dengan error: ${errors.joinToString(" | ")}"
            }
            Logger.log(TAG, summary)
            _uiState.value = _uiState.value.copy(
                isBusy = false,
                lastActionSummary = summary,
                methodA = nextA,
                methodB = nextB,
                methodC = nextC
            )
            updateFloatingBoxLabels()
        }
    }

    private data class SkipInvocationOutcome(
        val success: Boolean,
        val detail: String = "",
        val error: String = ""
    )

    private data class SurfaceBundleResult(
        val success: Boolean,
        val bundle: Bundle? = null,
        val error: String = ""
    )

    private fun extractViewRootAndSurfaceControl(view: View): Triple<Any?, Any?, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (_: Throwable) {
            }
        }
        return try {
            val viewRootImpl = try {
                View::class.java.getMethod("getViewRootImpl").invoke(view)
            } catch (_: Throwable) {
                val m = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.getDeclaredMethod(View::class.java, "getViewRootImpl")
                } else {
                    View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
                }
                m.invoke(view)
            }
            if (viewRootImpl == null) {
                return Triple(null, null, "IllegalStateException: View.getViewRootImpl() bernilai null (jendela belum terpasang / belum siap).")
            }

            val vrClass = viewRootImpl.javaClass
            val sc = try {
                vrClass.getMethod("getSurfaceControl").invoke(viewRootImpl)
            } catch (_: Throwable) {
                try {
                    val m = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        HiddenApiBypass.getDeclaredMethod(vrClass, "getSurfaceControl")
                    } else {
                        vrClass.getDeclaredMethod("getSurfaceControl").apply { isAccessible = true }
                    }
                    m.invoke(viewRootImpl)
                } catch (_: Throwable) {
                    val f = vrClass.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
                    f.get(viewRootImpl)
                }
            }

            if (sc == null) {
                return Triple(viewRootImpl, null, "NullPointerException: SurfaceControl dari ViewRootImpl bernilai null.")
            }
            val isValid = try {
                sc.javaClass.getMethod("isValid").invoke(sc) as? Boolean
            } catch (_: Throwable) {
                null
            }
            if (isValid == false) {
                return Triple(
                    viewRootImpl,
                    null,
                    "IllegalStateException: SurfaceControl belum valid (isValid() == false). Tunggu jendela selesai digambar lalu coba lagi."
                )
            }
            Triple(viewRootImpl, sc, "")
        } catch (t: Throwable) {
            Triple(null, null, formatThrowable(t))
        }
    }

    private fun extractSurfaceControlBundle(view: View): SurfaceBundleResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return SurfaceBundleResult(
                success = false,
                error = "UnsupportedOperationException: SurfaceControl Parcelable membutuhkan Android 10 (API 29+), perangkat saat ini API ${Build.VERSION.SDK_INT}."
            )
        }
        val (_, sc, err) = extractViewRootAndSurfaceControl(view)
        if (sc == null || err.isNotBlank()) {
            return SurfaceBundleResult(success = false, error = err.ifBlank { "SurfaceControl tidak tersedia." })
        }
        val parcelable = sc as? Parcelable
            ?: return SurfaceBundleResult(
                success = false,
                error = "ClassCastException: Objek ${sc.javaClass.name} bukan Parcelable."
            )
        val bundle = Bundle().apply {
            putParcelable("surfaceControl", parcelable)
        }
        return SurfaceBundleResult(success = true, bundle = bundle)
    }

    private fun invokeAppSkipScreenshot(view: View, skip: Boolean): SkipInvocationOutcome {
        val (_, sc, err) = extractViewRootAndSurfaceControl(view)
        if (sc == null || err.isNotBlank()) {
            return SkipInvocationOutcome(success = false, error = err.ifBlank { "SurfaceControl tidak tersedia." })
        }

        var tx: Any? = null
        return try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val txClass = Class.forName("android.view.SurfaceControl\$Transaction")
            tx = txClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

            val setSkipMethod: Method? = try {
                txClass.getDeclaredMethod("setSkipScreenshot", scClass, Boolean::class.javaPrimitiveType).apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.getDeclaredMethods(txClass)
                        .filterIsInstance<Method>()
                        .firstOrNull { m ->
                            m.name == "setSkipScreenshot" && m.parameterTypes.size == 2
                        }
                        ?.apply { isAccessible = true }
                } else {
                    null
                }
            }

            if (setSkipMethod == null) {
                return SkipInvocationOutcome(
                    success = false,
                    error = "NoSuchMethodException: SurfaceControl.Transaction.setSkipScreenshot(SurfaceControl, boolean) tidak ditemukan pada API ${Build.VERSION.SDK_INT}."
                )
            }

            setSkipMethod.invoke(tx, sc, skip)
            txClass.getMethod("apply").invoke(tx)

            val uid = Process.myUid()
            val pid = Process.myPid()
            SkipInvocationOutcome(
                success = true,
                detail = "SurfaceControl.Transaction.setSkipScreenshot(sc, $skip).apply() dipanggil dari proses aplikasi (uid=$uid, pid=$pid)."
            )
        } catch (t: Throwable) {
            SkipInvocationOutcome(success = false, error = formatThrowable(t))
        } finally {
            if (tx != null) {
                try {
                    tx.javaClass.getMethod("close").invoke(tx)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun callUserServiceSetSkipScreenshot(
        bundle: Bundle,
        skip: Boolean
    ): SkipInvocationOutcome {
        val svc = bindOrGetUserService()
            ?: return SkipInvocationOutcome(
                success = false,
                error = "IllegalStateException: Gagal menyambungkan Shizuku UserService (timeout atau ditolak)."
            )

        val rawJson = try {
            svc.setSurfaceControlSkipScreenshot(bundle, skip)
        } catch (t: Throwable) {
            unbindUserServiceInternal()
            return SkipInvocationOutcome(
                success = false,
                error = "RemoteException/Binder: ${formatThrowable(t)}"
            )
        }

        return try {
            val json = JSONObject(rawJson)
            val ok = json.optBoolean("success", false)
            if (ok) {
                SkipInvocationOutcome(
                    success = true,
                    detail = json.optString(
                        "detail",
                        "Berhasil di UserService Shizuku (uid=${json.optInt("uid", -1)})."
                    )
                )
            } else {
                SkipInvocationOutcome(
                    success = false,
                    error = json.optString("error", "Error tidak diketahui dari UserService: $rawJson")
                )
            }
        } catch (t: Throwable) {
            SkipInvocationOutcome(
                success = false,
                error = "ParseError ($rawJson): ${formatThrowable(t)}"
            )
        }
    }

    private suspend fun bindOrGetUserService(): IControllerUhidService? {
        synchronized(shizukuLock) {
            val existing = boundService
            if (existing != null && existing.asBinder().isBinderAlive) {
                return existing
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
            .version(BuildConfig.VERSION_CODE * 100 + 12)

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
            Logger.log(TAG, "Shizuku.bindUserService error: ${t.message}")
            synchronized(shizukuLock) {
                boundArgs = null
                boundConn = null
                boundService = null
            }
            return null
        }

        val result = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            deferred.await()
        }
        if (result == null) {
            unbindUserServiceInternal()
        }
        return result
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

    private fun removeOverlayViewOnly() {
        val view = overlayView
        val wm = overlayWm
        if (view != null && wm != null) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
        overlayView = null
        overlayWm = null
        overlayLp = null
        overlayStatusText = null
        overlayWindowTypeText = null
        overlayLayoutFlag = 0
    }

    private fun resolveTarget(context: Context?): Pair<WindowManager?, Int> {
        val accService = if (KeyboardAccessibilityService.isConnected.value) {
            KeyboardAccessibilityService.instance
        } else {
            null
        }
        val accWm = accService?.getSystemService(WindowManager::class.java)
        if (accWm != null) {
            return Pair(accWm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        val appWm = context?.getSystemService(WindowManager::class.java)
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return Pair(appWm, flag)
    }

    private fun layoutFlagName(flag: Int): String {
        return when (flag) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY -> "TYPE_ACCESSIBILITY_OVERLAY"
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY -> "TYPE_APPLICATION_OVERLAY"
            else -> "TYPE_$flag"
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayBoxView(context: Context, flagName: String): LinearLayout {
        val density = context.resources.displayMetrics.density
        val padPx = (12 * density).roundToInt()
        val strokePx = (3 * density).roundToInt().coerceAtLeast(2)
        val cornerPx = 18 * density

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#FFE600"))
            setStroke(strokePx, Color.parseColor("#111827"))
            cornerRadius = cornerPx
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = bg
            setPadding(padPx, padPx, padPx, padPx)
            tag = "screen_record_test_overlay_box"
        }

        val titleView = TextView(context).apply {
            text = context.getString(R.string.record_hide_overlay_title)
            setTextColor(Color.parseColor("#111827"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        val typeView = TextView(context).apply {
            text = flagName
            setTextColor(Color.parseColor("#374151"))
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, (2 * density).roundToInt(), 0, (4 * density).roundToInt())
        }
        overlayWindowTypeText = typeView

        val statusView = TextView(context).apply {
            text = "Mode: Normal"
            setTextColor(Color.parseColor("#111827"))
            textSize = 11f
            gravity = Gravity.CENTER
        }
        overlayStatusText = statusView

        val hintView = TextView(context).apply {
            text = context.getString(R.string.record_hide_overlay_drag_hint)
            setTextColor(Color.parseColor("#4B5563"))
            textSize = 10f
            gravity = Gravity.CENTER
            setPadding(0, (4 * density).roundToInt(), 0, (6 * density).roundToInt())
        }

        val btnLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val minTouchPx = (48 * density).roundToInt()
        val closeButton = Button(context).apply {
            text = context.getString(R.string.record_hide_overlay_close)
            tag = "screen_record_test_close_button"
            contentDescription = context.getString(R.string.record_hide_overlay_close)
            minWidth = minTouchPx
            minHeight = minTouchPx
            setPadding((16 * density).roundToInt(), 0, (16 * density).roundToInt(), 0)
            setBackgroundColor(Color.parseColor("#111827"))
            setTextColor(Color.WHITE)
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                hideTestBox()
            }
        }

        container.addView(titleView)
        container.addView(typeView)
        container.addView(
            statusView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        container.addView(hintView)
        container.addView(closeButton, btnLp)

        // Geser kotak di layar
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        container.setOnTouchListener { _, event ->
            val wm = overlayWm ?: return@setOnTouchListener false
            val lp = overlayLp ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm = context.resources.displayMetrics
                    val maxX = (dm.widthPixels - lp.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - lp.height).coerceAtLeast(0)
                    lp.x = (startX + (event.rawX - downRawX).roundToInt()).coerceIn(0, maxX)
                    lp.y = (startY + (event.rawY - downRawY).roundToInt()).coerceIn(0, maxY)
                    try {
                        wm.updateViewLayout(container, lp)
                    } catch (_: Throwable) {
                    }
                    true
                }
                else -> false
            }
        }

        return container
    }

    private fun updateFloatingBoxLabels() {
        val statusView = overlayStatusText ?: return
        val state = _uiState.value
        val activeNames = ArrayList<String>(3)
        if (state.methodA.status == HideMethodStatus.ACTIVE) activeNames.add("a.FLAG_SECURE")
        if (state.methodB.status == HideMethodStatus.ACTIVE) activeNames.add("b.AppSkip")
        if (state.methodC.status == HideMethodStatus.ACTIVE) activeNames.add("c.ShizukuSkip")

        statusView.text = if (activeNames.isEmpty()) {
            "Mode: Normal\n(Terlihat di rekaman)"
        } else {
            "Aktif:\n${activeNames.joinToString("\n")}"
        }
        overlayWindowTypeText?.text = layoutFlagName(overlayLayoutFlag)
    }

    private fun formatThrowable(t: Throwable): String {
        var root: Throwable = t
        while (root is InvocationTargetException && root.targetException != null) {
            root = root.targetException
        }
        val causeSuffix = root.cause?.let { c ->
            " | cause=${c.javaClass.name}: ${c.message ?: "-"}"
        } ?: ""
        return "${root.javaClass.name}: ${root.message ?: "(tanpa pesan)"}$causeSuffix"
    }
}
