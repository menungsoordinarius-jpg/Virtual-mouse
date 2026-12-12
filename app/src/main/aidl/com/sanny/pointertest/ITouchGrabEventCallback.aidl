package com.sanny.pointertest;

oneway interface ITouchGrabEventCallback {
    void onTouchBatch(
        int totalRawEventsDelta,
        int synFramesDelta,
        in int[] slots,
        in int[] trackingIds,
        in int[] posX,
        in int[] posY,
        in int[] fingerActions,
        long elapsedMs
    );
    void onTestLog(String message);
    void onTestCompleted(boolean success, String releaseReason, String errorMessage, boolean screenRestored);
}
