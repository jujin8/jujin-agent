package com.jujin.agent.cli;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * **诊断进度**：一行实时进度 + 结束时的有序树。
 *
 * <h2>为什么不逐节点打行（第一版的做法）</h2>
 * full 档 ~30 节点，逐行打出来是 30 行，而且**顺序是"完成先后"不是"进度先后"** ——
 * 实测出现 `40% 解禁分析` 排在 `22% 情绪分析` 之前（并行分支谁先返回谁先打印）。
 * 用户看到的是一个乱序列表，结论被淹在最后一行。
 *
 * <h2>现在的做法</h2>
 * <ol>
 *   <li>运行中：**单行**用 {@code \r} 原地刷新（不占滚动历史，也不需要固定区域）</li>
 *   <li>结束：按 progress 排序打**折叠树**（同阶段合并）+ 最慢节点 + 结论</li>
 * </ol>
 * 非 TTY（管道/日志）不做原地刷新，改成每 20% 打一行，避免刷屏。
 */
public final class TuiDiagnosis {

    private record Node(String id, String label, int progress, long ms) {}

    private final Map<String, Node> done = new LinkedHashMap<>();
    private final Map<String, Long> started = new LinkedHashMap<>();
    private String decision;
    private int confidence = -1;
    private int calibratedConfidence = -1;
    private boolean calibrationApplied;
    private int calibrationSamples;
    private double position = -1;
    private boolean lastLineWasLive;
    private int lastPrintedBucket = -1;

    /** 喂一个节点事件；返回需要**换行输出**的行（实时刷新由 {@link #liveLine()} 负责）。 */
    public List<String> onEvent(String node, String status, String label, int progress, long now) {
        if (node == null) return List.of();
        if ("start".equals(status)) {
            started.put(node, now);
            return List.of();
        }
        if ("result".equals(status)) return List.of();      // 结论单独走 onResult
        if (!"done".equals(status)) return List.of();

        Long t0 = started.remove(node);
        long ms = t0 == null ? 0 : now - t0;
        done.put(node, new Node(node, label == null || label.isBlank() ? node : label, progress, ms));

        // 非 TTY：按 20% 桶各打一行，避免 30 行刷屏
        if (!Tty.isInteractive()) {
            int bucket = progress / 20;
            if (bucket > lastPrintedBucket) {
                lastPrintedBucket = bucket;
                return List.of(String.format(Locale.ROOT, "  … %d%%（已完成 %d 个节点）", progress, done.size()));
            }
        }
        return List.of();
    }

    /** 实时进度行（调用方用 {@code \r} 原地刷）。返回 null 表示没有可显示的内容。 */
    public String liveLine() {
        if (done.isEmpty()) return null;
        var latest = done.values().stream().max(Comparator.comparingInt(Node::progress)).orElse(null);
        if (latest == null) return null;
        int pct = latest.progress;
        int filled = Math.max(0, Math.min(10, pct / 10));
        String bar = "●".repeat(filled) + "○".repeat(10 - filled);
        lastLineWasLive = true;
        return String.format(Locale.ROOT, "%s %3d%%  已完成 %d 个节点  最近：%s", bar, pct, done.size(), latest.label);
    }

    /** 兼容旧调用：没有校准时，校准值等于原始值。 */
    public void onResult(String decision, int confidence, double position) {
        onResult(decision, confidence, confidence, false, 0, position);
    }

    /**
     * @param calibratedConfidence 经历史回填校准后的置信度；-1/null 时回退到原始值
     * @param calibrationApplied 是否实际应用了校准（HOLD / 样本不足时为 false）
     * @param calibrationSamples 参与校准的历史样本数（0 = 未知/无样本）
     */
    public void onResult(String decision, int confidence, int calibratedConfidence,
                         boolean calibrationApplied, int calibrationSamples, double position) {
        this.decision = decision;
        this.confidence = confidence;
        this.calibratedConfidence = calibratedConfidence < 0 ? confidence : calibratedConfidence;
        this.calibrationApplied = calibrationApplied;
        this.calibrationSamples = Math.max(0, calibrationSamples);
        this.position = position;
    }

    /**
     * 结束：按进度排序的折叠树。
     *
     * <p>折叠规则：同一进度区间的节点合成一档（`50–58%`），只列名字与最慢耗时 ——
     * 40 行压缩到 6~8 行，结论才看得见。
     */
    public List<String> tree() {
        var out = new ArrayList<String>();
        if (lastLineWasLive) out.add("");       // 结束掉那行实时进度
        if (done.isEmpty()) {
            out.add("（未收到节点事件）");
        } else {
            var sorted = done.values().stream()
                .sorted(Comparator.comparingInt(Node::progress)).toList();
            // 按 10% 分档
            var buckets = new LinkedHashMap<Integer, List<Node>>();
            for (var n : sorted) buckets.computeIfAbsent(n.progress / 10 * 10, k -> new ArrayList<>()).add(n);
            for (var e : buckets.entrySet()) {
                var nodes = e.getValue();
                long slowest = nodes.stream().mapToLong(Node::ms).max().orElse(0);
                // 缓存回放时 start/done 同时到达，耗时全是 0 —— 那就别显示"最慢 0.0s"（等于没信息）
                var names = nodes.stream().map(Node::label).toList();
                out.add(String.format(Locale.ROOT, "  %3d%%  %s%s",
                    e.getKey(), String.join(" · ", names),
                    // 阈值 100ms：缓存回放/瞬时节点会给 1ms 级"耗时"，显示成 0.0s 是噪音
                    slowest >= 100 ? String.format(Locale.ROOT, "   [最慢 %.1fs]", slowest / 1000.0) : ""));
            }
            var slow = sorted.stream().filter(n -> n.ms >= 100)
                .max(Comparator.comparingLong(Node::ms)).orElse(null);
            var sb = new StringBuilder("─ 共 ").append(done.size()).append(" 个节点");
            if (slow != null) {
                sb.append(String.format(Locale.ROOT, " · 最慢 %s %.1fs", slow.label, slow.ms / 1000.0));
            } else {
                sb.append("（缓存回放，无实时耗时）");
            }
            out.add(sb.toString());
        }
        if (decision != null) {
            var sb = new StringBuilder("结论：").append(decision);
            if (confidence >= 0) {
                sb.append("（置信度 ");
                if (calibrationApplied) {
                    sb.append(calibratedConfidence).append("% 校准");
                    if (confidence != calibratedConfidence) {
                        sb.append("，原始 ").append(confidence).append("%");
                    }
                    if (calibrationSamples > 0) {
                        sb.append("，样本 ").append(calibrationSamples);
                    }
                } else {
                    sb.append(confidence).append("%，未校准");
                    if (calibrationSamples > 0) {
                        sb.append("，样本 ").append(calibrationSamples);
                    }
                }
                sb.append("）");
            }
            if (position >= 0) sb.append(String.format(Locale.ROOT, " 建议仓位 %.0f%%", position));
            out.add(sb.toString());
        }
        return out;
    }

    public int doneCount() { return done.size(); }
}
