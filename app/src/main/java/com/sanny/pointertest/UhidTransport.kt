package com.sanny.pointertest

import android.content.ServiceConnection
import android.os.IBinder
import rikka.shizuku.Shizuku

/**
 * Abstraksi transport UHID & Kunci Sentuh Sistem yang menyatukan
 * jalur Shizuku UserService dan jalur cadangan Helper mode.
 */
interface UhidTransport {
    val method: UhidActiveMethod
    fun isAlive(): Boolean
    fun openKeyboard(): Boolean
    fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean
    fun closeKeyboard()
    fun openMouse(): Boolean
    fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean
    fun closeMouse()
    fun getMouseDebugInfo(): String
    fun getLastError(): String
    fun startSystemTouchLock(
        clientToken: IBinder?,
        aidlCallback: ITouchGrabEventCallback
    ): Boolean
    fun sendSystemTouchLockHeartbeat()
    fun stopSystemTouchLock(reason: String)
    fun getSystemTouchLockAbsRange(): IntArray
    fun close(preserveHidShellIfAny: Boolean = false)
}

class UserServiceUhidTransport(
    val service: IControllerUhidService,
    private val args: Shizuku.UserServiceArgs?,
    private val connection: ServiceConnection?
) : UhidTransport {

    override val method: UhidActiveMethod = UhidActiveMethod.USER_SERVICE

    override fun isAlive(): Boolean {
        return try {
            service.asBinder().isBinderAlive && service.asBinder().pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    override fun openKeyboard(): Boolean = service.openKeyboard()

    override fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean =
        service.sendKeyReport(modifierMask, keyCodes)

    override fun closeKeyboard() {
        try {
            service.closeKeyboard()
        } catch (_: Throwable) {}
    }

    override fun openMouse(): Boolean = service.openMouse()

    override fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean =
        service.sendMouseReport(buttonsMask, dx, dy, wheel)

    override fun closeMouse() {
        try {
            service.closeMouse()
        } catch (_: Throwable) {}
    }

    override fun getMouseDebugInfo(): String {
        return try {
            service.mouseDebugInfo
        } catch (t: Throwable) {
            "getMouseDebugInfo error: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun getLastError(): String {
        return try {
            service.lastError
        } catch (_: Throwable) {
            ""
        }
    }

    override fun startSystemTouchLock(
        clientToken: IBinder?,
        aidlCallback: ITouchGrabEventCallback
    ): Boolean = service.startSystemTouchLock(clientToken, aidlCallback)

    override fun sendSystemTouchLockHeartbeat() {
        service.sendSystemTouchLockHeartbeat()
    }

    override fun stopSystemTouchLock(reason: String) {
        try {
            service.stopSystemTouchLock(reason)
        } catch (_: Throwable) {}
    }

    override fun getSystemTouchLockAbsRange(): IntArray {
        return try {
            service.systemTouchLockAbsRange
        } catch (_: Throwable) {
            intArrayOf(0, 0, 0, 0)
        }
    }

    override fun close(preserveHidShellIfAny: Boolean) {
        try {
            service.stopSystemTouchLock("unbind_uhid")
        } catch (_: Throwable) {}
        try {
            service.closeKeyboard()
        } catch (_: Throwable) {}
        try {
            service.closeMouse()
        } catch (_: Throwable) {}
        if (args != null && connection != null) {
            try {
                Shizuku.unbindUserService(args, connection, true)
            } catch (_: Throwable) {}
        }
    }
}

class HelperUhidTransport(
    val client: UhidHelperClient
) : UhidTransport {

    override val method: UhidActiveMethod = UhidActiveMethod.HELPER

    override fun isAlive(): Boolean = client.isAlive()

    override fun openKeyboard(): Boolean = client.openKeyboard()

    override fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean =
        client.sendKeyReport(modifierMask, keyCodes)

    override fun closeKeyboard() = client.closeKeyboard()

    override fun openMouse(): Boolean = client.openMouse()

    override fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean =
        client.sendMouseReport(buttonsMask, dx, dy, wheel)

    override fun closeMouse() = client.closeMouse()

    override fun getMouseDebugInfo(): String = client.getMouseDebugInfo()

    override fun getLastError(): String = client.queryLastError()

    override fun startSystemTouchLock(
        clientToken: IBinder?,
        aidlCallback: ITouchGrabEventCallback
    ): Boolean = client.startSystemTouchLock()

    override fun sendSystemTouchLockHeartbeat() = client.sendTouchLockHeartbeat()

    override fun stopSystemTouchLock(reason: String) = client.stopSystemTouchLock(reason)

    override fun getSystemTouchLockAbsRange(): IntArray = client.absRange.copyOf()

    override fun close(preserveHidShellIfAny: Boolean) {
        client.close(sendShutdown = true)
    }
}
