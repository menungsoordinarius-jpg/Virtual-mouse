package com.sanny.pointertest

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shizuku UserService untuk membuat perangkat keyboard & mouse virtual UHID (/dev/uhid).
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

    override fun destroy() {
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
}
