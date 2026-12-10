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
 * Shizuku UserService untuk membuat perangkat keyboard virtual UHID (/dev/uhid).
 * Berjalan di proses Shizuku sehingga dapat mengakses /dev/uhid jika diizinkan sistem.
 */
@Keep
class ControllerUhidUserService : IControllerUhidService.Stub {

    constructor() : super()

    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    companion object {
        private const val UHID_PATH = "/dev/uhid"
        private const val UHID_DESTROY = 1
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
    }

    private var uhidFd: FileDescriptor? = null
    private val eventBytes = ByteArray(UHID_EVENT_SIZE)
    private val eventBuffer: ByteBuffer = ByteBuffer.wrap(eventBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val drainBytes = ByteArray(UHID_EVENT_SIZE)

    @Volatile
    private var lastErrorMessage: String = ""

    @Synchronized
    override fun openKeyboard(): Boolean {
        closeKeyboardInternal()
        lastErrorMessage = ""

        val fd: FileDescriptor = try {
            Os.open(UHID_PATH, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            lastErrorMessage = "Gagal buka $UHID_PATH: errno=${e.errno} (${e.message})"
            return false
        } catch (t: Throwable) {
            lastErrorMessage = "Gagal buka $UHID_PATH: ${t.javaClass.simpleName} - ${t.message}"
            return false
        }

        uhidFd = fd

        return try {
            eventBytes.fill(0)
            eventBuffer.clear()
            eventBuffer.putInt(UHID_CREATE2)

            val nameBytes = "PointerTest Controller Keyboard".toByteArray(Charsets.UTF_8)
            val physBytes = "uhid/pointertest/controller".toByteArray(Charsets.UTF_8)
            val uniqBytes = "pt_ctrl_kbd_1".toByteArray(Charsets.UTF_8)

            eventBuffer.position(4)
            eventBuffer.put(nameBytes, 0, nameBytes.size.coerceAtMost(127))
            eventBuffer.position(4 + 128)
            eventBuffer.put(physBytes, 0, physBytes.size.coerceAtMost(63))
            eventBuffer.position(4 + 128 + 64)
            eventBuffer.put(uniqBytes, 0, uniqBytes.size.coerceAtMost(63))
            eventBuffer.position(4 + 128 + 64 + 64)
            eventBuffer.putShort(KEYBOARD_REPORT_DESCRIPTOR.size.toShort())
            eventBuffer.putShort(BUS_USB.toShort())
            eventBuffer.putInt(0x1234) // vendor
            eventBuffer.putInt(0x5678) // product
            eventBuffer.putInt(1)      // version
            eventBuffer.putInt(0)      // country
            eventBuffer.put(KEYBOARD_REPORT_DESCRIPTOR)

            writeFullEvent(fd)
            // Beri waktu singkat agar kernel & InputReader mendaftarkan UHID keyboard
            try {
                Thread.sleep(60L)
            } catch (_: InterruptedException) {}
            drainIncomingEvents(fd)
            true
        } catch (e: ErrnoException) {
            lastErrorMessage = "Gagal UHID_CREATE2: errno=${e.errno} (${e.message})"
            closeKeyboardInternal()
            false
        } catch (t: Throwable) {
            lastErrorMessage = "Gagal UHID_CREATE2: ${t.javaClass.simpleName} - ${t.message}"
            closeKeyboardInternal()
            false
        }
    }

    @Synchronized
    override fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean {
        val fd = uhidFd
        if (fd == null || !fd.valid()) {
            lastErrorMessage = "Perangkat UHID belum terbuka"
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

            writeFullEvent(fd)
            true
        } catch (e: ErrnoException) {
            lastErrorMessage = "Gagal UHID_INPUT2: errno=${e.errno} (${e.message})"
            false
        } catch (t: Throwable) {
            lastErrorMessage = "Gagal UHID_INPUT2: ${t.javaClass.simpleName} - ${t.message}"
            false
        }
    }

    @Synchronized
    override fun closeKeyboard() {
        closeKeyboardInternal()
    }

    override fun getLastError(): String = lastErrorMessage

    override fun destroy() {
        closeKeyboard()
        System.exit(0)
    }

    private fun closeKeyboardInternal() {
        val fd = uhidFd ?: return
        uhidFd = null
        try {
            if (fd.valid()) {
                // Pastikan semua tombol dilepas sebelum perangkat dihancurkan
                try {
                    eventBytes.fill(0)
                    eventBuffer.clear()
                    eventBuffer.putInt(UHID_INPUT2)
                    eventBuffer.putShort(8.toShort())
                    writeFullEvent(fd)
                } catch (_: Throwable) {}

                try {
                    eventBytes.fill(0)
                    eventBuffer.clear()
                    eventBuffer.putInt(UHID_DESTROY)
                    writeFullEvent(fd)
                } catch (_: Throwable) {}

                try {
                    Os.close(fd)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun writeFullEvent(fd: FileDescriptor) {
        var offset = 0
        while (offset < UHID_EVENT_SIZE) {
            val written = Os.write(fd, eventBytes, offset, UHID_EVENT_SIZE - offset)
            if (written <= 0) {
                throw ErrnoException("write", OsConstants.EIO)
            }
            offset += written
        }
    }

    private fun drainIncomingEvents(fd: FileDescriptor) {
        while (true) {
            try {
                val read = Os.read(fd, drainBytes, 0, drainBytes.size)
                if (read <= 0) break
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
