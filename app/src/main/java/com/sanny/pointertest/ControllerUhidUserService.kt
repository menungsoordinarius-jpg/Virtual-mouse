package com.sanny.pointertest

import android.content.Context
import android.graphics.Rect
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku UserService untuk membuat perangkat keyboard & mouse virtual UHID (/dev/uhid),
 * sekaligus membaca event touchscreen langsung dari /dev/input/event* untuk mouse UHID.
 */
@Keep
class ControllerUhidUserService : IControllerUhidService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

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
    private val rawTouchLock = Any()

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

    // State pembaca /dev/input/event* untuk mouse UHID
    @Volatile
    private var controllerButtonsMask: Int = 0

    @Volatile
    private var touchRawButtonsMask: Int = 0

    @Volatile
    private var rawTouchErrorMessage: String = ""

    @Volatile
    private var rawTouchActiveDeviceSummary: String = ""

    private var rawTouchEventFd: FileDescriptor? = null
    private var rawTouchWakeReadFd: FileDescriptor? = null
    private var rawTouchWakeWriteFd: FileDescriptor? = null
    private var rawTouchThread: Thread? = null
    private var rawTouchProcessor: RawTouchGestureProcessor? = null
    private var rawTouchCallback: IRawTouchCallback? = null
    private var rawTouchStopFlag: AtomicBoolean? = null
    private var rawTouchWheelRemainder: Float = 0f

    private var cachedScreenWidth = 1080
    private var cachedScreenHeight = 2400
    private var cachedRotation = Surface.ROTATION_0
    private var cachedSensitivity = 1.0f
    private var cachedClickModeOrdinal = 0
    private var cachedRoutingActive = false
    private var cachedExcludedRects: List<Rect> = emptyList()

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
            controllerButtonsMask = 0
            touchRawButtonsMask = 0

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
        return sendMouseReportInternal(buttonsMask or touchRawButtonsMask, dx, dy, wheel)
    }

    override fun closeMouse() {
        stopRawTouchMouse()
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

    override fun startRawTouchMouse(callback: IRawTouchCallback?): Boolean {
        val mouseReady = synchronized(mouseLock) {
            val fd = mouseFd
            mouseDeviceCreated && fd != null && fd.valid()
        }
        if (!mouseReady) {
            val err = "Mouse UHID belum berhasil dibuat; tunda pembacaan /dev/input."
            rawTouchErrorMessage = err
            try {
                callback?.onRawTouchStartResult(false, err)
            } catch (_: Throwable) {}
            return false
        }

        stopRawTouchMouse()

        val stopFlag = AtomicBoolean(false)
        val worker = Thread({
            runRawTouchInitAndLoop(callback, stopFlag)
        }, "UhidRawTouchInit").apply {
            isDaemon = true
        }

        synchronized(rawTouchLock) {
            rawTouchCallback = callback
            rawTouchStopFlag = stopFlag
            rawTouchThread = worker
            rawTouchActiveDeviceSummary = ""
            rawTouchErrorMessage = ""
            rawTouchWheelRemainder = 0f
        }

        return try {
            worker.start()
            true
        } catch (t: Throwable) {
            val err = "Gagal memulai thread pembaca /dev/input: ${t.javaClass.simpleName} - ${t.message}"
            synchronized(rawTouchLock) {
                if (rawTouchThread === worker) {
                    rawTouchThread = null
                    rawTouchStopFlag = null
                    rawTouchCallback = null
                }
                rawTouchErrorMessage = err
            }
            try {
                callback?.onRawTouchStartResult(false, err)
            } catch (_: Throwable) {}
            false
        }
    }

    private fun runRawTouchInitAndLoop(
        callback: IRawTouchCallback?,
        stopFlag: AtomicBoolean
    ) {
        var openedEventFd: FileDescriptor? = null
        var wakeReadFd: FileDescriptor? = null
        var wakeWriteFd: FileDescriptor? = null
        var processor: RawTouchGestureProcessor? = null
        var committed = false

        try {
            if (stopFlag.get()) return
            val mouseStillReady = synchronized(mouseLock) {
                val fd = mouseFd
                mouseDeviceCreated && fd != null && fd.valid()
            }
            if (!mouseStillReady) {
                val err = "Mouse UHID tidak aktif saat inisialisasi /dev/input."
                rawTouchErrorMessage = err
                notifyRawTouchStartResultSafe(callback, false, err)
                return
            }

            val (geteventOutput, geteventErr) = runGeteventProbe()
            if (stopFlag.get()) return
            if (geteventOutput == null) {
                rawTouchErrorMessage = geteventErr
                notifyRawTouchStartResultSafe(callback, false, geteventErr)
                return
            }

            val (deviceInfo, diag) = TouchInputDeviceDiscovery.parseGeteventOutput(geteventOutput)
            if (stopFlag.get()) return
            if (deviceInfo == null) {
                rawTouchErrorMessage = diag
                notifyRawTouchStartResultSafe(callback, false, diag)
                return
            }

            openedEventFd = try {
                Os.open(deviceInfo.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
            } catch (e: ErrnoException) {
                val err = "Gagal buka ${deviceInfo.path}: errno=${e.errno} (${e.message})"
                rawTouchErrorMessage = err
                notifyRawTouchStartResultSafe(callback, false, err)
                return
            } catch (t: Throwable) {
                val err = "Gagal buka ${deviceInfo.path}: ${t.javaClass.simpleName} - ${t.message}"
                rawTouchErrorMessage = err
                notifyRawTouchStartResultSafe(callback, false, err)
                return
            }

            if (stopFlag.get()) return

            val wakePipe = try {
                Os.pipe()
            } catch (t: Throwable) {
                val err = "Gagal membuat pipe wake untuk ${deviceInfo.path}: ${t.javaClass.simpleName} - ${t.message}"
                rawTouchErrorMessage = err
                notifyRawTouchStartResultSafe(callback, false, err)
                return
            }
            wakeReadFd = wakePipe[0]
            wakeWriteFd = wakePipe[1]

            if (stopFlag.get()) return

            processor = RawTouchGestureProcessor(
                deviceInfo = deviceInfo,
                is64Bit = android.os.Process.is64Bit(),
                onRelativeMove = { dx, dy ->
                    val mask = controllerButtonsMask or touchRawButtonsMask
                    sendMouseReportInternal(mask, dx, dy, 0)
                },
                onMouseDragStart = { button ->
                    val bit = buttonToHidMask(button)
                    if (bit != 0) {
                        touchRawButtonsMask = touchRawButtonsMask or bit
                        sendMouseReportInternal(controllerButtonsMask or touchRawButtonsMask, 0, 0, 0)
                    }
                    try {
                        rawTouchCallback?.onMouseDragLog(button, true, 0f, 0f)
                    } catch (_: Throwable) {}
                },
                onMouseDragEnd = { button, totalDx, totalDy, _ ->
                    val bit = buttonToHidMask(button)
                    if (bit != 0) {
                        touchRawButtonsMask = touchRawButtonsMask and bit.inv()
                        sendMouseReportInternal(controllerButtonsMask or touchRawButtonsMask, 0, 0, 0)
                    }
                    try {
                        rawTouchCallback?.onMouseDragLog(button, false, totalDx, totalDy)
                    } catch (_: Throwable) {}
                },
                onMouseClick = { button ->
                    val cb = rawTouchCallback
                    if (cb != null) {
                        try {
                            cb.onMouseClick(button)
                        } catch (_: Throwable) {}
                    } else {
                        val bit = buttonToHidMask(button)
                        if (bit != 0) {
                            touchRawButtonsMask = touchRawButtonsMask or bit
                            sendMouseReportInternal(controllerButtonsMask or touchRawButtonsMask, 0, 0, 0)
                            try { Thread.sleep(32L) } catch (_: InterruptedException) {}
                            touchRawButtonsMask = touchRawButtonsMask and bit.inv()
                            sendMouseReportInternal(controllerButtonsMask or touchRawButtonsMask, 0, 0, 0)
                        }
                    }
                },
                onMouseWheel = { vScroll ->
                    val total = rawTouchWheelRemainder + vScroll
                    val step = total.toInt()
                    rawTouchWheelRemainder = total - step
                    if (step != 0) {
                        sendMouseReportInternal(controllerButtonsMask or touchRawButtonsMask, 0, 0, step)
                    }
                }
            )

            synchronized(rawTouchLock) {
                if (stopFlag.get() || rawTouchStopFlag !== stopFlag) {
                    return
                }
                rawTouchEventFd = openedEventFd
                rawTouchWakeReadFd = wakeReadFd
                rawTouchWakeWriteFd = wakeWriteFd
                rawTouchProcessor = processor
                rawTouchActiveDeviceSummary = deviceInfo.summary
                rawTouchErrorMessage = ""
                rawTouchWheelRemainder = 0f
                committed = true

                val mode = if (cachedClickModeOrdinal == 1) ClickMode.CEPAT else ClickMode.SEIMBANG
                processor.updateConfig(
                    screenWidth = cachedScreenWidth,
                    screenHeight = cachedScreenHeight,
                    rotation = cachedRotation,
                    sensitivity = cachedSensitivity,
                    clickMode = mode,
                    routingActive = cachedRoutingActive,
                    excludedRects = cachedExcludedRects
                )
            }

            notifyRawTouchStartResultSafe(callback, true, getRawTouchDebugInfo())
            runRawTouchReadLoop(openedEventFd, wakeReadFd, stopFlag, processor, deviceInfo.path)
        } catch (t: Throwable) {
            if (!stopFlag.get()) {
                val err = "Error pembaca /dev/input: ${t.javaClass.simpleName} - ${t.message}"
                rawTouchErrorMessage = err
                if (!committed) {
                    notifyRawTouchStartResultSafe(callback, false, err)
                } else {
                    try {
                        callback?.onRawTouchStopped(err)
                    } catch (_: Throwable) {}
                }
            }
        } finally {
            if (!committed) {
                try { processor?.shutdown() } catch (_: Throwable) {}
                closeFdQuietly(openedEventFd)
                closeFdQuietly(wakeReadFd)
                closeFdQuietly(wakeWriteFd)
            }
        }
    }

    private fun notifyRawTouchStartResultSafe(
        callback: IRawTouchCallback?,
        success: Boolean,
        info: String
    ) {
        if (callback == null) return
        try {
            callback.onRawTouchStartResult(success, info)
        } catch (_: Throwable) {}
    }

    private fun closeFdQuietly(fd: FileDescriptor?) {
        if (fd != null && fd.valid()) {
            try { Os.close(fd) } catch (_: Throwable) {}
        }
    }

    override fun stopRawTouchMouse() {
        val thread: Thread?
        val proc: RawTouchGestureProcessor?
        val evFd: FileDescriptor?
        val wRead: FileDescriptor?
        val wWrite: FileDescriptor?
        val flag: AtomicBoolean?

        synchronized(rawTouchLock) {
            thread = rawTouchThread
            proc = rawTouchProcessor
            evFd = rawTouchEventFd
            wRead = rawTouchWakeReadFd
            wWrite = rawTouchWakeWriteFd
            flag = rawTouchStopFlag
            rawTouchThread = null
            rawTouchProcessor = null
            rawTouchEventFd = null
            rawTouchWakeReadFd = null
            rawTouchWakeWriteFd = null
            rawTouchStopFlag = null
            rawTouchCallback = null
            rawTouchActiveDeviceSummary = ""
            rawTouchWheelRemainder = 0f
        }

        flag?.set(true)
        if (wWrite != null && wWrite.valid()) {
            try {
                Os.write(wWrite, byteArrayOf(1), 0, 1)
            } catch (_: Throwable) {}
        }
        try {
            thread?.join(350L)
        } catch (_: InterruptedException) {}

        try { proc?.shutdown() } catch (_: Throwable) {}
        if (touchRawButtonsMask != 0) {
            touchRawButtonsMask = 0
            sendMouseReportInternal(controllerButtonsMask, 0, 0, 0)
        }

        closeFdQuietly(evFd)
        closeFdQuietly(wRead)
        closeFdQuietly(wWrite)
    }

    override fun updateTouchConfig(
        screenWidth: Int,
        screenHeight: Int,
        rotation: Int,
        sensitivity: Float,
        clickModeOrdinal: Int,
        routingActive: Boolean,
        excludedRectsFlat: IntArray?
    ) {
        val rects = ArrayList<Rect>()
        if (excludedRectsFlat != null && excludedRectsFlat.size >= 4) {
            var i = 0
            while (i + 3 < excludedRectsFlat.size) {
                rects.add(
                    Rect(
                        excludedRectsFlat[i],
                        excludedRectsFlat[i + 1],
                        excludedRectsFlat[i + 2],
                        excludedRectsFlat[i + 3]
                    )
                )
                i += 4
            }
        }

        val proc: RawTouchGestureProcessor?
        synchronized(rawTouchLock) {
            cachedScreenWidth = screenWidth.coerceAtLeast(1)
            cachedScreenHeight = screenHeight.coerceAtLeast(1)
            cachedRotation = rotation
            cachedSensitivity = sensitivity
            cachedClickModeOrdinal = clickModeOrdinal
            cachedRoutingActive = routingActive
            cachedExcludedRects = rects
            proc = rawTouchProcessor
        }

        if (proc != null) {
            try {
                val mode = if (clickModeOrdinal == 1) ClickMode.CEPAT else ClickMode.SEIMBANG
                proc.updateConfig(
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    rotation = rotation,
                    sensitivity = sensitivity,
                    clickMode = mode,
                    routingActive = routingActive,
                    excludedRects = rects
                )
            } catch (_: Throwable) {}
        }
    }

    override fun setControllerMouseButtonsMask(mask: Int) {
        controllerButtonsMask = mask and 0x07
    }

    override fun getRawTouchDebugInfo(): String {
        val proc = synchronized(rawTouchLock) { rawTouchProcessor }
        val dev = rawTouchActiveDeviceSummary.ifBlank { "none" }
        val err = rawTouchErrorMessage.ifBlank { "none" }
        return "rawActive=${proc != null} | dev=$dev | packets=${proc?.totalPackets ?: 0L} | " +
            "moves=${proc?.totalMoveDispatched ?: 0L} | err=$err"
    }

    override fun getLastError(): String = lastErrorMessage

    override fun destroy() {
        stopRawTouchMouse()
        closeKeyboard()
        synchronized(mouseLock) {
            closeMouseInternal()
        }
        System.exit(0)
    }

    private fun runRawTouchReadLoop(
        eventFd: FileDescriptor,
        wakeReadFd: FileDescriptor,
        stopFlag: AtomicBoolean,
        processor: RawTouchGestureProcessor,
        devicePath: String
    ) {
        val buf = ByteArray(4096)
        val pfdEvent = StructPollfd().apply {
            fd = eventFd
            events = OsConstants.POLLIN.toShort()
        }
        val pfdWake = StructPollfd().apply {
            fd = wakeReadFd
            events = OsConstants.POLLIN.toShort()
        }
        val pollFds = arrayOf(pfdEvent, pfdWake)
        var stopReason: String? = null

        try {
            while (!stopFlag.get()) {
                pfdEvent.revents = 0
                pfdWake.revents = 0
                val ready = try {
                    Os.poll(pollFds, -1)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    stopReason = "poll $devicePath gagal: errno=${e.errno} (${e.message})"
                    break
                }
                if (ready <= 0) continue
                if (stopFlag.get() || (pfdWake.revents.toInt() and OsConstants.POLLIN) != 0) {
                    break
                }
                val rev = pfdEvent.revents.toInt()
                if ((rev and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) {
                    stopReason = "Perangkat $devicePath terputus (revents=0x${Integer.toHexString(rev)})"
                    break
                }
                if ((rev and OsConstants.POLLIN) != 0) {
                    while (!stopFlag.get()) {
                        val n = try {
                            Os.read(eventFd, buf, 0, buf.size)
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN) break
                            if (e.errno == OsConstants.EINTR) continue
                            stopReason = "read $devicePath gagal: errno=${e.errno} (${e.message})"
                            break
                        }
                        if (n <= 0) {
                            stopReason = "EOF membaca $devicePath"
                            break
                        }
                        processor.feedBytes(buf, n)
                    }
                    if (stopReason != null) break
                }
            }
        } catch (t: Throwable) {
            if (!stopFlag.get()) {
                stopReason = "Loop baca $devicePath error: ${t.javaClass.simpleName} - ${t.message}"
            }
        }

        if (!stopFlag.get() && stopReason != null) {
            rawTouchErrorMessage = stopReason
            try {
                rawTouchCallback?.onRawTouchStopped(stopReason)
            } catch (_: Throwable) {}
        }
    }

    private fun runGeteventProbe(): Pair<String?, String> {
        val candidates = arrayOf("/system/bin/getevent", "getevent")
        var lastErr = "getevent tidak tersedia"
        for (bin in candidates) {
            try {
                val proc = ProcessBuilder(bin, "-p").redirectErrorStream(true).start()
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        sb.append(line).append('\n')
                        line = reader.readLine()
                    }
                }
                val code = proc.waitFor()
                val out = sb.toString()
                if (out.isNotBlank()) {
                    return Pair(out, "")
                }
                lastErr = "$bin -p kosong (exit=$code)"
            } catch (t: Throwable) {
                lastErr = "$bin -p gagal: ${t.javaClass.simpleName} - ${t.message}"
            }
        }
        return Pair(null, lastErr)
    }

    private fun sendMouseReportInternal(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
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

    private fun buttonToHidMask(button: Int): Int {
        return when (button) {
            MotionEvent.BUTTON_PRIMARY -> 0x01
            MotionEvent.BUTTON_SECONDARY -> 0x02
            MotionEvent.BUTTON_TERTIARY -> 0x04
            else -> 0
        }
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
}
