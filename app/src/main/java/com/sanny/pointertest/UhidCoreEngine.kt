package com.sanny.pointertest

import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mesin inti UHID (/dev/uhid), penemuan perangkat sentuh via `getevent -p`,
 * parser event sentuh mentah, dan worker Kunci Sentuh Sistem JNI EVIOCGRAB.
 *
 * Kelas ini sepenuhnya bebas dari Context, Application, Resource, dan Binder/AIDL
 * sehingga dapat dipakai ulang secara identik oleh [ControllerUhidUserService]
 * maupun proses mandiri [UhidHelperMain].
 */
class UhidCoreEngine(
    private val jniLoader: () -> Boolean
) {

    interface TouchLockCallbacks {
        fun onTouchBatch(
            rawEventsDelta: Int,
            synFramesDelta: Int,
            slots: IntArray,
            trackingIds: IntArray,
            posX: IntArray,
            posY: IntArray,
            fingerActions: IntArray,
            elapsedMs: Long
        ): Boolean

        fun onTouchLockCompleted(
            success: Boolean,
            releaseReason: String,
            errorMessage: String,
            screenRestored: Boolean
        )
    }

    data class TouchCandidate(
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

    class RawTouchStreamParser(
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

        fun hasBatchData(): Boolean = batchRawEvents > 0 || batchSlots.isNotEmpty()

        fun buildArrays(): Array<IntArray> {
            return arrayOf(
                IntArray(batchSlots.size) { batchSlots[it] },
                IntArray(batchTrackingIds.size) { batchTrackingIds[it] },
                IntArray(batchPosX.size) { batchPosX[it] },
                IntArray(batchPosY.size) { batchPosY[it] },
                IntArray(batchActions.size) { batchActions[it] }
            )
        }
    }

    companion object {
        private const val UHID_PATH = "/dev/uhid"
        private const val UHID_DESTROY = 1

        fun formatShortStackTrace(t: Throwable, maxFrames: Int = 5): String {
            val frames = t.stackTrace.take(maxFrames).joinToString(" <- ") { el ->
                val loc = when {
                    el.isNativeMethod -> "Native"
                    el.lineNumber >= 0 -> "${el.fileName ?: "?"}:${el.lineNumber}"
                    else -> el.fileName ?: "?"
                }
                "${el.className.substringAfterLast('.')}.${el.methodName}($loc)"
            }
            val msg = t.message?.replace('\r', ' ')?.replace('\n', ' ') ?: "null"
            return if (frames.isNotEmpty()) {
                "${t.javaClass.simpleName}: $msg | stack=[$frames]"
            } else {
                "${t.javaClass.simpleName}: $msg"
            }
        }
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

        private val MIN_MAX_REGEX = Regex("""min\s+(-?\d+)\s*,\s*max\s+(-?\d+)""")
        private val HEX_0035_REGEX = Regex("""\b0035\b""")
        private val HEX_0036_REGEX = Regex("""\b0036\b""")
        private val HEX_0001_REGEX = Regex("""\b0001\b""")

        // Deskriptor HID standar USB Boot Keyboard (6-key rollover + modifier byte)
        val KEYBOARD_REPORT_DESCRIPTOR = byteArrayOf(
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
        val MOUSE_REPORT_DESCRIPTOR = byteArrayOf(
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

        fun parseGeteventOutput(output: String): List<TouchCandidate> {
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
            var inInputProps = false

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
                    inInputProps = false
                } else if (currentPath != null) {
                    when {
                        line.startsWith("name:") -> {
                            inInputProps = false
                            currentName = line.substringAfter("name:").trim().trim('"')
                        }
                        line.startsWith("events:") || line.startsWith("bus:") || line.startsWith("classes:") -> {
                            inInputProps = false
                        }
                        line.startsWith("input props:") -> {
                            inInputProps = true
                            if (line.contains("INPUT_PROP_DIRECT") ||
                                line.contains("DIRECT") ||
                                HEX_0001_REGEX.containsMatchIn(line)
                            ) {
                                hasDirect = true
                            }
                        }
                        else -> {
                            if (inInputProps &&
                                (line.contains("INPUT_PROP_DIRECT") ||
                                    line.contains("DIRECT") ||
                                    HEX_0001_REGEX.containsMatchIn(line))
                            ) {
                                hasDirect = true
                            }
                            if (line.contains("ABS_MT_POSITION_X") || HEX_0035_REGEX.containsMatchIn(line)) {
                                hasMtX = true
                                val m = MIN_MAX_REGEX.find(line)
                                if (m != null) {
                                    val lo = m.groupValues[1].toIntOrNull()
                                    val hi = m.groupValues[2].toIntOrNull()
                                    if (lo != null && hi != null && hi > lo) {
                                        minX = lo
                                        maxX = hi
                                    }
                                }
                            }
                            if (line.contains("ABS_MT_POSITION_Y") || HEX_0036_REGEX.containsMatchIn(line)) {
                                hasMtY = true
                                val m = MIN_MAX_REGEX.find(line)
                                if (m != null) {
                                    val lo = m.groupValues[1].toIntOrNull()
                                    val hi = m.groupValues[2].toIntOrNull()
                                    if (lo != null && hi != null && hi > lo) {
                                        minY = lo
                                        maxY = hi
                                    }
                                }
                            }
                            if (line.contains("INPUT_PROP_DIRECT") || line.contains("DIRECT")) {
                                hasDirect = true
                            }
                        }
                    }
                }
            }
            flush()
            return list
        }

        fun selectBestTouchCandidate(candidates: List<TouchCandidate>): TouchCandidate? {
            return candidates.firstOrNull { it.isGcore && it.isMultitouch }
                ?: candidates.firstOrNull { it.isGcore }
                ?: candidates.firstOrNull { it.isMultitouch && it.hasDirectProp }
                ?: candidates.firstOrNull { it.isMultitouch }
        }

        fun findTouchscreenCandidate(errorSink: ((String) -> Unit)? = null): TouchCandidate? {
            // Prioritaskan "getevent -p" (tidak bergantung pada /proc/bus/input/devices),
            // dengan cadangan "getevent -lp" bila diperlukan.
            val probeOut = runGeteventDirect(errorSink)
            if (!probeOut.isNullOrBlank()) {
                val candidates = parseGeteventOutput(probeOut)
                val chosen = selectBestTouchCandidate(candidates)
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

        private fun runGeteventDirect(errorSink: ((String) -> Unit)?): String? {
            val attempts = listOf(
                arrayOf("/system/bin/getevent", "-p"),
                arrayOf("getevent", "-p"),
                arrayOf("/system/bin/getevent", "-lp"),
                arrayOf("getevent", "-lp")
            )
            for (cmd in attempts) {
                var proc: java.lang.Process? = null
                try {
                    proc = ProcessBuilder(*cmd).redirectErrorStream(false).start()
                    val out = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use {
                        it.readText()
                    }
                    proc.waitFor()
                    if (out.isNotBlank()) return out
                } catch (t: Throwable) {
                    errorSink?.invoke("${cmd.joinToString(" ")} gagal: ${t.message}")
                } finally {
                    try { proc?.destroy() } catch (_: Throwable) {}
                }
            }
            return null
        }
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
    var lastErrorMessage: String = ""
        private set

    @Volatile
    var lastOpenUhidResult: String = "belum dicoba"
        private set

    @Volatile
    var lastCreateMouseResult: String = "belum dicoba"
        private set

    @Volatile
    var lastCreateKeyboardResult: String = "belum dicoba"
        private set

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

    // State Kunci Sentuh Sistem Android (JNI EVIOCGRAB 0x40044590)
    private val sysTouchLockLifecycleLock = Any()

    @Volatile
    private var sysTouchLockSessionId: Long = 0L

    @Volatile
    private var sysTouchLockStopFlag: AtomicBoolean? = null

    private var sysTouchLockWorkerThread: Thread? = null

    @Volatile
    private var lastSysTouchLockHeartbeatElapsedMs: Long = 0L

    @Volatile
    private var sysAbsRange: IntArray = intArrayOf(0, 0, 0, 0)

    fun openKeyboard(): Boolean {
        synchronized(keyboardLock) {
            closeKeyboardInternal()
            lastErrorMessage = ""

            val fd = openUhidFd("keyboard")
            if (fd == null) {
                lastCreateKeyboardResult = "dilewati ($lastOpenUhidResult)"
                return false
            }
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
            lastCreateKeyboardResult = if (ok) {
                "OK (UHID_CREATE2 keyboard berhasil)"
            } else {
                "GAGAL (${lastErrorMessage.ifBlank { "UHID_CREATE2 false" }})"
            }
            if (!ok) {
                closeKeyboardInternal()
            }
            return ok
        }
    }

    fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean {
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

    fun closeKeyboard() {
        synchronized(keyboardLock) {
            closeKeyboardInternal()
        }
    }

    fun openMouse(): Boolean {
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

            val fd = openUhidFd("mouse")
            if (fd == null) {
                lastCreateMouseResult = "dilewati ($lastOpenUhidResult)"
                return false
            }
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
            lastCreateMouseResult = if (ok) {
                "OK (UHID_CREATE2 mouse berhasil | start=$mouseStartSeen | open=$mouseOpenSeen)"
            } else {
                "GAGAL (${lastErrorMessage.ifBlank { "UHID_CREATE2 false" }})"
            }
            if (!ok) {
                closeMouseInternal()
            }
            return ok
        }
    }

    fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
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

    fun closeMouse() {
        synchronized(mouseLock) {
            closeMouseInternal()
        }
    }

    fun getMouseDebugInfo(): String {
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

    fun startSystemTouchLock(callbacks: TouchLockCallbacks): Boolean {
        stopSystemTouchLockInternal("restart_kunci_sentuh")

        if (!jniLoader()) {
            lastErrorMessage = "JNI libtouchgrab.so gagal dimuat: ${TouchGrabNative.loadDetail}"
            return false
        }

        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(sysTouchLockLifecycleLock) {
            sessionId = ++sysTouchLockSessionId
            sysTouchLockStopFlag = stopFlag
        }

        val readyLatch = CountDownLatch(1)
        var startSucceeded = false
        val worker = Thread({
            runSystemTouchLockJni(sessionId, stopFlag, callbacks) { ok ->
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

    fun sendSystemTouchLockHeartbeat() {
        lastSysTouchLockHeartbeatElapsedMs = monotonicMs()
    }

    fun stopSystemTouchLock(reason: String) {
        stopSystemTouchLockInternal(reason.ifBlank { "dihentikan" })
    }

    fun getSystemTouchLockAbsRange(): IntArray = sysAbsRange.copyOf()

    fun destroyAll(reason: String = "destroy") {
        stopSystemTouchLockInternal(reason)
        closeKeyboard()
        closeMouse()
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun stopSystemTouchLockInternal(@Suppress("UNUSED_PARAMETER") reason: String) {
        val worker: Thread?
        synchronized(sysTouchLockLifecycleLock) {
            sysTouchLockSessionId++
            sysTouchLockStopFlag?.set(true)
            worker = sysTouchLockWorkerThread
        }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(800L)
            } catch (_: InterruptedException) {}
        }
    }

    private fun runSystemTouchLockJni(
        sessionId: Long,
        stopFlag: AtomicBoolean,
        callbacks: TouchLockCallbacks,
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

            val candidate = findTouchscreenCandidate()
            if (candidate == null) {
                lastErrorMessage = "Device touchscreen (gcore / multitouch) tidak ditemukan via getevent -p."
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
                lastSysTouchLockHeartbeatElapsedMs = monotonicMs()
                signalOnce(true)

                val rawCap = 256
                val rawTypes = IntArray(rawCap)
                val rawCodes = IntArray(rawCap)
                val rawValues = IntArray(rawCap)
                val parser = RawTouchStreamParser(emitSynMarkers = true)

                while (!stopFlag.get() && sessionId == sysTouchLockSessionId) {
                    val nowElapsed = monotonicMs()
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
                        if (parser.hasBatchData()) {
                            val arrs = parser.buildArrays()
                            val ok = callbacks.onTouchBatch(
                                parser.batchRawEvents,
                                parser.batchSynFrames,
                                arrs[0],
                                arrs[1],
                                arrs[2],
                                arrs[3],
                                arrs[4],
                                SystemClock.uptimeMillis()
                            )
                            if (!ok) {
                                stopReason = "callback_dead"
                                break
                            }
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
                        callbacks.onTouchLockCompleted(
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
            }
        }
    }

    private fun openUhidFd(targetLabel: String = "uhid"): FileDescriptor? {
        return try {
            val fd = Os.open(UHID_PATH, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
            lastOpenUhidResult = "OK ($UHID_PATH terbuka untuk $targetLabel, fdValid=${fd.valid()})"
            fd
        } catch (e: ErrnoException) {
            val msg = "Gagal buka $UHID_PATH ($targetLabel): errno=${e.errno} (${e.message})"
            lastErrorMessage = msg
            lastOpenUhidResult = "GAGAL: $msg"
            null
        } catch (t: Throwable) {
            val msg = "Gagal buka $UHID_PATH ($targetLabel): ${formatShortStackTrace(t)}"
            lastErrorMessage = msg
            lastOpenUhidResult = "GAGAL: $msg"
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
            lastErrorMessage = "Gagal UHID_CREATE2: ${formatShortStackTrace(t)}"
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
