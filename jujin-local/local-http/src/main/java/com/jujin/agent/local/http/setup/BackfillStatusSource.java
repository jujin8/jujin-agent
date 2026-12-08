package com.jujin.agent.local.http.setup;

/**
 * setup 状态页需要的回填摘要 —— 窄接口，避免状态服务直接依赖重型
 * {@code DataBackfillService}，单测可以给一个固定快照。
 */
@FunctionalInterface
public interface BackfillStatusSource {

    Snapshot snapshot();

    record Snapshot(String status, boolean running, int percent,
                    String currentWindow, String updatedAt) {
        public static Snapshot idle() {
            return new Snapshot("idle", false, 0, null, null);
        }
    }
}
