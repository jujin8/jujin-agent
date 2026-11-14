package com.jujin.agent.storage.evidence;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * **一次诊断内的证据账本** —— 给每条证据分配 `E1`、`E2`…，并记住它是什么。
 *
 * <h2>为什么需要 run/会话级编号</h2>
 * 工具输出里的 `[E1]` 若按"单次响应"编号，PM 在下一次工具调用后又看到 `[E1]`，
 * 引用就指不准；chat 多轮重复 E1 也会让历史来源混淆。账本在一次诊断/一个会话内
 * 连续编号，结束时把 entries 交给结果/日志；chat 用 {@link #EvidenceLedger(int)}
 * 从上一轮最大编号继续。
 *
 * <h2>并发</h2>
 * 工具可能在不同虚拟线程上并行（AgentLoop 的时限执行器），编号必须原子 —— 全方法同步。
 */
public final class EvidenceLedger {

    /** 一条证据的索引项（只留定位所需，不存正文）。 */
    public record Entry(String id, String sourceId, String title, String uri, LocalDate dated) {}

    private final List<Entry> entries = new ArrayList<>();
    /** URI → 已分配编号：同一来源在一次工具批里重复出现时不再发第二个 E#。 */
    private final Map<String, String> byUri = new LinkedHashMap<>();
    private int seq;

    /** 从 0 开始（单轮/单次诊断）。 */
    public EvidenceLedger() {
        this(0);
    }

    /**
     * 从会话已有编号之后继续（chat 多轮共用账本序号）。
     *
     * @param startSeq 上一轮已经用到的最大 E 编号，例如 E3 → 传 3
     */
    public EvidenceLedger(int startSeq) {
        this.seq = Math.max(0, startSeq);
    }

    /** 给证据分配编号；已编号的原样返回（幂等）。 */
    public synchronized Evidence assign(Evidence e) {
        if (e == null) return null;
        if (e.id() != null && !e.id().isBlank()) return e;
        String uri = e.uri() == null ? "" : e.uri().strip();
        String existing = uri.isEmpty() ? null : byUri.get(uri);
        if (existing != null) return e.withId(existing);
        String id = "E" + (++seq);
        entries.add(new Entry(id, e.sourceId(), e.title(), e.uri(), e.dated()));
        if (!uri.isEmpty()) byUri.put(uri, id);
        return e.withId(id);
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    /** 当前已用到的最大编号（没有证据时为 0）。 */
    public synchronized int lastSeq() {
        return seq;
    }

    public synchronized int size() {
        return entries.size();
    }

    /** 给人看的一行汇总（SSE 事件/日志）。 */
    public synchronized String summary() {
        if (entries.isEmpty()) return "（本次未取用任何外部证据）";
        StringBuilder sb = new StringBuilder();
        for (var e : entries) {
            if (sb.length() > 0) sb.append("；");
            sb.append('[').append(e.id()).append("] ").append(shorten(e.title(), 40));
            sb.append("（").append(e.sourceId());
            if (e.dated() != null) sb.append('，').append(e.dated());
            sb.append('）');
        }
        return sb.toString();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
