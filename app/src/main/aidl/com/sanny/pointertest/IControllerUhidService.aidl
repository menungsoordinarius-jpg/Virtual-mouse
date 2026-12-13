package com.sanny.pointertest;

import android.os.Bundle;
import com.sanny.pointertest.ITouchGrabEventCallback;

interface IControllerUhidService {
    void destroy() = 16777114;
    boolean openKeyboard() = 1;
    boolean sendKeyReport(int modifierMask, in byte[] keyCodes) = 2;
    void closeKeyboard() = 3;
    String getLastError() = 4;
    boolean openMouse() = 5;
    boolean sendMouseReport(int buttonsMask, int dx, int dy, int wheel) = 6;
    void closeMouse() = 7;
    String getMouseDebugInfo() = 8;
    boolean startTouchGrabTest(IBinder clientToken, long durationMs) = 9;
    void stopTouchGrabTest(String reason) = 10;
    String getTouchGrabTestStatus() = 11;
    boolean startTouchGrabStreamTest(IBinder clientToken, long durationMs, ITouchGrabEventCallback callback) = 12;
    boolean startSystemTouchLock(IBinder clientToken, ITouchGrabEventCallback callback) = 13;
    void sendSystemTouchLockHeartbeat() = 14;
    void stopSystemTouchLock(String reason) = 15;
    int[] getSystemTouchLockAbsRange() = 16;
    String setSurfaceControlSkipScreenshot(in Bundle payload, boolean skip) = 17;
}
