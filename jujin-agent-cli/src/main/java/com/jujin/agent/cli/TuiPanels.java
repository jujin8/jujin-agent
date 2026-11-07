package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * **抽屉面板的渲染**（纯函数：JSON 文本 → 要打印的行）。
 *
 * <h2>为什么必须结构化</h2>
 * 抽屉原本直接 `println(json)`。用户看不懂，也没法比较 —— 面版的存在意义是
 * "一眼看出哪条任务该管、哪个渠道被打狠了"。所以这里把 JSON 变成**定宽表格**。
 *
 * <p>抽成纯函数同样是为了可测：面板里的时间格式、状态词、空数据提示都是有判断的逻辑。
 */
public final class TuiPanels {

    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private TuiPanels() {}

    /** `/sched`：定时任务表。 */
    public static List<String> schedules(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/schedules 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root.getArray("schedules");
            if (arr == null || arr.size() == 0) {
                return List.of("（还没有定时任务 —— 在对话里说「每天早上 9 点给我一份简报」即可创建）");
            }
            var out = new ArrayList<String>();
            out.add(String.format("%-18s %-14s %-13s %-8s %s", "名称", "cron", "下次触发", "上次", "结果"));
            for (int i = 0; i < arr.size(); i++) {
                var s = arr.getObject(i);
                String name = cut(str(s, "name"), 18);
                String cron = cut(str(s, "cron"), 14);
                // 这两个字段是 **ISO 字符串**（不是 epoch 数字）—— 用 num() 会静默取到 0，
                // 面板就显示成"未排期"，而任务其实排得好好的（实测踩到）
                Instant next = instant(s, "nextFireAt");
                Instant last = instant(s, "lastFiredAt");
                String status = str(s, "lastStatus");
                if (status == null || status.isBlank()) status = "从未运行";
                if ("skipped".equals(status)) status = "跳过";
                if ("ok".equals(status)) status = "成功";
                if ("failed".equals(status)) status = "失败";
                String err = str(s, "lastError");
                out.add(String.format("%-18s %-14s %-13s %-8s %s%s",
                    name, cron, next != null ? TIME.format(next) : "未排期",
                    last != null ? TIME.format(last) : "—",
                    status, err == null || err.isBlank() ? "" : " · " + cut(err, 30)));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/data`：渠道限流与压力表。429 高亮为"被限"，403 视为"已进风控"。 */
    public static List<String> channels(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/metrics/channels 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var observed = root.getArray("observed");
            var out = new ArrayList<String>();
            out.add(String.format("%-30s %6s %8s %7s %6s %7s", "渠道", "rate/s", "请求", "429", "403", "均耗时"));
            if (observed != null) {
                for (int i = 0; i < observed.size(); i++) {
                    var o = observed.getObject(i);
                    long r429 = num(o, "status429");
                    long r403 = num(o, "status403");
                    double rate = dbl(o, "ratePerSecond");
                    String flag = r403 > 0 ? " ⚠风控" : (r429 > 0 ? " ⚠限流" : "");
                    out.add(String.format("%-30s %6s %8d %7d %6d %6dms%s",
                        cut(str(o, "host"), 30),
                        rate < 0 ? "未配" : String.valueOf((long) rate),
                        num(o, "requests"), r429, r403, num(o, "avgMillis"), flag));
                }
            }
            if (out.size() == 1) out.add("（还没有请求 —— 启动后跑过一次采集才会有数据）");
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** 时间字段：先按 ISO 字符串解析，退化到 epoch 毫秒，都没有返回 null。 */
    private static Instant instant(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            String s = o.getString(k);
            if (s != null && !s.isBlank()) return Instant.parse(s);
        } catch (RuntimeException ignored) { }
        long v = num(o, k);
        return v > 0 ? Instant.ofEpochMilli(v) : null;
    }

    /** `/model`：LLM 用量与缓存命中。 */
    public static List<String> llm(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/metrics/llm 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            long req = num(r, "requests");
            out.add(String.format("请求 %d 次 · prompt %d tok · completion %d tok",
                req, num(r, "promptTokens"), num(r, "completionTokens")));
            double hit = dbl(r, "cacheHitRate");
            out.add(hit < 0 ? "缓存命中率：未上报（provider 不支持）"
                : String.format("缓存命中率 %.1f%% · 命中 %d / 未命中 %d tok",
                    hit * 100, num(r, "cacheHitTokens"), num(r, "cacheMissTokens")));
            double first = dbl(r, "avgFirstTokenMs");
            if (first >= 0) {
                out.add(String.format("首 token 平均 %.0fms · 最慢 %.0fms", first, dbl(r, "maxFirstTokenMs")));
            }
            var byModel = r.getObject("byModel");
            if (byModel != null && !byModel.isEmpty()) {
                out.add("按模型：");
                // 值可能是**数字**（调用次数）也可能是对象（不同版本不同）：一律 get() 后转字符串，
                // 用 getObject() 会在数字上抛 "Expected a JSON object, found a number"（实测踩到）
                for (String k : byModel.keySet()) out.add("  " + k + " → " + byModel.get(k));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/bt` 进度：一行。 */
    public static String backtestProgress(String json) {
        if (json == null || json.isBlank()) return "（取不到回测进度）";
        try {
            var r = JsonUtils.parseObject(json);
            long cur = num(r, "currentDay");
            long tot = num(r, "totalDays");
            boolean running = Boolean.TRUE.equals(r.getBoolean("running"));
            String date = str(r, "date");
            // 失败原因编码在 date 里（tracker 的既有约定：`ERROR: xxx`）。
            // 之前只看到"未在运行"，用户无从知道为什么 —— 这是必须显示的信息。
            if (date != null && date.startsWith("ERROR:")) {
                return "✗ 回测失败：" + date.substring(6).strip();
            }
            if (tot > 0) {
                return String.format("⏳ %s %d/%d (%d%%) %s",
                    str(r, "strategyId"), cur, tot, cur * 100 / tot, date == null ? "" : date);
            }
            return running ? "⏳ 启动中…" : "（回测未在运行）";
        } catch (RuntimeException e) {
            return "（解析失败：" + e.getMessage() + "）";
        }
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, Math.max(0, n - 1)) + "…";
    }

    private static String str(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getString(k);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long num(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getLong(k);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getDouble(k);
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
