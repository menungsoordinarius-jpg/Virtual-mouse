package com.sanny.pointertest

import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

sealed class ForwardedTouchOp {
    data class Down(
        val slotIndex: Int,
        val sx: Float,
        val sy: Float,
        val zone: String
    ) : ForwardedTouchOp()

    data class Move(
        val slotIndex: Int,
        val sx: Float,
        val sy: Float
    ) : ForwardedTouchOp()

    data class Up(
        val slotIndex: Int,
        val sx: Float,
        val sy: Float,
        val isCancel: Boolean
    ) : ForwardedTouchOp()
}

/**
 * Mengelola penyuntikan MotionEvent SOURCE_TOUCHSCREEN multi-jari ke Android lewat Shizuku
 * untuk jari yang diteruskan dari zona keyboard maupun zona tepi layar saat Kunci Sentuh aktif.
 *
 * Semua penyuntikan dijalankan berurutan pada thread tunggal khusus agar ACTION_DOWN,
 * ACTION_POINTER_DOWN, ACTION_MOVE, ACTION_POINTER_UP, ACTION_UP, dan ACTION_CANCEL
 * selalu konsisten dan tidak ada sentuhan yang tersangkut.
 */
class TouchForwardingInjector {

    private class ActivePointer(
        val slotIndex: Int,
        val pointerId: Int,
        var x: Float,
        var y: Float,
        val zone: String,
        val startUptimeMs: Long
    )

    private val activePointers = ArrayList<ActivePointer>(8)
    private var streamDownTimeMs: Long = 0L
    private var lastInjectedEventTimeMs: Long = 0L
    private var lastInjectionErrorLoggedAtMs: Long = 0L

    @Volatile
    private var isShutdown = false

    private val injectExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {}
            runnable.run()
        }, "TouchForwardInjectThread").apply {
            isDaemon = true
        }
    }

    fun enqueueBatch(ops: List<ForwardedTouchOp>) {
        if (ops.isEmpty() || isShutdown) return
        val timestampMs = SystemClock.uptimeMillis()
        try {
            injectExecutor.execute {
                processBatchOnInjectThread(ops, timestampMs)
            }
        } catch (_: Throwable) {}
    }

    fun cancelAllActiveTouches(reason: String, waitBriefly: Boolean = false) {
        if (isShutdown) return
        val timestampMs = SystemClock.uptimeMillis()
        val latch = if (waitBriefly) CountDownLatch(1) else null
        try {
            injectExecutor.execute {
                try {
                    cancelAllOnInjectThread(reason, timestampMs)
                } finally {
                    latch?.countDown()
                }
            }
            if (latch != null) {
                latch.await(150L, TimeUnit.MILLISECONDS)
            }
        } catch (_: Throwable) {}
    }

    fun shutdown(reason: String = "service_destroy") {
        if (isShutdown) return
        cancelAllActiveTouches(reason, waitBriefly = true)
        isShutdown = true
        try {
            injectExecutor.shutdown()
        } catch (_: Throwable) {}
    }

    private fun processBatchOnInjectThread(ops: List<ForwardedTouchOp>, batchUptimeMs: Long) {
        var i = 0
        val count = ops.size
        while (i < count) {
            when (val op = ops[i]) {
                is ForwardedTouchOp.Down -> {
                    handleDownOnInjectThread(op, batchUptimeMs)
                    i++
                }
                is ForwardedTouchOp.Move -> {
                    var anyMoved = false
                    while (i < count && ops[i] is ForwardedTouchOp.Move) {
                        val moveOp = ops[i] as ForwardedTouchOp.Move
                        val ptr = findPointer(moveOp.slotIndex)
                        if (ptr != null) {
                            ptr.x = moveOp.sx
                            ptr.y = moveOp.sy
                            anyMoved = true
                        }
                        i++
                    }
                    if (anyMoved && activePointers.isNotEmpty()) {
                        val t = nextStreamEventTime(batchUptimeMs)
                        injectCurrentPointers(
                            action = MotionEvent.ACTION_MOVE,
                            downTimeMs = streamDownTimeMs,
                            eventTimeMs = t,
                            isUpOrCancel = false,
                            releasedIdx = -1,
                            flags = 0
                        )
                    }
                }
                is ForwardedTouchOp.Up -> {
                    handleUpOnInjectThread(op, batchUptimeMs)
                    i++
                }
            }
        }
    }

    private fun handleDownOnInjectThread(op: ForwardedTouchOp.Down, batchUptimeMs: Long) {
        val existingIdx = findPointerIndex(op.slotIndex)
        if (existingIdx >= 0) {
            // Jika slot yang sama turun lagi sebelum UP, tutup dulu secara aman
            val prev = activePointers[existingIdx]
            val tCancel = nextStreamEventTime(batchUptimeMs)
            emitSinglePointerRemoval(existingIdx, prev, tCancel, isCancel = true, cancelReason = "reopen_slot")
        }

        val pointerId = op.slotIndex.coerceAtLeast(0)
        val newPtr = ActivePointer(
            slotIndex = op.slotIndex,
            pointerId = pointerId,
            x = op.sx,
            y = op.sy,
            zone = op.zone,
            startUptimeMs = batchUptimeMs
        )
        val wasEmpty = activePointers.isEmpty()
        activePointers.add(newPtr)
        val newIndex = activePointers.size - 1

        val eventTimeMs: Long
        val action: Int
        if (wasEmpty) {
            eventTimeMs = nextFreshDownTime(batchUptimeMs)
            streamDownTimeMs = eventTimeMs
            action = MotionEvent.ACTION_DOWN
        } else {
            eventTimeMs = nextStreamEventTime(batchUptimeMs)
            action = MotionEvent.ACTION_POINTER_DOWN or
                (newIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }

        injectCurrentPointers(
            action = action,
            downTimeMs = streamDownTimeMs,
            eventTimeMs = eventTimeMs,
            isUpOrCancel = false,
            releasedIdx = -1,
            flags = 0
        )
    }

    private fun handleUpOnInjectThread(op: ForwardedTouchOp.Up, batchUptimeMs: Long) {
        val idx = findPointerIndex(op.slotIndex)
        if (idx < 0) return
        val ptr = activePointers[idx]
        if (op.sx.isFinite() && op.sy.isFinite()) {
            ptr.x = op.sx
            ptr.y = op.sy
        }
        val t = nextStreamEventTime(batchUptimeMs)
        emitSinglePointerRemoval(
            idx = idx,
            ptr = ptr,
            eventTimeMs = t,
            isCancel = op.isCancel,
            cancelReason = "slot_cancel"
        )
    }

    private fun emitSinglePointerRemoval(
        idx: Int,
        ptr: ActivePointer,
        eventTimeMs: Long,
        isCancel: Boolean,
        cancelReason: String
    ) {
        val isLast = activePointers.size <= 1
        val action: Int
        val flags: Int
        if (isLast) {
            action = if (isCancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
            flags = if (isCancel) MotionEvent.FLAG_CANCELED else 0
        } else {
            action = MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            flags = if (isCancel) MotionEvent.FLAG_CANCELED else 0
        }

        injectCurrentPointers(
            action = action,
            downTimeMs = streamDownTimeMs,
            eventTimeMs = eventTimeMs,
            isUpOrCancel = true,
            releasedIdx = idx,
            flags = flags
        )

        activePointers.removeAt(idx)
        if (activePointers.isEmpty()) {
            streamDownTimeMs = 0L
        }

        val durationMs = (eventTimeMs - ptr.startUptimeMs).coerceAtLeast(0L)
        if (isCancel) {
            Logger.log(
                "TouchForward",
                "Jari diteruskan dibatalkan ($cancelReason) | zona=${ptr.zone} | durasi=${durationMs}ms | id=${ptr.pointerId}"
            )
        } else {
            Logger.log(
                "TouchForward",
                "Jari diteruskan selesai | zona=${ptr.zone} | durasi=${durationMs}ms | id=${ptr.pointerId}"
            )
        }
    }

    private fun cancelAllOnInjectThread(reason: String, batchUptimeMs: Long) {
        if (activePointers.isEmpty()) return
        val t = nextStreamEventTime(batchUptimeMs)
        injectCurrentPointers(
            action = MotionEvent.ACTION_CANCEL,
            downTimeMs = streamDownTimeMs,
            eventTimeMs = t,
            isUpOrCancel = true,
            releasedIdx = -1,
            flags = MotionEvent.FLAG_CANCELED
        )
        for (i in 0 until activePointers.size) {
            val ptr = activePointers[i]
            val durationMs = (t - ptr.startUptimeMs).coerceAtLeast(0L)
            Logger.log(
                "TouchForward",
                "Jari diteruskan dibatalkan ($reason) | zona=${ptr.zone} | durasi=${durationMs}ms | id=${ptr.pointerId}"
            )
        }
        activePointers.clear()
        streamDownTimeMs = 0L
    }

    private fun injectCurrentPointers(
        action: Int,
        downTimeMs: Long,
        eventTimeMs: Long,
        isUpOrCancel: Boolean,
        releasedIdx: Int,
        flags: Int
    ) {
        val count = activePointers.size
        if (count <= 0) return

        val props = Array(count) { idx ->
            MotionEvent.PointerProperties().apply {
                id = activePointers[idx].pointerId
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { idx ->
            val p = activePointers[idx]
            val zeroPressure = isUpOrCancel && (releasedIdx == -1 || releasedIdx == idx)
            MotionEvent.PointerCoords().apply {
                x = p.x
                y = p.y
                pressure = if (zeroPressure) 0f else 1f
                size = 1f
            }
        }

        val event = MotionEvent.obtain(
            downTimeMs,
            eventTimeMs,
            action,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            flags
        )
        try {
            val res = EventInjector.injectEvent(
                event = event,
                mode = EventInjector.INJECT_INPUT_EVENT_MODE_ASYNC,
                logResult = false
            )
            if (!res.success) {
                val now = SystemClock.uptimeMillis()
                if ((now - lastInjectionErrorLoggedAtMs) >= 1500L) {
                    lastInjectionErrorLoggedAtMs = now
                    Logger.log("TouchForward", "Gagal injeksi sentuhan diteruskan: ${res.details}")
                }
            }
        } finally {
            event.recycle()
        }
    }

    private fun nextFreshDownTime(candidateMs: Long): Long {
        val t = maxOf(candidateMs, lastInjectedEventTimeMs)
        lastInjectedEventTimeMs = t
        return t
    }

    private fun nextStreamEventTime(candidateMs: Long): Long {
        val t = maxOf(candidateMs, streamDownTimeMs, lastInjectedEventTimeMs)
        lastInjectedEventTimeMs = t
        return t
    }

    private fun findPointerIndex(slotIndex: Int): Int {
        for (i in 0 until activePointers.size) {
            if (activePointers[i].slotIndex == slotIndex) return i
        }
        return -1
    }

    private fun findPointer(slotIndex: Int): ActivePointer? {
        val idx = findPointerIndex(slotIndex)
        return if (idx >= 0) activePointers[idx] else null
    }
}
