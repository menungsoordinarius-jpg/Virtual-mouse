package com.sanny.pointertest

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcelable
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.FileDescriptor
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku UserService untuk membuat perangkat keyboard & mouse virtual UHID (/dev/uhid),
 * serta tes kelayakan kunci layar sentuh EVIOCGRAB.
 */
@Keep
class ControllerUhidUserService : IControllerUhidService.Stub {

    private var serviceContext: Context? = null

    @Keep
    constructor() : super()

    @Keep
    constructor(context: Context) : super() {
        serviceContext = context
    }

    companion object {
        internal val MOUSE_REPORT_DESCRIPTOR: ByteArray
            get() = UhidCoreEngine.MOUSE_REPORT_DESCRIPTOR
    }

    private val coreEngine = UhidCoreEngine {
        TouchGrabNative.ensureLoaded(serviceContext)
    }

    // State tes kelayakan kunci layar sentuh EVIOCGRAB (terpisah dari UHID keyboard/mouse)
    private val touchGrabLifecycleLock = Any()
    private val touchGrabStateLock = Any()

    @Volatile
    private var touchGrabSessionId: Long = 0L

    @Volatile
    private var touchGrabStopFlag: AtomicBoolean? = null

    private var touchGrabWorkerThread: Thread? = null
    private var touchGrabDeathToken: IBinder? = null
    private var touchGrabDeathRecipient: IBinder.DeathRecipient? = null
    private var activeTouchGrabCallback: ITouchGrabEventCallback? = null

    private var tgRunning: Boolean = false
    private var tgCompleted: Boolean = false
    private var tgSuccess: Boolean = false
    private var tgScreenRestored: Boolean = true
    private var tgDevicePath: String = ""
    private var tgDeviceName: String = ""
    private var tgIoctlMethod: String = ""
    private var tgGrabRc: Int = -1
    private var tgUngrabRc: Int = -1
    private var tgCloseRc: Int = -1
    private var tgTotalEvents: Long = 0L
    private var tgSynEvents: Long = 0L
    private var tgAbsEvents: Long = 0L
    private var tgKeyEvents: Long = 0L
    private var tgStartElapsedMs: Long = 0L
    private var tgEndElapsedMs: Long = 0L
    private var tgDurationMs: Long = 5000L
    private var tgReleaseReason: String = ""
    private var tgErrorMessage: String = ""
    private var tgLogSeq: Long = 0L
    private val tgLogs = ArrayList<Pair<Long, String>>()

    // DeathRecipient khusus Kunci Sentuh Sistem di UserService
    private val sysTouchLockDeathLock = Any()
    private var sysTouchLockDeathToken: IBinder? = null
    private var sysTouchLockDeathRecipient: IBinder.DeathRecipient? = null

    override fun openKeyboard(): Boolean = coreEngine.openKeyboard()

    override fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean =
        coreEngine.sendKeyReport(modifierMask, keyCodes)

    override fun closeKeyboard() = coreEngine.closeKeyboard()

    override fun openMouse(): Boolean = coreEngine.openMouse()

    override fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean =
        coreEngine.sendMouseReport(buttonsMask, dx, dy, wheel)

    override fun closeMouse() = coreEngine.closeMouse()

    override fun getMouseDebugInfo(): String = coreEngine.getMouseDebugInfo()

    override fun getLastError(): String = coreEngine.lastErrorMessage

    override fun startTouchGrabTest(clientToken: IBinder?, durationMs: Long): Boolean {
        return startTouchGrabSessionInternal(clientToken, durationMs, null)
    }

    override fun startTouchGrabStreamTest(
        clientToken: IBinder?,
        durationMs: Long,
        callback: ITouchGrabEventCallback?
    ): Boolean {
        return startTouchGrabSessionInternal(clientToken, durationMs, callback)
    }

    private fun startTouchGrabSessionInternal(
        clientToken: IBinder?,
        durationMs: Long,
        callback: ITouchGrabEventCallback?
    ): Boolean {
        val safeDurationMs = durationMs.coerceIn(1000L, 15_000L)
        stopSystemTouchLockInternal("devtools_test")
        stopTouchGrabTestInternal("restart_tes_baru")

        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(touchGrabLifecycleLock) {
            sessionId = ++touchGrabSessionId
            touchGrabStopFlag = stopFlag
            activeTouchGrabCallback = callback
        }

        synchronized(touchGrabStateLock) {
            tgRunning = true
            tgCompleted = false
            tgSuccess = false
            tgScreenRestored = true
            tgDevicePath = ""
            tgDeviceName = ""
            tgIoctlMethod = ""
            tgGrabRc = -1
            tgUngrabRc = -1
            tgCloseRc = -1
            tgTotalEvents = 0L
            tgSynEvents = 0L
            tgAbsEvents = 0L
            tgKeyEvents = 0L
            tgStartElapsedMs = SystemClock.elapsedRealtime()
            tgEndElapsedMs = 0L
            tgDurationMs = safeDurationMs
            tgReleaseReason = ""
            tgErrorMessage = ""
            tgLogSeq = 0L
            tgLogs.clear()
        }

        if (clientToken != null) {
            val dr = IBinder.DeathRecipient {
                appendTouchGrabLog("Proses aplikasi klien mati (binderDied); segera melepas kunci sentuh.")
                stopTouchGrabTest("aplikasi_ditutup_mendadak")
            }
            try {
                clientToken.linkToDeath(dr, 0)
                synchronized(touchGrabLifecycleLock) {
                    if (sessionId == touchGrabSessionId) {
                        touchGrabDeathToken = clientToken
                        touchGrabDeathRecipient = dr
                    } else {
                        try {
                            clientToken.unlinkToDeath(dr, 0)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (t: Throwable) {
                appendTouchGrabLog("Peringatan linkToDeath gagal: ${t.message}")
            }
        }

        val worker = Thread({
            runTouchGrabTestSession(sessionId, stopFlag, safeDurationMs, callback)
        }, "TouchGrabTestWorker").apply {
            isDaemon = true
        }

        synchronized(touchGrabLifecycleLock) {
            if (sessionId == touchGrabSessionId && !stopFlag.get()) {
                touchGrabWorkerThread = worker
                worker.start()
                return true
            }
            if (activeTouchGrabCallback === callback) {
                activeTouchGrabCallback = null
            }
        }
        return false
    }

    override fun stopTouchGrabTest(reason: String?) {
        stopTouchGrabTestInternal(reason?.takeIf { it.isNotBlank() } ?: "dihentikan_pengguna")
    }

    override fun getTouchGrabTestStatus(): String {
        synchronized(touchGrabStateLock) {
            val now = SystemClock.elapsedRealtime()
            val elapsed = if (tgStartElapsedMs > 0L) {
                val endRef = if (!tgRunning && tgEndElapsedMs > 0L) tgEndElapsedMs else now
                (endRef - tgStartElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val remaining = if (tgRunning) {
                (tgDurationMs - elapsed).coerceAtLeast(0L)
            } else {
                0L
            }
            val json = JSONObject().apply {
                put("running", tgRunning)
                put("completed", tgCompleted)
                put("success", tgSuccess)
                put("screenRestored", tgScreenRestored)
                put("devicePath", tgDevicePath)
                put("deviceName", tgDeviceName)
                put("ioctlMethod", tgIoctlMethod)
                put("grabRc", tgGrabRc)
                put("ungrabRc", tgUngrabRc)
                put("closeRc", tgCloseRc)
                put("totalEvents", tgTotalEvents)
                put("synEvents", tgSynEvents)
                put("absEvents", tgAbsEvents)
                put("keyEvents", tgKeyEvents)
                put("elapsedMs", elapsed)
                put("remainingMs", remaining)
                put("releaseReason", tgReleaseReason)
                put("errorMessage", tgErrorMessage)
                val arr = JSONArray()
                for ((seq, msg) in tgLogs) {
                    arr.put(
                        JSONObject().apply {
                            put("seq", seq)
                            put("msg", msg)
                        }
                    )
                }
                put("logs", arr)
            }
            return json.toString()
        }
    }

    override fun startSystemTouchLock(
        clientToken: IBinder?,
        callback: ITouchGrabEventCallback?
    ): Boolean {
        if (callback == null) {
            return false
        }
        stopTouchGrabTestInternal("diganti_kunci_sentuh_sistem")
        synchronized(sysTouchLockDeathLock) {
            unlinkSysTouchLockDeathRecipientLocked()
        }

        if (clientToken != null) {
            val dr = IBinder.DeathRecipient {
                stopSystemTouchLockInternal("client_binder_died")
            }
            try {
                clientToken.linkToDeath(dr, 0)
                synchronized(sysTouchLockDeathLock) {
                    sysTouchLockDeathToken = clientToken
                    sysTouchLockDeathRecipient = dr
                }
            } catch (_: Throwable) {}
        }

        val ok = coreEngine.startSystemTouchLock(object : UhidCoreEngine.TouchLockCallbacks {
            override fun onTouchBatch(
                rawEventsDelta: Int,
                synFramesDelta: Int,
                slots: IntArray,
                trackingIds: IntArray,
                posX: IntArray,
                posY: IntArray,
                fingerActions: IntArray,
                elapsedMs: Long
            ): Boolean {
                return try {
                    callback.onTouchBatch(
                        rawEventsDelta,
                        synFramesDelta,
                        slots,
                        trackingIds,
                        posX,
                        posY,
                        fingerActions,
                        elapsedMs
                    )
                    true
                } catch (_: Throwable) {
                    false
                }
            }

            override fun onTouchLockCompleted(
                success: Boolean,
                releaseReason: String,
                errorMessage: String,
                screenRestored: Boolean
            ) {
                synchronized(sysTouchLockDeathLock) {
                    unlinkSysTouchLockDeathRecipientLocked()
                }
                try {
                    callback.onTestCompleted(success, releaseReason, errorMessage, screenRestored)
                } catch (_: Throwable) {}
            }
        })

        if (!ok) {
            synchronized(sysTouchLockDeathLock) {
                unlinkSysTouchLockDeathRecipientLocked()
            }
        }
        return ok
    }

    override fun sendSystemTouchLockHeartbeat() {
        coreEngine.sendSystemTouchLockHeartbeat()
    }

    override fun stopSystemTouchLock(reason: String?) {
        stopSystemTouchLockInternal(reason?.takeIf { it.isNotBlank() } ?: "dihentikan")
    }

    override fun getSystemTouchLockAbsRange(): IntArray {
        return coreEngine.getSystemTouchLockAbsRange()
    }

    override fun destroy() {
        stopTouchGrabTestInternal("service_destroy")
        synchronized(sysTouchLockDeathLock) {
            unlinkSysTouchLockDeathRecipientLocked()
        }
        coreEngine.destroyAll("service_destroy")
        System.exit(0)
    }

    // =====================================================================
    // Tes Kelayakan Kunci Layar Sentuh (DevTools EVIOCGRAB)
    // =====================================================================

    private fun emitParserToAidl(
        parser: UhidCoreEngine.RawTouchStreamParser,
        callback: ITouchGrabEventCallback,
        elapsedMs: Long
    ): Boolean {
        if (!parser.hasBatchData()) return true
        val arrs = parser.buildArrays()
        return try {
            callback.onTouchBatch(
                parser.batchRawEvents,
                parser.batchSynFrames,
                arrs[0],
                arrs[1],
                arrs[2],
                arrs[3],
                arrs[4],
                elapsedMs
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun appendTouchGrabLog(message: String) {
        synchronized(touchGrabStateLock) {
            tgLogSeq++
            tgLogs.add(Pair(tgLogSeq, message))
            if (tgLogs.size > 120) {
                tgLogs.removeAt(0)
            }
        }
        val cb = synchronized(touchGrabLifecycleLock) { activeTouchGrabCallback }
        if (cb != null) {
            try {
                cb.onTestLog(message)
            } catch (_: Throwable) {}
        }
    }

    private fun stopTouchGrabTestInternal(reason: String) {
        val worker: Thread?
        synchronized(touchGrabLifecycleLock) {
            touchGrabSessionId++
            touchGrabStopFlag?.set(true)
            worker = touchGrabWorkerThread
            unlinkDeathRecipientLocked()
        }
        synchronized(touchGrabStateLock) {
            if (tgRunning && tgReleaseReason.isBlank()) {
                tgReleaseReason = reason
            }
        }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(800L)
            } catch (_: InterruptedException) {}
        }
    }

    private fun unlinkDeathRecipientLocked() {
        val token = touchGrabDeathToken
        val dr = touchGrabDeathRecipient
        touchGrabDeathToken = null
        touchGrabDeathRecipient = null
        if (token != null && dr != null) {
            try {
                token.unlinkToDeath(dr, 0)
            } catch (_: Throwable) {}
        }
    }

    private fun stopSystemTouchLockInternal(reason: String) {
        synchronized(sysTouchLockDeathLock) {
            unlinkSysTouchLockDeathRecipientLocked()
        }
        coreEngine.stopSystemTouchLock(reason)
    }

    private fun unlinkSysTouchLockDeathRecipientLocked() {
        val token = sysTouchLockDeathToken
        val dr = sysTouchLockDeathRecipient
        sysTouchLockDeathToken = null
        sysTouchLockDeathRecipient = null
        if (token != null && dr != null) {
            try {
                token.unlinkToDeath(dr, 0)
            } catch (_: Throwable) {}
        }
    }

    private fun runTouchGrabTestSession(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        durationMs: Long,
        callback: ITouchGrabEventCallback?
    ) {
        try {
            appendTouchGrabLog("Memulai pencarian /dev/input/eventN touchscreen (getevent -p, prioritas gcore)...")
            val candidate = UhidCoreEngine.findTouchscreenCandidate { err -> appendTouchGrabLog(err) }
            if (candidate == null) {
                synchronized(touchGrabStateLock) {
                    tgRunning = false
                    tgCompleted = true
                    tgSuccess = false
                    tgScreenRestored = true
                    tgEndElapsedMs = SystemClock.elapsedRealtime()
                    tgReleaseReason = "device_tidak_ditemukan"
                    tgErrorMessage = "Device touchscreen (gcore / multitouch) tidak ditemukan di /dev/input/."
                }
                appendTouchGrabLog("GAGAL: Device touchscreen (gcore) tidak ditemukan.")
                return
            }

            synchronized(touchGrabStateLock) {
                tgDevicePath = candidate.path
                tgDeviceName = candidate.name
            }
            appendTouchGrabLog("Device ditemukan: ${candidate.path} (name=\"${candidate.name}\", gcore=${candidate.isGcore})")

            val jniReady = TouchGrabNative.ensureLoaded(serviceContext)
            appendTouchGrabLog("Status JNI libtouchgrab.so: ready=$jniReady (${TouchGrabNative.loadDetail})")

            if (jniReady) {
                runTouchGrabWithJni(sessionId, stopFlag, durationMs, candidate, callback)
            } else {
                runTouchGrabWithHiddenApiFallback(sessionId, stopFlag, durationMs, candidate, callback)
            }
        } catch (t: Throwable) {
            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = false
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                if (tgReleaseReason.isBlank()) tgReleaseReason = "exception"
                tgErrorMessage = "${t.javaClass.simpleName}: ${t.message}"
            }
            appendTouchGrabLog("ERROR tak terduga: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (callback != null) {
                var finalSuccess = false
                var finalReason = ""
                var finalErr = ""
                var finalRestored = true
                synchronized(touchGrabStateLock) {
                    finalSuccess = tgSuccess
                    finalReason = tgReleaseReason
                    finalErr = tgErrorMessage
                    finalRestored = tgScreenRestored
                }
                try {
                    callback.onTestCompleted(finalSuccess, finalReason, finalErr, finalRestored)
                } catch (_: Throwable) {}
            }
            synchronized(touchGrabLifecycleLock) {
                if (touchGrabWorkerThread === Thread.currentThread()) {
                    touchGrabWorkerThread = null
                }
                if (activeTouchGrabCallback === callback) {
                    activeTouchGrabCallback = null
                }
                unlinkDeathRecipientLocked()
            }
        }
    }

    private fun runTouchGrabWithJni(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        durationMs: Long,
        candidate: UhidCoreEngine.TouchCandidate,
        callback: ITouchGrabEventCallback?
    ) {
        val methodDesc = "JNI native ioctl(fd, 0x40044590, 1/0) [${TouchGrabNative.loadDetail}]"
        synchronized(touchGrabStateLock) {
            tgIoctlMethod = methodDesc
        }
        appendTouchGrabLog("Cara ioctl yang dipakai: $methodDesc")

        val fd = TouchGrabNative.nativeOpenReadOnlyNonBlock(candidate.path)
        if (fd < 0) {
            val errStr = "${TouchGrabNative.nativeStrError(fd)} (errno=${-fd})"
            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = false
                tgScreenRestored = true
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                tgReleaseReason = "gagal_open"
                tgErrorMessage = "Gagal membuka ${candidate.path}: $errStr"
            }
            appendTouchGrabLog("GAGAL open(${candidate.path}): $errStr")
            return
        }

        val kernelName = TouchGrabNative.nativeGetDeviceName(fd)
        if (!kernelName.isNullOrBlank()) {
            synchronized(touchGrabStateLock) {
                tgDeviceName = kernelName
            }
            appendTouchGrabLog("Konfirmasi EVIOCGNAME: \"$kernelName\" (fd=$fd)")
        }

        val completedReason = "selesai_${(durationMs / 1000L).coerceAtLeast(1L)}_detik"
        val totalSeconds = (durationMs / 1000L).toInt().coerceAtLeast(1)

        var grabSuccess = false
        var ungrabRc = -1
        var closeRc = -1
        var loopError = ""
        var totalEvents = 0L
        var synEvents = 0L
        var absEvents = 0L
        var keyEvents = 0L

        try {
            val grabRc = TouchGrabNative.nativeIoctlGrab(fd, 1)
            synchronized(touchGrabStateLock) {
                tgGrabRc = grabRc
            }
            if (grabRc != 0) {
                val errStr = "${TouchGrabNative.nativeStrError(grabRc)} (errno=${-grabRc})"
                loopError = "Gagal ioctl EVIOCGRAB(0x40044590, 1): $errStr"
                appendTouchGrabLog("GAGAL EVIOCGRAB(1): $errStr")
                return
            }

            grabSuccess = true
            val startMs = SystemClock.elapsedRealtime()
            val deadlineMs = startMs + durationMs
            synchronized(touchGrabStateLock) {
                tgStartElapsedMs = startMs
            }
            appendTouchGrabLog(
                "EVIOCGRAB(0x40044590, arg=1) BERHASIL! Layar dikunci selama ${durationMs / 1000.0} detik. " +
                    if (callback != null) {
                        "UserService mengirim event sentuh mentah lewat callback..."
                    } else {
                        "UserService membaca event sentuh sendiri..."
                    }
            )
            if (callback != null) {
                try {
                    callback.onTouchBatch(
                        0,
                        0,
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        0L
                    )
                } catch (_: Throwable) {}
            }

            val batchStats = if (callback == null) LongArray(4) else null
            val rawCap = 256
            val rawTypes = if (callback != null) IntArray(rawCap) else null
            val rawCodes = if (callback != null) IntArray(rawCap) else null
            val rawValues = if (callback != null) IntArray(rawCap) else null
            val parser = if (callback != null) UhidCoreEngine.RawTouchStreamParser() else null

            var nextSecReport = 1
            while (!stopFlag.get() && sessionId == touchGrabSessionId) {
                val now = SystemClock.elapsedRealtime()
                if (now >= deadlineMs) {
                    synchronized(touchGrabStateLock) {
                        if (tgReleaseReason.isBlank()) {
                            tgReleaseReason = completedReason
                        }
                    }
                    break
                }
                val rem = (deadlineMs - now).coerceAtLeast(1L)
                val pollMs = minOf(if (callback != null) 16L else 30L, rem).toInt()

                if (callback != null && parser != null && rawTypes != null && rawCodes != null && rawValues != null) {
                    val count = TouchGrabNative.nativePollAndReadRawEvents(
                        fd, pollMs, rawTypes, rawCodes, rawValues, rawCap
                    )
                    if (count < 0) {
                        val errStr = "${TouchGrabNative.nativeStrError(count)} (errno=${-count})"
                        loopError = "Error membaca event mentah dari ${candidate.path}: $errStr"
                        appendTouchGrabLog("ERROR read/poll: $errStr")
                        break
                    }
                    if (count > 0) {
                        parser.resetBatch()
                        for (i in 0 until count) {
                            parser.feed(rawTypes[i], rawCodes[i], rawValues[i])
                        }
                        totalEvents += parser.batchRawEvents
                        synEvents += parser.batchSynFrames
                        absEvents += parser.batchAbsEvents
                        keyEvents += parser.batchKeyEvents
                        synchronized(touchGrabStateLock) {
                            tgTotalEvents = totalEvents
                            tgSynEvents = synEvents
                            tgAbsEvents = absEvents
                            tgKeyEvents = keyEvents
                        }
                        val elapsedNowMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                        if (!emitParserToAidl(parser, callback, elapsedNowMs)) {
                            synchronized(touchGrabStateLock) {
                                if (tgReleaseReason.isBlank()) tgReleaseReason = "callback_terputus"
                            }
                            break
                        }
                    }
                } else if (batchStats != null) {
                    val rc = TouchGrabNative.nativePollAndReadEvents(fd, pollMs, batchStats)
                    if (rc < 0) {
                        val errStr = "${TouchGrabNative.nativeStrError(rc)} (errno=${-rc})"
                        loopError = "Error membaca event dari ${candidate.path}: $errStr"
                        appendTouchGrabLog("ERROR read/poll: $errStr")
                        break
                    }
                    if (rc > 0) {
                        totalEvents += batchStats[0]
                        synEvents += batchStats[1]
                        absEvents += batchStats[2]
                        keyEvents += batchStats[3]
                        synchronized(touchGrabStateLock) {
                            tgTotalEvents = totalEvents
                            tgSynEvents = synEvents
                            tgAbsEvents = absEvents
                            tgKeyEvents = keyEvents
                        }
                    }

                    val elapsedSec = ((SystemClock.elapsedRealtime() - startMs) / 1000L).toInt()
                    if (elapsedSec >= nextSecReport && nextSecReport <= totalSeconds) {
                        appendTouchGrabLog(
                            "Detik ke-$nextSecReport terkunci: terbaca total=$totalEvents event " +
                                "(SYN=$synEvents, ABS=$absEvents, KEY=$keyEvents)"
                        )
                        nextSecReport++
                    }
                }
            }
        } finally {
            if (grabSuccess) {
                ungrabRc = TouchGrabNative.nativeIoctlGrab(fd, 0)
                val ungrabDesc = if (ungrabRc == 0) {
                    "OK (0)"
                } else {
                    "${TouchGrabNative.nativeStrError(ungrabRc)} (errno=${-ungrabRc})"
                }
                appendTouchGrabLog("Melepas kunci: ioctl(EVIOCGRAB, arg=0) -> $ungrabDesc")
            }

            closeRc = TouchGrabNative.nativeCloseFd(fd)
            val closeDesc = if (closeRc == 0) {
                "OK (0)"
            } else {
                "${TouchGrabNative.nativeStrError(closeRc)} (errno=${-closeRc})"
            }
            appendTouchGrabLog("Menutup fd=$fd: close() -> $closeDesc")

            val restored = if (!grabSuccess) {
                closeRc == 0
            } else {
                (ungrabRc == 0 && closeRc == 0)
            }

            val finalReason = synchronized(touchGrabStateLock) {
                if (tgReleaseReason.isBlank()) {
                    tgReleaseReason = if (loopError.isNotBlank()) "error" else completedReason
                }
                tgReleaseReason
            }

            val finalSuccess = grabSuccess && loopError.isBlank() && restored
            val combinedErr = buildString {
                if (loopError.isNotBlank()) append(loopError)
                if (grabSuccess && ungrabRc != 0) {
                    if (isNotEmpty()) append(" | ")
                    append("Gagal ungrab EVIOCGRAB(0): ${TouchGrabNative.nativeStrError(ungrabRc)} (errno=${-ungrabRc})")
                }
                if (closeRc != 0) {
                    if (isNotEmpty()) append(" | ")
                    append("Gagal close(fd): ${TouchGrabNative.nativeStrError(closeRc)} (errno=${-closeRc})")
                }
            }

            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = finalSuccess
                tgUngrabRc = ungrabRc
                tgCloseRc = closeRc
                tgScreenRestored = restored
                tgTotalEvents = totalEvents
                tgSynEvents = synEvents
                tgAbsEvents = absEvents
                tgKeyEvents = keyEvents
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                tgErrorMessage = combinedErr
            }

            appendTouchGrabLog(
                "Ringkasan UserService: berhasil=$finalSuccess | alasan=$finalReason | " +
                    "totalEvent=$totalEvents (SYN=$synEvents, ABS=$absEvents, KEY=$keyEvents) | " +
                    "layarKembaliNormal=$restored"
            )
        }
    }

    private fun runTouchGrabWithHiddenApiFallback(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        durationMs: Long,
        candidate: UhidCoreEngine.TouchCandidate,
        callback: ITouchGrabEventCallback?
    ) {
        val methodDesc = "Fallback HiddenApiBypass android.system.Os.ioctlInt(0x40044590, Int32Ref) + Os.close(fd)"
        synchronized(touchGrabStateLock) {
            tgIoctlMethod = methodDesc
        }
        appendTouchGrabLog("Cara ioctl yang dipakai: $methodDesc")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
                appendTouchGrabLog("HiddenApiBypass.addHiddenApiExemptions(\"\") berhasil di proses UserService.")
            } catch (t: Throwable) {
                appendTouchGrabLog("HiddenApiBypass gagal: ${t.message}")
            }
        }

        val ioctlIntMethod: Method
        val int32RefCtor: Constructor<*>
        try {
            val int32RefClass = Class.forName("android.system.Int32Ref")
            int32RefCtor = int32RefClass.getDeclaredConstructor(Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }
            ioctlIntMethod = Os::class.java.getDeclaredMethod(
                "ioctlInt",
                FileDescriptor::class.java,
                Int::class.javaPrimitiveType,
                int32RefClass
            ).apply {
                isAccessible = true
            }
        } catch (t: Throwable) {
            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = false
                tgScreenRestored = true
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                tgReleaseReason = "ioctl_tidak_tersedia"
                tgErrorMessage = "JNI gagal dimuat (${TouchGrabNative.loadDetail}) dan Os.ioctlInt tidak tersedia: ${t.message}"
            }
            appendTouchGrabLog("GAGAL refleksi Os.ioctlInt: ${t.message}")
            return
        }

        val fd: FileDescriptor
        try {
            fd = Os.open(candidate.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = false
                tgScreenRestored = true
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                tgReleaseReason = "gagal_open"
                tgErrorMessage = "Gagal Os.open(${candidate.path}): errno=${e.errno} (${e.message})"
            }
            appendTouchGrabLog("GAGAL Os.open(${candidate.path}): errno=${e.errno} (${e.message})")
            return
        }

        val completedReason = "selesai_${(durationMs / 1000L).coerceAtLeast(1L)}_detik"
        val totalSeconds = (durationMs / 1000L).toInt().coerceAtLeast(1)

        var grabSuccess = false
        var ungrabRc = -1
        var closeRc = -1
        var loopError = ""
        var totalEvents = 0L
        var synEvents = 0L
        var absEvents = 0L
        var keyEvents = 0L
        val eventStructSize = if (Process.is64Bit()) 24 else 16
        val readBuf = ByteArray(eventStructSize * 64)
        val bb = ByteBuffer.wrap(readBuf).order(ByteOrder.LITTLE_ENDIAN)
        val pollFds = arrayOf(StructPollfd().apply {
            this.fd = fd
            this.events = OsConstants.POLLIN.toShort()
        })
        val parser = if (callback != null) UhidCoreEngine.RawTouchStreamParser() else null

        try {
            try {
                val argOne = int32RefCtor.newInstance(1)
                ioctlIntMethod.invoke(null, fd, TouchGrabNative.EVIOCGRAB_CMD, argOne)
                grabSuccess = true
                synchronized(touchGrabStateLock) {
                    tgGrabRc = 0
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                val errnoVal = (cause as? ErrnoException)?.errno ?: -1
                synchronized(touchGrabStateLock) {
                    tgGrabRc = -errnoVal
                }
                loopError = "Gagal Os.ioctlInt EVIOCGRAB(1): ${cause.javaClass.simpleName}: ${cause.message}"
                appendTouchGrabLog("GAGAL Os.ioctlInt EVIOCGRAB(1): $loopError")
                return
            }

            val startMs = SystemClock.elapsedRealtime()
            val deadlineMs = startMs + durationMs
            synchronized(touchGrabStateLock) {
                tgStartElapsedMs = startMs
            }
            appendTouchGrabLog(
                "Os.ioctlInt(EVIOCGRAB, 1) BERHASIL! Mengunci layar selama ${durationMs / 1000.0} detik..."
            )
            if (callback != null) {
                try {
                    callback.onTouchBatch(
                        0,
                        0,
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        IntArray(0),
                        0L
                    )
                } catch (_: Throwable) {}
            }

            var nextSecReport = 1
            while (!stopFlag.get() && sessionId == touchGrabSessionId) {
                val now = SystemClock.elapsedRealtime()
                if (now >= deadlineMs) {
                    synchronized(touchGrabStateLock) {
                        if (tgReleaseReason.isBlank()) tgReleaseReason = completedReason
                    }
                    break
                }
                val rem = (deadlineMs - now).coerceAtLeast(1L)
                val pollMs = minOf(if (callback != null) 16L else 30L, rem).toInt()
                try {
                    pollFds[0].revents = 0
                    val prc = Os.poll(pollFds, pollMs)
                    if (prc > 0 && (pollFds[0].revents.toInt() and OsConstants.POLLIN) != 0) {
                        parser?.resetBatch()
                        while (true) {
                            val n = try {
                                Os.read(fd, readBuf, 0, readBuf.size)
                            } catch (e: ErrnoException) {
                                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else throw e
                            }
                            if (n <= 0) break
                            val count = n / eventStructSize
                            val typeOffset = if (eventStructSize == 24) 16 else 8
                            for (i in 0 until count) {
                                val base = i * eventStructSize
                                val type = bb.getShort(base + typeOffset).toInt() and 0xFFFF
                                val code = bb.getShort(base + typeOffset + 2).toInt() and 0xFFFF
                                val value = bb.getInt(base + typeOffset + 4)
                                totalEvents++
                                if (type == 0 && code == 0) synEvents++
                                else if (type == 3) absEvents++
                                else if (type == 1) keyEvents++
                                parser?.feed(type, code, value)
                            }
                            synchronized(touchGrabStateLock) {
                                tgTotalEvents = totalEvents
                                tgSynEvents = synEvents
                                tgAbsEvents = absEvents
                                tgKeyEvents = keyEvents
                            }
                            if (n < readBuf.size) break
                        }
                        if (callback != null && parser != null) {
                            val elapsedNowMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                            if (!emitParserToAidl(parser, callback, elapsedNowMs)) {
                                synchronized(touchGrabStateLock) {
                                    if (tgReleaseReason.isBlank()) tgReleaseReason = "callback_terputus"
                                }
                                break
                            }
                        }
                    }
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EINTR) {
                        loopError = "Error Os.poll/Os.read: errno=${e.errno} (${e.message})"
                        appendTouchGrabLog(loopError)
                        break
                    }
                }

                if (callback == null) {
                    val elapsedSec = ((SystemClock.elapsedRealtime() - startMs) / 1000L).toInt()
                    if (elapsedSec >= nextSecReport && nextSecReport <= totalSeconds) {
                        appendTouchGrabLog(
                            "Detik ke-$nextSecReport terkunci: terbaca total=$totalEvents event " +
                                "(SYN=$synEvents, ABS=$absEvents, KEY=$keyEvents)"
                        )
                        nextSecReport++
                    }
                }
            }
        } finally {
            if (grabSuccess) {
                try {
                    val argZero = int32RefCtor.newInstance(0)
                    ioctlIntMethod.invoke(null, fd, TouchGrabNative.EVIOCGRAB_CMD, argZero)
                    ungrabRc = 0
                    appendTouchGrabLog("Os.ioctlInt(EVIOCGRAB, Int32Ref(0)) -> OK (0)")
                } catch (t: Throwable) {
                    val cause = t.cause ?: t
                    val errnoVal = (cause as? ErrnoException)?.errno ?: 1
                    ungrabRc = -errnoVal
                    appendTouchGrabLog(
                        "Catatan Os.ioctlInt(EVIOCGRAB, Int32Ref(0)): ${cause.message} " +
                            "(Os.ioctlInt mengirim pointer &arg bukan NULL; kunci tetap dilepas oleh Os.close(fd))."
                    )
                }
            }
            try {
                Os.close(fd)
                closeRc = 0
                appendTouchGrabLog("Os.close(fd) -> OK (0) (kernel evdev_release melepas grab).")
            } catch (e: ErrnoException) {
                closeRc = -e.errno
                appendTouchGrabLog("GAGAL Os.close(fd): errno=${e.errno} (${e.message})")
            }

            val restored = closeRc == 0
            val finalReason = synchronized(touchGrabStateLock) {
                if (tgReleaseReason.isBlank()) {
                    tgReleaseReason = if (loopError.isNotBlank()) "error" else completedReason
                }
                tgReleaseReason
            }
            synchronized(touchGrabStateLock) {
                tgRunning = false
                tgCompleted = true
                tgSuccess = grabSuccess && loopError.isBlank() && restored
                tgUngrabRc = ungrabRc
                tgCloseRc = closeRc
                tgScreenRestored = restored
                tgTotalEvents = totalEvents
                tgSynEvents = synEvents
                tgAbsEvents = absEvents
                tgKeyEvents = keyEvents
                tgEndElapsedMs = SystemClock.elapsedRealtime()
                tgErrorMessage = loopError
            }
            appendTouchGrabLog(
                "Ringkasan UserService (fallback): berhasil=${grabSuccess && loopError.isBlank() && restored} | " +
                    "alasan=$finalReason | totalEvent=$totalEvents | layarKembaliNormal=$restored"
            )
        }
    }

    override fun setSurfaceControlSkipScreenshot(payload: Bundle?, skip: Boolean): String {
        val uid = Process.myUid()
        val pid = Process.myPid()
        val res = JSONObject().apply {
            put("uid", uid)
            put("pid", pid)
            put("skip", skip)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (_: Throwable) {
            }
        }

        if (payload == null) {
            res.put("success", false)
            res.put("error", "IllegalArgumentException: Bundle payload dari aplikasi bernilai null.")
            return res.toString()
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            res.put("success", false)
            res.put(
                "error",
                "UnsupportedOperationException: SurfaceControl Parcelable membutuhkan Android 10 (API 29+), perangkat saat ini API ${Build.VERSION.SDK_INT}."
            )
            return res.toString()
        }

        val receivedControls = ArrayList<Any>()
        var tx: Any? = null
        try {
            val scClass = Class.forName("android.view.SurfaceControl")
            payload.classLoader = scClass.classLoader

            @Suppress("DEPRECATION", "UNCHECKED_CAST")
            val batchList: ArrayList<Parcelable>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                payload.getParcelableArrayList("surfaceControls", scClass as Class<Parcelable>)
            } else {
                payload.getParcelableArrayList("surfaceControls")
            }

            if (!batchList.isNullOrEmpty()) {
                for (item in batchList) {
                    if (item != null) receivedControls.add(item)
                }
            } else {
                @Suppress("DEPRECATION", "UNCHECKED_CAST")
                val single: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    payload.getParcelable("surfaceControl", scClass as Class<Parcelable>)
                } else {
                    payload.getParcelable("surfaceControl")
                }
                if (single != null) {
                    receivedControls.add(single)
                }
            }

            if (receivedControls.isEmpty()) {
                res.put("success", false)
                res.put("error", "NullPointerException: SurfaceControl null/kosong setelah diterima lewat Binder di proses Shizuku.")
                return res.toString()
            }

            val isValidMethod = try {
                scClass.getMethod("isValid")
            } catch (_: Throwable) {
                null
            }
            val validControls = ArrayList<Any>(receivedControls.size)
            for (sc in receivedControls) {
                val valid = if (isValidMethod != null) {
                    try {
                        (isValidMethod.invoke(sc) as? Boolean) != false
                    } catch (_: Throwable) {
                        true
                    }
                } else {
                    true
                }
                if (valid) {
                    validControls.add(sc)
                }
            }

            if (validControls.isEmpty()) {
                res.put("success", false)
                res.put("error", "IllegalStateException: SurfaceControl di UserService tidak valid (isValid() == false).")
                return res.toString()
            }

            val txClass = Class.forName("android.view.SurfaceControl\$Transaction")
            tx = txClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

            val setSkipMethod = try {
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
                res.put("success", false)
                res.put(
                    "error",
                    "NoSuchMethodException: SurfaceControl.Transaction.setSkipScreenshot(SurfaceControl, boolean) tidak ditemukan di proses UserService (API ${Build.VERSION.SDK_INT})."
                )
                return res.toString()
            }

            for (sc in validControls) {
                setSkipMethod.invoke(tx, sc, skip)
            }
            txClass.getMethod("apply").invoke(tx)

            res.put("success", true)
            res.put("count", validControls.size)
            res.put(
                "detail",
                "SurfaceControl.Transaction.setSkipScreenshot(sc x${validControls.size}, $skip).apply() berhasil di proses Shizuku (uid=$uid, pid=$pid)."
            )
            return res.toString()
        } catch (t: Throwable) {
            var root: Throwable = t
            while (root is InvocationTargetException && root.targetException != null) {
                root = root.targetException
            }
            val causeSuffix = root.cause?.let { c ->
                " | cause=${c.javaClass.name}: ${c.message ?: "-"}"
            } ?: ""
            res.put("success", false)
            res.put("error", "${root.javaClass.name}: ${root.message ?: "(tanpa pesan)"}$causeSuffix")
            return res.toString()
        } finally {
            if (tx != null) {
                try {
                    tx.javaClass.getMethod("close").invoke(tx)
                } catch (_: Throwable) {
                }
            }
            for (sc in receivedControls) {
                try {
                    sc.javaClass.getMethod("release").invoke(sc)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
