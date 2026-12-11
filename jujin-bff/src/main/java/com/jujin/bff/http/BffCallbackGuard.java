package com.jujin.bff.http;

/** 回调时间戳重放窗口；与事件账本一起形成“窗口内只处理一次”。 */
final class BffCallbackGuard {

    private BffCallbackGuard() {}

    static boolean fresh(String timestamp, long nowEpochSeconds, long toleranceSeconds) {
        if (timestamp == null || timestamp.isBlank()) return false;
        try {
            long ts = Long.parseLong(timestamp.strip());
            return Math.abs(nowEpochSeconds - ts) <= Math.max(0, toleranceSeconds);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
