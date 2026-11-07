package com.jujin.agent.abilities.support.dataops;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「数据更新跑到哪一步了」—— 供 agent 回答进度类问题。
 *
 * <h2>为什么要单独一个入口</h2>
 * 采集是 60~90 分钟的异步任务。用户问"更新完了吗 / 卡住了吗"，如果没有这个入口，
 * agent 只能回答"我不知道"或去猜 —— 而**猜进度比不回答更糟**（会让人误以为快好了）。
 *
 * <h2>刻意不提供"预计剩余时间"</h2>
 * 各步耗时差两个数量级（预热 5 秒 vs 全市场 60 分钟），任何 ETA 都是编的。
 * 只报事实：当前第几步、步名、已运行多久、上次结果。
 */
public final class DataUpdateStatus {

    /** 任务 id 与"用户口语"的映射 —— 模型按人话提问时也能命中。 */
    private static final Map<String, String> ALIASES = Map.of(
        "collect", "数据采集", "weekly-collect", "全量重采",
        "batch", "批量评分", "reflect", "复盘", "cleanup", "清理");

    /** 任务进度登记处（app 模块持有；这里用反射式解耦，避免 abilities → app 的反向依赖）。 */
    private final java.util.function.Function<String, Map<String, Object>> snapshotFn;
    private final java.util.function.Supplier<Map<String, Map<String, Object>>> allFn;

    /**
     * @param snapshotFn 取单个任务进度
     * @param allFn      取全部任务进度
     */
    public DataUpdateStatus(java.util.function.Function<String, Map<String, Object>> snapshotFn,
                            java.util.function.Supplier<Map<String, Map<String, Object>>> allFn) {
        this.snapshotFn = snapshotFn;
        this.allFn = allFn;
    }

    /** 全部任务的人读摘要。 */
    public String reportAll() {
        var all = allFn.get();
        if (all == null || all.isEmpty()) {
            return "还没有任何任务运行记录（进程刚启动，或只在启动预热跑过 watchlist）。";
        }
        var sb = new StringBuilder("任务状态：\n");
        all.forEach((id, m) -> sb.append("  ").append(describe(id, m)).append('\n'));
        return sb.toString();
    }

    /** 单个任务的摘要；未知任务如实说"没跑过"。 */
    public String report(String taskId) {
        String id = taskId == null ? "" : taskId.strip();
        if (id.isBlank()) return reportAll();
        var m = snapshotFn.apply(id);
        if (m == null) {
            return "任务 " + id + " 还没有运行记录。已知任务：" + String.join("、", ALIASES.keySet());
        }
        return describe(id, m);
    }

    private static String describe(String id, Map<String, Object> m) {
        String label = ALIASES.getOrDefault(id, id);
        boolean running = Boolean.TRUE.equals(m.get("running"));
        Object stepsObj = m.get("completedSteps");
        int steps = stepsObj instanceof Number n ? n.intValue() : 0;
        if (running) {
            Object phase = m.get("phase");
            Object elapsed = m.get("elapsedSeconds");
            long secs = elapsed instanceof Number n ? n.longValue() : 0;
            return String.format("%s（%s）：第 %d 步「%s」已完成，已运行 %s",
                label, id, steps, phase == null ? "启动中" : phase, human(secs));
        }
        Object err = m.get("lastError");
        Object dur = m.get("lastDurationMs");
        long ms = dur instanceof Number n ? n.longValue() : 0;
        if (ms <= 0 && steps == 0) return label + "（" + id + "）：还没跑过";
        if (err != null && !String.valueOf(err).isBlank()) {
            return String.format("%s（%s）：上次失败 —— %s（耗时 %s）",
                label, id, err, human(ms / 1000));
        }
        return String.format("%s（%s）：上次完成，共 %d 步，耗时 %s",
            label, id, steps, human(ms / 1000));
    }

    private static String human(long seconds) {
        if (seconds < 60) return seconds + " 秒";
        long m = seconds / 60;
        return m < 60 ? (m + " 分 " + (seconds % 60) + " 秒") : (m / 60 + " 小时 " + (m % 60) + " 分");
    }
}
