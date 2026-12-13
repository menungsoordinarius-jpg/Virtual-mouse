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
import java.lang.reflect.InvocationTargetException
import org.json.JSONArray
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        private const val UHID_PATH = "/dev/uhid"
        private const val UHID_DESTROY = 1
        private const val UHID_START = 2
        private const val UHID_STOP = 3
        private const val UHID_OPEN = 4
        private const val UHID_CLOSE = 5
        private const val UHID_OUTPUT = 6
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val BUS_USB = 0x03

        // sizeof(struct uhid_event) = 4 (type) + 4372 (uhid_create2_req)
        private const val UHID_EVENT_SIZE = 4376

        // Deskriptor HID standar USB Boot Keyboard (6-key rollover + modifier byte)
        private val KEYBOARD_REPORT_DESCRIPTOR = byteArrayOf(
            0x05.toByte(), 0x01.toByte(), // Usage Page (Generic Desktop)
            0x09.toByte(), 0x06.toByte(), // Usage (Keyboard)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x05.toByte(), 0x07.toByte(), //   Usage Page (Keyboard/Keypad)
            0x19.toByte(), 0xE0.toByte(), //   Usage Minimum (224 = Left Ctrl)
            0x29.toByte(), 0xE7.toByte(), //   Usage Maximum (231 = Right GUI)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(), //   Report Size (1)
            0x95.toByte(), 0x08.toByte(), //   Report Count (8)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute) - Modifier
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x75.toByte(), 0x08.toByte(), //   Report Size (8)
            0x81.toByte(), 0x01.toByte(), //   Input (Constant) - Reserved
            0x95.toByte(), 0x06.toByte(), //   Report Count (6)
            0x75.toByte(), 0x08.toByte(), //   Report Size (8)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x65.toByte(), //   Logical Maximum (101)
            0x05.toByte(), 0x07.toByte(), //   Usage Page (Keyboard/Keypad)
            0x19.toByte(), 0x00.toByte(), //   Usage Minimum (0)
            0x29.toByte(), 0x65.toByte(), //   Usage Maximum (101)
            0x81.toByte(), 0x00.toByte(), //   Input (Data, Array) - 6 Keycodes
            0xC0.toByte()                 // End Collection
        )

        // Deskriptor HID standar Mouse Relatif (3 tombol + X + Y + Wheel)
        internal val MOUSE_REPORT_DESCRIPTOR = byteArrayOf(
            0x05.toByte(), 0x01.toByte(), // Usage Page (Generic Desktop)
            0x09.toByte(), 0x02.toByte(), // Usage (Mouse)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x09.toByte(), 0x01.toByte(), //   Usage (Pointer)
            0xA1.toByte(), 0x00.toByte(), //   Collection (Physical)
            0x05.toByte(), 0x09.toByte(), //     Usage Page (Button)
            0x19.toByte(), 0x01.toByte(), //     Usage Minimum (Button 1 = Left)
            0x29.toByte(), 0x03.toByte(), //     Usage Maximum (Button 3 = Middle)
            0x15.toByte(), 0x00.toByte(), //     Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //     Logical Maximum (1)
            0x95.toByte(), 0x03.toByte(), //     Report Count (3)
            0x75.toByte(), 0x01.toByte(), //     Report Size (1)
            0x81.toByte(), 0x02.toByte(), //     Input (Data, Variable, Absolute)
            0x95.toByte(), 0x01.toByte(), //     Report Count (1)
            0x75.toByte(), 0x05.toByte(), //     Report Size (5)
            0x81.toByte(), 0x01.toByte(), //     Input (Constant) - 5 bit padding
            0x05.toByte(), 0x01.toByte(), //     Usage Page (Generic Desktop)
            0x09.toByte(), 0x30.toByte(), //     Usage (X)
            0x09.toByte(), 0x31.toByte(), //     Usage (Y)
            0x09.toByte(), 0x38.toByte(), //     Usage (Wheel)
            0x15.toByte(), 0x81.toByte(), //     Logical Minimum (-127)
            0x25.toByte(), 0x7F.toByte(), //     Logical Maximum (127)
            0x75.toByte(), 0x08.toByte(), //     Report Size (8)
            0x95.toByte(), 0x03.toByte(), //     Report Count (3)
            0x81.toByte(), 0x06.toByte(), //     Input (Data, Variable, Relative)
            0xC0.toByte(),                //   End Collection
            0xC0.toByte()                 // End Collection
        )
    }

    private val keyboardLock = Any()
    private val mouseLock = Any()

    private var keyboardFd: FileDescriptor? = null
    private var mouseFd: FileDescriptor? = null

    private val eventBytes = ByteArray(UHID_EVENT_SIZE)
    private val eventBuffer: ByteBuffer = ByteBuffer.wrap(eventBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val mouseEventBytes = ByteArray(UHID_EVENT_SIZE)
    private val mouseEventBuffer: ByteBuffer = ByteBuffer.wrap(mouseEventBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val drainBytes = ByteArray(UHID_EVENT_SIZE)

    @Volatile
    private var lastErrorMessage: String = ""

    @Volatile
    private var mouseStartSeen: Boolean = false

    @Volatile
    private var mouseOpenSeen: Boolean = false

    @Volatile
    private var mouseFdOpened: Boolean = false

    @Volatile
    private var mouseDeviceCreated: Boolean = false

    @Volatile
    private var mouseReportOkCount: Long = 0L

    @Volatile
    private var mouseReportFailCount: Long = 0L

    private val mouseSeenEvents = ArrayList<String>()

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

    // State Kunci Sentuh Sistem Android (Tahap B1, JNI EVIOCGRAB 0x40044590)
    private val sysTouchLockLifecycleLock = Any()

    @Volatile
    private var sysTouchLockSessionId: Long = 0L

    @Volatile
    private var sysTouchLockStopFlag: AtomicBoolean? = null

    private var sysTouchLockWorkerThread: Thread? = null
    private var sysTouchLockDeathToken: IBinder? = null
    private var sysTouchLockDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var lastSysTouchLockHeartbeatElapsedMs: Long = 0L

    @Volatile
    private var sysAbsRange: IntArray = intArrayOf(0, 0, 0, 0)

    override fun openKeyboard(): Boolean {
        synchronized(keyboardLock) {
            closeKeyboardInternal()
            lastErrorMessage = ""

            val fd = openUhidFd() ?: return false
            keyboardFd = fd

            val ok = sendCreate2(
                fd = fd,
                buf = eventBytes,
                bb = eventBuffer,
                name = "PointerTest Controller Keyboard",
                phys = "uhid/pointertest/controller",
                uniq = "pt_ctrl_kbd_1",
                product = 0x5678,
                descriptor = KEYBOARD_REPORT_DESCRIPTOR
            )
            if (!ok) {
                closeKeyboardInternal()
            }
            return ok
        }
    }

    override fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean {
        synchronized(keyboardLock) {
            val fd = keyboardFd
            if (fd == null || !fd.valid()) {
                lastErrorMessage = "Perangkat UHID keyboard belum terbuka"
                return false
            }

            return try {
                drainIncomingEvents(fd)

                eventBytes.fill(0)
                eventBuffer.clear()
                eventBuffer.putInt(UHID_INPUT2)
                eventBuffer.putShort(8.toShort())
                eventBuffer.put((modifierMask and 0xFF).toByte())
                eventBuffer.put(0.toByte()) // reserved
                if (keyCodes != null) {
                    val count = keyCodes.size.coerceAtMost(6)
                    for (i in 0 until count) {
                        eventBuffer.put(keyCodes[i])
                    }
                }

                writeFullEvent(fd, eventBytes)
                true
            } catch (e: ErrnoException) {
                lastErrorMessage = "Gagal UHID_INPUT2 keyboard: errno=${e.errno} (${e.message})"
                false
            } catch (t: Throwable) {
                lastErrorMessage = "Gagal UHID_INPUT2 keyboard: ${t.javaClass.simpleName} - ${t.message}"
                false
            }
        }
    }

    override fun closeKeyboard() {
        synchronized(keyboardLock) {
            closeKeyboardInternal()
        }
    }

    override fun openMouse(): Boolean {
        synchronized(mouseLock) {
            closeMouseInternal()
            lastErrorMessage = ""
            mouseStartSeen = false
            mouseOpenSeen = false
            mouseFdOpened = false
            mouseDeviceCreated = false
            mouseReportOkCount = 0L
            mouseReportFailCount = 0L
            mouseSeenEvents.clear()

            val fd = openUhidFd() ?: return false
            mouseFdOpened = true
            mouseFd = fd

            val ok = sendCreate2(
                fd = fd,
                buf = mouseEventBytes,
                bb = mouseEventBuffer,
                name = "PointerTest Controller Mouse",
                phys = "uhid/pointertest/mouse",
                uniq = "pt_ctrl_mouse_1",
                product = 0x5679,
                descriptor = MOUSE_REPORT_DESCRIPTOR,
                isMouse = true
            )
            mouseDeviceCreated = ok
            if (!ok) {
                closeMouseInternal()
            }
            return ok
        }
    }

    override fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        synchronized(mouseLock) {
            val fd = mouseFd
            if (fd == null || !fd.valid()) {
                lastErrorMessage = "Perangkat UHID mouse belum terbuka"
                mouseReportFailCount++
                return false
            }

            return try {
                drainIncomingEvents(fd, isMouse = true)

                var remX = dx
                var remY = dy
                var remWheel = wheel
                var first = true

                while (first || remX != 0 || remY != 0 || remWheel != 0) {
                    first = false
                    val stepX = remX.coerceIn(-127, 127)
                    val stepY = remY.coerceIn(-127, 127)
                    val stepWheel = remWheel.coerceIn(-127, 127)
                    remX -= stepX
                    remY -= stepY
                    remWheel -= stepWheel

                    mouseEventBytes.fill(0)
                    mouseEventBuffer.clear()
                    mouseEventBuffer.putInt(UHID_INPUT2)
                    mouseEventBuffer.putShort(4.toShort())
                    mouseEventBuffer.put((buttonsMask and 0x07).toByte())
                    mouseEventBuffer.put(stepX.toByte())
                    mouseEventBuffer.put(stepY.toByte())
                    mouseEventBuffer.put(stepWheel.toByte())

                    writeFullEvent(fd, mouseEventBytes)
                }
                mouseReportOkCount++
                true
            } catch (e: ErrnoException) {
                lastErrorMessage = "Gagal UHID_INPUT2 mouse: errno=${e.errno} (${e.message})"
                mouseReportFailCount++
                false
            } catch (t: Throwable) {
                lastErrorMessage = "Gagal UHID_INPUT2 mouse: ${t.javaClass.simpleName} - ${t.message}"
                mouseReportFailCount++
                false
            }
        }
    }

    override fun closeMouse() {
        synchronized(mouseLock) {
            closeMouseInternal()
        }
    }

    override fun getMouseDebugInfo(): String {
        synchronized(mouseLock) {
            val fd = mouseFd
            val fdValid = fd != null && fd.valid()
            if (fdValid && fd != null) {
                drainIncomingEvents(fd, isMouse = true)
            }
            val eventsLabel = if (mouseSeenEvents.isEmpty()) "none" else mouseSeenEvents.joinToString(",")
            return "fdOpened=$mouseFdOpened | mouseCreated=$mouseDeviceCreated | fdValid=$fdValid | " +
                "start=$mouseStartSeen | open=$mouseOpenSeen | events=[$eventsLabel] | " +
                "sentOk=$mouseReportOkCount | sentFail=$mouseReportFailCount | " +
                "lastErr=${lastErrorMessage.ifBlank { "none" }}"
        }
    }

    override fun getLastError(): String = lastErrorMessage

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
            lastErrorMessage = "Callback kunci sentuh sistem null"
            return false
        }
        stopTouchGrabTestInternal("diganti_kunci_sentuh_sistem")
        stopSystemTouchLockInternal("restart_kunci_sentuh")

        if (!TouchGrabNative.ensureLoaded(serviceContext)) {
            lastErrorMessage = "JNI libtouchgrab.so gagal dimuat: ${TouchGrabNative.loadDetail}"
            return false
        }

        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(sysTouchLockLifecycleLock) {
            sessionId = ++sysTouchLockSessionId
            sysTouchLockStopFlag = stopFlag
        }

        if (clientToken != null) {
            val dr = IBinder.DeathRecipient {
                stopSystemTouchLockInternal("client_binder_died")
            }
            try {
                clientToken.linkToDeath(dr, 0)
                synchronized(sysTouchLockLifecycleLock) {
                    if (sessionId == sysTouchLockSessionId) {
                        sysTouchLockDeathToken = clientToken
                        sysTouchLockDeathRecipient = dr
                    } else {
                        try {
                            clientToken.unlinkToDeath(dr, 0)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        val readyLatch = CountDownLatch(1)
        var startSucceeded = false
        val worker = Thread({
            runSystemTouchLockJni(sessionId, stopFlag, callback) { ok ->
                startSucceeded = ok
                readyLatch.countDown()
            }
        }, "SystemTouchLockWorker").apply {
            isDaemon = true
        }

        synchronized(sysTouchLockLifecycleLock) {
            if (sessionId == sysTouchLockSessionId && !stopFlag.get()) {
                sysTouchLockWorkerThread = worker
                worker.start()
            } else {
                readyLatch.countDown()
                return false
            }
        }

        try {
            readyLatch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}

        if (!startSucceeded) {
            stopSystemTouchLockInternal("start_failed")
            return false
        }
        return true
    }

    override fun sendSystemTouchLockHeartbeat() {
        lastSysTouchLockHeartbeatElapsedMs = SystemClock.elapsedRealtime()
    }

    override fun stopSystemTouchLock(reason: String?) {
        stopSystemTouchLockInternal(reason?.takeIf { it.isNotBlank() } ?: "dihentikan")
    }

    override fun getSystemTouchLockAbsRange(): IntArray {
        return sysAbsRange.copyOf()
    }

    override fun destroy() {
        stopSystemTouchLockInternal("service_destroy")
        stopTouchGrabTestInternal("service_destroy")
        closeKeyboard()
        synchronized(mouseLock) {
            closeMouseInternal()
        }
        System.exit(0)
    }

    private fun openUhidFd(): FileDescriptor? {
        return try {
            Os.open(UHID_PATH, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            lastErrorMessage = "Gagal buka $UHID_PATH: errno=${e.errno} (${e.message})"
            null
        } catch (t: Throwable) {
            lastErrorMessage = "Gagal buka $UHID_PATH: ${t.javaClass.simpleName} - ${t.message}"
            null
        }
    }

    private fun sendCreate2(
        fd: FileDescriptor,
        buf: ByteArray,
        bb: ByteBuffer,
        name: String,
        phys: String,
        uniq: String,
        product: Int,
        descriptor: ByteArray,
        isMouse: Boolean = false
    ): Boolean {
        return try {
            buf.fill(0)
            bb.clear()
            bb.putInt(UHID_CREATE2)

            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val physBytes = phys.toByteArray(Charsets.UTF_8)
            val uniqBytes = uniq.toByteArray(Charsets.UTF_8)

            bb.position(4)
            bb.put(nameBytes, 0, nameBytes.size.coerceAtMost(127))
            bb.position(4 + 128)
            bb.put(physBytes, 0, physBytes.size.coerceAtMost(63))
            bb.position(4 + 128 + 64)
            bb.put(uniqBytes, 0, uniqBytes.size.coerceAtMost(63))
            bb.position(4 + 128 + 64 + 64)
            bb.putShort(descriptor.size.toShort())
            bb.putShort(BUS_USB.toShort())
            bb.putInt(0x1234) // vendor
            bb.putInt(product)
            bb.putInt(1)      // version
            bb.putInt(0)      // country
            bb.put(descriptor)

            writeFullEvent(fd, buf)
            if (isMouse) {
                for (i in 0 until 5) {
                    try {
                        Thread.sleep(30L)
                    } catch (_: InterruptedException) {}
                    drainIncomingEvents(fd, isMouse = true)
                    if (mouseStartSeen && mouseOpenSeen) break
                }
            } else {
                try {
                    Thread.sleep(60L)
                } catch (_: InterruptedException) {}
                drainIncomingEvents(fd, isMouse = false)
            }
            true
        } catch (e: ErrnoException) {
            lastErrorMessage = "Gagal UHID_CREATE2: errno=${e.errno} (${e.message})"
            false
        } catch (t: Throwable) {
            lastErrorMessage = "Gagal UHID_CREATE2: ${t.javaClass.simpleName} - ${t.message}"
            false
        }
    }

    private fun closeKeyboardInternal() {
        val fd = keyboardFd ?: return
        keyboardFd = null
        destroyUhidFd(fd, eventBytes, eventBuffer, 8)
    }

    private fun closeMouseInternal() {
        val fd = mouseFd ?: return
        mouseFd = null
        destroyUhidFd(fd, mouseEventBytes, mouseEventBuffer, 4)
    }

    private fun destroyUhidFd(fd: FileDescriptor, buf: ByteArray, bb: ByteBuffer, zeroReportSize: Int) {
        try {
            if (fd.valid()) {
                try {
                    buf.fill(0)
                    bb.clear()
                    bb.putInt(UHID_INPUT2)
                    bb.putShort(zeroReportSize.toShort())
                    writeFullEvent(fd, buf)
                } catch (_: Throwable) {}

                try {
                    buf.fill(0)
                    bb.clear()
                    bb.putInt(UHID_DESTROY)
                    writeFullEvent(fd, buf)
                } catch (_: Throwable) {}

                try {
                    Os.close(fd)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun writeFullEvent(fd: FileDescriptor, buf: ByteArray) {
        var offset = 0
        while (offset < UHID_EVENT_SIZE) {
            val written = Os.write(fd, buf, offset, UHID_EVENT_SIZE - offset)
            if (written <= 0) {
                throw ErrnoException("write", OsConstants.EIO)
            }
            offset += written
        }
    }

    private fun drainIncomingEvents(fd: FileDescriptor, isMouse: Boolean = false) {
        while (true) {
            try {
                val read = Os.read(fd, drainBytes, 0, drainBytes.size)
                if (read <= 0) break
                if (isMouse && read >= 4) {
                    val eventType = ByteBuffer.wrap(drainBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val label = when (eventType) {
                        UHID_START -> {
                            mouseStartSeen = true
                            "START(2)"
                        }
                        UHID_STOP -> "STOP(3)"
                        UHID_OPEN -> {
                            mouseOpenSeen = true
                            "OPEN(4)"
                        }
                        UHID_CLOSE -> "CLOSE(5)"
                        UHID_OUTPUT -> "OUTPUT(6)"
                        else -> "EV($eventType)"
                    }
                    if (mouseSeenEvents.size < 16) {
                        mouseSeenEvents.add(label)
                    }
                }
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) {
                    break
                }
                break
            } catch (_: Throwable) {
                break
            }
        }
    }

    // =====================================================================
    // Tes Kelayakan Kunci Layar Sentuh (EVIOCGRAB 0x40044590)
    // =====================================================================

    private data class TouchCandidate(
        val path: String,
        val name: String,
        val hasMtX: Boolean,
        val hasMtY: Boolean,
        val hasDirectProp: Boolean,
        val minX: Int = 0,
        val maxX: Int = 0,
        val minY: Int = 0,
        val maxY: Int = 0
    ) {
        val isGcore: Boolean get() = name.contains("gcore", ignoreCase = true)
        val isMultitouch: Boolean get() = hasMtX && hasMtY
    }

    private class RawTouchStreamParser(
        private val emitSynMarkers: Boolean = false
    ) {
        companion object {
            const val MAX_SLOTS = 32
            private const val EV_SYN = 0
            private const val EV_KEY = 1
            private const val EV_ABS = 3
            private const val SYN_REPORT = 0
            private const val BTN_TOUCH = 0x14a
            private const val ABS_X = 0x00
            private const val ABS_Y = 0x01
            private const val ABS_MT_SLOT = 0x2f
            private const val ABS_MT_POSITION_X = 0x35
            private const val ABS_MT_POSITION_Y = 0x36
            private const val ABS_MT_TRACKING_ID = 0x39
            const val ACTION_MOVE = 0
            const val ACTION_DOWN = 1
            const val ACTION_UP = 2
        }

        private var currentSlot = 0
        private var sawMtEvents = false
        private val slotActive = BooleanArray(MAX_SLOTS)
        private val slotTrackingId = IntArray(MAX_SLOTS) { -1 }
        private val slotX = IntArray(MAX_SLOTS)
        private val slotY = IntArray(MAX_SLOTS)
        private val slotDirty = BooleanArray(MAX_SLOTS)
        private val slotPendingAction = IntArray(MAX_SLOTS)

        private val batchSlots = ArrayList<Int>(16)
        private val batchTrackingIds = ArrayList<Int>(16)
        private val batchPosX = ArrayList<Int>(16)
        private val batchPosY = ArrayList<Int>(16)
        private val batchActions = ArrayList<Int>(16)

        var batchRawEvents: Int = 0
            private set
        var batchSynFrames: Int = 0
            private set
        var batchAbsEvents: Int = 0
            private set
        var batchKeyEvents: Int = 0
            private set

        fun resetBatch() {
            batchRawEvents = 0
            batchSynFrames = 0
            batchAbsEvents = 0
            batchKeyEvents = 0
            batchSlots.clear()
            batchTrackingIds.clear()
            batchPosX.clear()
            batchPosY.clear()
            batchActions.clear()
        }

        fun feed(type: Int, code: Int, value: Int) {
            batchRawEvents++
            when (type) {
                EV_ABS -> {
                    batchAbsEvents++
                    when (code) {
                        ABS_MT_SLOT -> {
                            sawMtEvents = true
                            if (value in 0 until MAX_SLOTS) {
                                currentSlot = value
                            }
                        }
                        ABS_MT_TRACKING_ID -> {
                            sawMtEvents = true
                            val s = currentSlot
                            if (value < 0) {
                                slotPendingAction[s] = ACTION_UP
                                slotDirty[s] = true
                            } else {
                                slotActive[s] = true
                                slotTrackingId[s] = value
                                slotPendingAction[s] = ACTION_DOWN
                                slotDirty[s] = true
                            }
                        }
                        ABS_MT_POSITION_X -> {
                            sawMtEvents = true
                            val s = currentSlot
                            slotX[s] = value
                            if (!slotActive[s] && slotPendingAction[s] != ACTION_UP) {
                                slotActive[s] = true
                                if (slotTrackingId[s] < 0) slotTrackingId[s] = s
                                slotPendingAction[s] = ACTION_DOWN
                            }
                            slotDirty[s] = true
                        }
                        ABS_MT_POSITION_Y -> {
                            sawMtEvents = true
                            val s = currentSlot
                            slotY[s] = value
                            if (!slotActive[s] && slotPendingAction[s] != ACTION_UP) {
                                slotActive[s] = true
                                if (slotTrackingId[s] < 0) slotTrackingId[s] = s
                                slotPendingAction[s] = ACTION_DOWN
                            }
                            slotDirty[s] = true
                        }
                        ABS_X -> {
                            if (!sawMtEvents) {
                                slotX[0] = value
                                if (slotActive[0]) {
                                    slotDirty[0] = true
                                }
                            }
                        }
                        ABS_Y -> {
                            if (!sawMtEvents) {
                                slotY[0] = value
                                if (slotActive[0]) {
                                    slotDirty[0] = true
                                }
                            }
                        }
                    }
                }
                EV_KEY -> {
                    batchKeyEvents++
                    if (code == BTN_TOUCH) {
                        if (value == 0) {
                            for (s in 0 until MAX_SLOTS) {
                                if (slotActive[s] && slotPendingAction[s] != ACTION_UP) {
                                    slotPendingAction[s] = ACTION_UP
                                    slotDirty[s] = true
                                }
                            }
                        } else if (value == 1 && !sawMtEvents) {
                            slotActive[0] = true
                            slotTrackingId[0] = 0
                            slotPendingAction[0] = ACTION_DOWN
                            slotDirty[0] = true
                        }
                    }
                }
                EV_SYN -> {
                    if (code == SYN_REPORT) {
                        batchSynFrames++
                        var emittedAnySlot = false
                        for (s in 0 until MAX_SLOTS) {
                            if (!slotDirty[s]) continue
                            emittedAnySlot = true
                            val act = slotPendingAction[s]
                            batchSlots.add(s)
                            batchTrackingIds.add(slotTrackingId[s])
                            batchPosX.add(slotX[s])
                            batchPosY.add(slotY[s])
                            batchActions.add(act)
                            if (act == ACTION_UP) {
                                slotActive[s] = false
                                slotTrackingId[s] = -1
                            }
                            slotDirty[s] = false
                            slotPendingAction[s] = ACTION_MOVE
                        }
                        if (emitSynMarkers && emittedAnySlot) {
                            batchSlots.add(-1)
                            batchTrackingIds.add(0)
                            batchPosX.add(0)
                            batchPosY.add(0)
                            batchActions.add(0)
                        }
                    }
                }
            }
        }

        fun emitToCallback(callback: ITouchGrabEventCallback, elapsedMs: Long): Boolean {
            if (batchRawEvents <= 0 && batchSlots.isEmpty()) return true
            val slotsArr = IntArray(batchSlots.size) { batchSlots[it] }
            val tidsArr = IntArray(batchTrackingIds.size) { batchTrackingIds[it] }
            val xsArr = IntArray(batchPosX.size) { batchPosX[it] }
            val ysArr = IntArray(batchPosY.size) { batchPosY[it] }
            val actsArr = IntArray(batchActions.size) { batchActions[it] }
            return try {
                callback.onTouchBatch(
                    batchRawEvents,
                    batchSynFrames,
                    slotsArr,
                    tidsArr,
                    xsArr,
                    ysArr,
                    actsArr,
                    elapsedMs
                )
                true
            } catch (_: Throwable) {
                false
            }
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

    private fun stopSystemTouchLockInternal(@Suppress("UNUSED_PARAMETER") reason: String) {
        val worker: Thread?
        synchronized(sysTouchLockLifecycleLock) {
            sysTouchLockSessionId++
            sysTouchLockStopFlag?.set(true)
            worker = sysTouchLockWorkerThread
            unlinkSysTouchLockDeathRecipientLocked()
        }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(800L)
            } catch (_: InterruptedException) {}
        }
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

    private fun runSystemTouchLockJni(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        callback: ITouchGrabEventCallback,
        onReadySignal: (Boolean) -> Unit
    ) {
        var signaled = false
        fun signalOnce(ok: Boolean) {
            if (!signaled) {
                signaled = true
                onReadySignal(ok)
            }
        }

        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {}

            val candidate = findTouchscreenCandidate(logProbeErrors = false)
            if (candidate == null) {
                lastErrorMessage = "Device touchscreen (gcore / multitouch) tidak ditemukan di /dev/input/."
                signalOnce(false)
                return
            }

            val fd = TouchGrabNative.nativeOpenReadOnlyNonBlock(candidate.path)
            if (fd < 0) {
                lastErrorMessage = "Gagal membuka ${candidate.path}: ${TouchGrabNative.nativeStrError(fd)} (errno=${-fd})"
                signalOnce(false)
                return
            }

            var grabSuccess = false
            var ungrabRc = 0
            var closeRc = 0
            var stopReason = ""
            try {
                val xMinMax = IntArray(2)
                val yMinMax = IntArray(2)
                var rcX = TouchGrabNative.nativeGetAbsAxisRange(fd, 0x35, xMinMax)
                if (rcX != 0 || xMinMax[1] <= xMinMax[0]) {
                    rcX = TouchGrabNative.nativeGetAbsAxisRange(fd, 0x00, xMinMax)
                }
                var rcY = TouchGrabNative.nativeGetAbsAxisRange(fd, 0x36, yMinMax)
                if (rcY != 0 || yMinMax[1] <= yMinMax[0]) {
                    rcY = TouchGrabNative.nativeGetAbsAxisRange(fd, 0x01, yMinMax)
                }

                val minX = if (rcX == 0 && xMinMax[1] > xMinMax[0]) xMinMax[0] else candidate.minX
                val maxX = if (rcX == 0 && xMinMax[1] > xMinMax[0]) xMinMax[1] else candidate.maxX
                val minY = if (rcY == 0 && yMinMax[1] > yMinMax[0]) yMinMax[0] else candidate.minY
                val maxY = if (rcY == 0 && yMinMax[1] > yMinMax[0]) yMinMax[1] else candidate.maxY
                sysAbsRange = intArrayOf(minX, maxX, minY, maxY)

                if (stopFlag.get() || sessionId != sysTouchLockSessionId) {
                    stopReason = "stopped"
                    signalOnce(false)
                    return
                }

                val grabRc = TouchGrabNative.nativeIoctlGrab(fd, 1)
                if (grabRc != 0) {
                    lastErrorMessage = "Gagal ioctl EVIOCGRAB(1): ${TouchGrabNative.nativeStrError(grabRc)} (errno=${-grabRc})"
                    stopReason = "grab_failed"
                    signalOnce(false)
                    return
                }

                grabSuccess = true
                lastSysTouchLockHeartbeatElapsedMs = SystemClock.elapsedRealtime()
                signalOnce(true)

                val rawCap = 256
                val rawTypes = IntArray(rawCap)
                val rawCodes = IntArray(rawCap)
                val rawValues = IntArray(rawCap)
                val parser = RawTouchStreamParser(emitSynMarkers = true)

                while (!stopFlag.get() && sessionId == sysTouchLockSessionId) {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if ((nowElapsed - lastSysTouchLockHeartbeatElapsedMs) > 3000L) {
                        lastErrorMessage = "Kunci sentuh dilepas otomatis: detak jantung aplikasi habis >3 detik"
                        stopReason = "heartbeat_timeout_3s"
                        break
                    }
                    val count = TouchGrabNative.nativePollAndReadRawEvents(
                        fd, 20, rawTypes, rawCodes, rawValues, rawCap
                    )
                    if (count < 0) {
                        lastErrorMessage = "Error membaca sentuhan mentah: ${TouchGrabNative.nativeStrError(count)} (errno=${-count})"
                        stopReason = "read_error"
                        break
                    }
                    if (stopFlag.get() || sessionId != sysTouchLockSessionId) {
                        stopReason = "stopped"
                        break
                    }
                    if (count > 0) {
                        parser.resetBatch()
                        for (i in 0 until count) {
                            parser.feed(rawTypes[i], rawCodes[i], rawValues[i])
                        }
                        if (!parser.emitToCallback(callback, SystemClock.uptimeMillis())) {
                            stopReason = "callback_dead"
                            break
                        }
                    }
                }
            } finally {
                signalOnce(false)
                if (grabSuccess) {
                    ungrabRc = TouchGrabNative.nativeIoctlGrab(fd, 0)
                }
                closeRc = TouchGrabNative.nativeCloseFd(fd)
                val restored = (!grabSuccess && closeRc == 0) || (grabSuccess && ungrabRc == 0 && closeRc == 0)
                if (grabSuccess) {
                    try {
                        callback.onTestCompleted(
                            stopReason.isEmpty() || stopReason == "stopped",
                            stopReason.ifBlank { "stopped" },
                            lastErrorMessage,
                            restored
                        )
                    } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            lastErrorMessage = "${t.javaClass.simpleName}: ${t.message}"
            signalOnce(false)
        } finally {
            synchronized(sysTouchLockLifecycleLock) {
                if (sysTouchLockWorkerThread === Thread.currentThread()) {
                    sysTouchLockWorkerThread = null
                }
                if (sessionId == sysTouchLockSessionId) {
                    unlinkSysTouchLockDeathRecipientLocked()
                }
            }
        }
    }

    private fun runTouchGrabTestSession(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        durationMs: Long,
        callback: ITouchGrabEventCallback?
    ) {
        try {
            appendTouchGrabLog("Memulai pencarian /dev/input/eventN touchscreen (prioritas gcore)...")
            val candidate = findTouchscreenCandidate()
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
        candidate: TouchCandidate,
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
            val parser = if (callback != null) RawTouchStreamParser() else null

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
                        if (!parser.emitToCallback(callback, elapsedNowMs)) {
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
        candidate: TouchCandidate,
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
        val parser = if (callback != null) RawTouchStreamParser() else null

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
                            if (!parser.emitToCallback(callback, elapsedNowMs)) {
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

    private fun findTouchscreenCandidate(logProbeErrors: Boolean = true): TouchCandidate? {
        val probeOut = runGeteventLpDirect(logProbeErrors)
        if (!probeOut.isNullOrBlank()) {
            val candidates = parseGeteventLpOutput(probeOut)
            val chosen = candidates.firstOrNull { it.isGcore && it.isMultitouch }
                ?: candidates.firstOrNull { it.isGcore }
                ?: candidates.firstOrNull { it.isMultitouch && it.hasDirectProp }
                ?: candidates.firstOrNull { it.isMultitouch }
            if (chosen != null) return chosen
        }

        // Fallback baca nama dari /sys/class/input/event*/device/name
        val inputDir = File("/sys/class/input")
        val sysCandidates = ArrayList<TouchCandidate>()
        val entries = inputDir.listFiles() ?: return null
        for (entry in entries) {
            val name = entry.name
            if (!name.startsWith("event")) continue
            val nameFile = File(entry, "device/name")
            val devName = try {
                if (nameFile.exists() && nameFile.canRead()) nameFile.readText().trim() else ""
            } catch (_: Throwable) {
                ""
            }
            if (devName.isNotBlank()) {
                sysCandidates.add(
                    TouchCandidate(
                        path = "/dev/input/$name",
                        name = devName,
                        hasMtX = false,
                        hasMtY = false,
                        hasDirectProp = false
                    )
                )
            }
        }
        return sysCandidates.firstOrNull { it.isGcore }
            ?: sysCandidates.firstOrNull {
                val lower = it.name.lowercase()
                lower.contains("touch") || lower.contains("ts") || lower.contains("fts") ||
                    lower.contains("goodix") || lower.contains("synaptics") ||
                    lower.contains("novatek") || lower.contains("ilitek")
            }
    }

    private fun runGeteventLpDirect(logErrors: Boolean = true): String? {
        for (bin in listOf("/system/bin/getevent", "getevent")) {
            var proc: java.lang.Process? = null
            try {
                proc = ProcessBuilder(bin, "-lp").redirectErrorStream(false).start()
                val out = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use {
                    it.readText()
                }
                proc.waitFor()
                if (out.isNotBlank()) return out
            } catch (t: Throwable) {
                if (logErrors) {
                    appendTouchGrabLog("$bin -lp gagal: ${t.message}")
                }
            } finally {
                try { proc?.destroy() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun parseGeteventLpOutput(output: String): List<TouchCandidate> {
        val minMaxRegex = Regex("""min\s+(-?\d+)\s*,\s*max\s+(-?\d+)""")
        val list = ArrayList<TouchCandidate>()
        var currentPath: String? = null
        var currentName = ""
        var hasMtX = false
        var hasMtY = false
        var hasDirect = false
        var minX = 0
        var maxX = 0
        var minY = 0
        var maxY = 0

        fun flush() {
            val path = currentPath ?: return
            list.add(TouchCandidate(path, currentName, hasMtX, hasMtY, hasDirect, minX, maxX, minY, maxY))
        }

        for (raw in output.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("add device ")) {
                flush()
                val colonIdx = line.indexOf(':')
                currentPath = if (colonIdx >= 0) line.substring(colonIdx + 1).trim() else null
                currentName = ""
                hasMtX = false
                hasMtY = false
                hasDirect = false
                minX = 0
                maxX = 0
                minY = 0
                maxY = 0
            } else if (currentPath != null) {
                when {
                    line.startsWith("name:") -> {
                        currentName = line.substringAfter("name:").trim().trim('"')
                    }
                    line.contains("ABS_MT_POSITION_X") || line.contains(" 0035 ") -> {
                        hasMtX = true
                        val m = minMaxRegex.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minX = lo
                                maxX = hi
                            }
                        }
                    }
                    line.contains("ABS_MT_POSITION_Y") || line.contains(" 0036 ") -> {
                        hasMtY = true
                        val m = minMaxRegex.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minY = lo
                                maxY = hi
                            }
                        }
                    }
                    line.contains("INPUT_PROP_DIRECT") || line.contains("DIRECT") -> {
                        hasDirect = true
                    }
                }
            }
        }
        flush()
        return list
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
