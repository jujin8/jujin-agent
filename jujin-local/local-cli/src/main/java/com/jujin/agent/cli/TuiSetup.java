package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;

import java.time.Duration;
import java.util.Locale;

/**
 * TUI 的首启向导与数据回填入口。
 *
 * <p>与 Web `/setup` 对齐：状态接口默认不探测；测试走最小 completion；
 * 保存只写账户级配置。key 只在内存里停留一次请求，masked 输入不进入历史，
 * 任何输出都不回显 key。
 */
final class TuiSetup {

    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(45);
    private static final long CACHE_NANOS = Duration.ofSeconds(20).toNanos();

    record Status(boolean available, boolean configured, String keySource,
                  String baseUrl, String fastModel, String deepModel,
                  String attention, String health, String healthDetail,
                  boolean setupRequired, int percent, String currentWindow) {
        static Status unavailable() {
            return new Status(false, false, "missing", "", "", "", "none",
                "UNKNOWN", "", false, 0, null);
        }

        /** 配置字段是否齐全；key 缺失由 configured 单独表达。 */
        boolean missingConfig() {
            return baseUrl == null || baseUrl.isBlank()
                || fastModel == null || fastModel.isBlank()
                || deepModel == null || deepModel.isBlank();
        }

        /**
         * 是否可对话：有 key、字段齐全，且网关探测为 READY/UNSUPPORTED。
         *
         * <p>`UNSUPPORTED` 表示 `/models` 不可用但网关可达（例如只支持 completion），
         * 仍可视为就绪；真正的请求错误由聊天时的 401/限流返回。
         */
        boolean ready() {
            return configured && !missingConfig()
                && ("READY".equalsIgnoreCase(health) || "UNSUPPORTED".equalsIgnoreCase(health));
        }

        String healthLabel() {
            return switch (health == null ? "UNKNOWN" : health.toUpperCase(Locale.ROOT)) {
                case "READY" -> "网关可达";
                case "UNSUPPORTED" -> "网关可达（未列出模型）";
                case "INVALID_KEY" -> "API Key 无效";
                case "INSUFFICIENT_BALANCE" -> "余额不足";
                case "RATE_LIMITED" -> "被限流";
                case "UNREACHABLE" -> "网关不可达";
                case "MISSING_KEY" -> "缺少 API Key";
                default -> "尚未探测";
            };
        }
    }

    /** 测试可注入的输入缝；生产由 JLine 实现。 */
    interface Prompter {
        String read(String label, boolean secret);
    }

    private final TuiMain owner;
    private volatile Status cached;
    private volatile boolean cachedSet;
    private volatile long cachedAt;

    TuiSetup(TuiMain owner) {
        this.owner = owner;
    }

    /**
     * 启动自检：先探测一次网关，再明确告诉用户"缺什么"或"已就绪"。
     *
     * <p>只在启动时做一次（最多等 6s），后续提示符走 20s 缓存；不能在每个提示符
     * 都联网探测。网关可达即视为可对话；完整 fast/deep completion 验证仍是 /setup
     * 的可选步骤，不再把“未验证”误报成“未就绪”。
     */
    void printHint(Terminal t) {
        t.writer().println("模型自检中…（首次探测网关，最多 6 秒）");
        t.writer().flush();
        Status s = status(true);
        if (s == null) {
            t.writer().println("模型自检未完成（读取 setup/status 失败）—— 可输入 /setup 检查");
            t.writer().flush();
            return;
        }
        if (!s.available()) return;
        if (!s.configured()) {
            t.writer().println("模型未就绪：缺少 API Key（网关 " + textOr(s.baseUrl(), "未配置")
                + "，模型 " + textOr(s.fastModel(), "?") + "/" + textOr(s.deepModel(), "?")
                + "）—— 输入 /setup 完成配置（Web: " + owner.base() + "/setup）");
        } else if (s.missingConfig()) {
            t.writer().println("模型未就绪：配置不完整（请检查 baseUrl / fastModel / deepModel）"
                + "—— 输入 /setup 检查");
        } else if (s.ready()) {
            t.writer().println("模型就绪：" + sourceLabel(s.keySource()) + " · " + s.baseUrl()
                + " · " + s.fastModel() + "/" + s.deepModel()
                + "（" + s.healthLabel() + ("none".equals(s.attention())
                    ? "，已完整验证" : "，未做完整验证") + "）");
        } else {
            t.writer().println("模型未就绪：" + s.healthLabel()
                + (s.healthDetail() == null || s.healthDetail().isBlank()
                    ? "" : "（" + s.healthDetail() + "）")
                + " —— 输入 /setup 检查");
        }
        t.writer().flush();
    }

    /**
     * 交互式 /setup。测试可传 fake Prompter 与 null Terminal 输出。
     */
    void run(Terminal t, Prompter prompter) {
        Status before = status(true);
        if (before == null) {
            println(t, "✗ 读取 setup 状态失败（后端未启动或接口不可用）");
            return;
        }
        if (!before.available()) {
            println(t, "当前版本/企业版不提供首启向导，请由管理员配置模型");
            return;
        }

        println(t, "== 模型设置 ==");
        println(t, "当前：" + (before.configured()
            ? "已配置（" + sourceLabel(before.keySource()) + "）"
            : "未配置") + " · " + before.baseUrl());
        String base = prompt(prompter, "网关 [" + before.baseUrl() + "]: ", false);
        if (base == null) return;
        if (base.isBlank()) base = before.baseUrl();
        String fast = prompt(prompter, "快速模型 [" + before.fastModel() + "]: ", false);
        if (fast == null) return;
        if (fast.isBlank()) fast = before.fastModel();
        String deep = prompt(prompter, "深度模型 [" + before.deepModel() + "]: ", false);
        if (deep == null) return;
        if (deep.isBlank()) deep = before.deepModel();
        String key = prompt(prompter, "API Key（留空=保留当前 key）: ", true);
        if (key == null) return;

        String body = testBody(base, fast, deep, key);
        var result = owner.sendJson("POST", "/api/setup/llm/test", body, TEST_TIMEOUT);
        if (result.status() == 404) {
            println(t, "当前版本/企业版不提供连接测试");
            return;
        }
        if (!result.ok()) {
            println(t, "✗ 测试失败：" + errorMessage(result));
            return;
        }
        boolean ok = bool(json(result.body()), "ok");
        printChecks(t, result.body());
        if (!ok) {
            println(t, "测试未完全通过，未保存。修正上面的原因后重试。");
            return;
        }

        String saveBody = saveBody(base, fast, deep, key);
        var saved = owner.sendJson("PUT", "/api/settings/keys", saveBody,
            Duration.ofSeconds(15));
        if (!saved.ok()) {
            println(t, "✗ 保存失败：" + errorMessage(saved));
            return;
        }
        println(t, "✓ 已保存到当前账户，立即生效");
        invalidateCache();
        Status after = status(true);
        if (after != null) {
            println(t, "数据回填：" + after.percent() + "%"
                + (after.currentWindow() == null ? "" : " · " + after.currentWindow()));
        }
        println(t, "现在可以直接输入问题对话；数据不足时我会说明缺什么。");
    }

    /** `/data-backfill [start|stop]`：不进 Web 也能补数据/暂停。 */
    void dataBackfill(Terminal t, String args) {
        String sub = args == null ? "" : args.trim().toLowerCase(Locale.ROOT);
        if ("start".equals(sub)) {
            var r = owner.sendJson("POST",
                "/api/data/backfill?phases=kline_daily,periods,adjfactor",
                "{}", Duration.ofSeconds(20));
            if (!r.ok()) {
                println(t, "✗ 启动回填失败：" + errorMessage(r));
                return;
            }
            println(t, "✓ 已请求启动回填");
        } else if ("stop".equals(sub)) {
            var r = owner.sendJson("DELETE", "/api/data/backfill", null,
                Duration.ofSeconds(10));
            if (!r.ok()) {
                println(t, "✗ 暂停回填失败：" + errorMessage(r));
                return;
            }
            println(t, "✓ 已请求暂停回填");
        }

        var r = owner.getWithStatus("/api/data/backfill/progress", STATUS_TIMEOUT);
        if (!r.ok()) {
            println(t, "✗ 读取回填进度失败：" + errorMessage(r));
            return;
        }
        var p = json(r.body());
        String status = str(p, "status");
        int percent = integer(p, "percent");
        String current = null;
        var windows = p == null ? null : p.getArray("windows");
        if (windows != null) {
            for (int i = 0; i < windows.size(); i++) {
                var w = windows.getObject(i);
                if (w == null) continue;
                String ws = w.getString("status");
                if ("running".equals(ws) || (!"done".equals(ws) && current == null)) {
                    current = w.getString("start") + " → " + w.getString("end");
                    if ("running".equals(ws)) break;
                }
            }
        }
        println(t, "回填：" + statusLabel(status) + " · " + percent + "%"
            + (current == null ? "" : " · " + current));
        println(t, "窗口详情在 Web /data；回填期间可以继续对话。");
    }

    Status status(boolean probe) {
        if (!probe) {
            var c = cached;
            if (cachedSet && System.nanoTime() - cachedAt < CACHE_NANOS) return c;
        }
        String path = probe ? "/api/setup/status?probe=1" : "/api/setup/status";
        var r = owner.getWithStatus(path, STATUS_TIMEOUT);
        Status s;
        if (r.status() == 404) {
            s = Status.unavailable();
        } else if (!r.ok()) {
            cached = null;
            cachedSet = true;
            cachedAt = System.nanoTime();
            return null;
        } else {
            var j = json(r.body());
            if (j == null) {
                cached = null;
                cachedSet = true;
                cachedAt = System.nanoTime();
                return null;
            }
            var llm = j.getObject("llm");
            var health = llm == null ? null : llm.getObject("health");
            var data = j.getObject("data");
            var backfill = data == null ? null : data.getObject("backfill");
            s = new Status(
                Boolean.TRUE.equals(j.getBoolean("available")),
                llm != null && Boolean.TRUE.equals(llm.getBoolean("configured")),
                llm == null ? "missing" : nz(llm.getString("keySource"), "missing"),
                llm == null ? "" : nz(llm.getString("baseUrl"), ""),
                llm == null ? "" : nz(llm.getString("fastModel"), ""),
                llm == null ? "" : nz(llm.getString("deepModel"), ""),
                llm == null ? "none" : nz(llm.getString("attention"), "none"),
                health == null ? "UNKNOWN" : nz(health.getString("status"), "UNKNOWN"),
                health == null ? "" : nz(health.getString("detail"), ""),
                Boolean.TRUE.equals(j.getBoolean("setupRequired")),
                backfill == null ? 0 : integer(backfill, "percent"),
                backfill == null ? null : backfill.getString("currentWindow"));
        }
        cached = s;
        cachedSet = true;
        cachedAt = System.nanoTime();
        return s;
    }

    void invalidateCache() {
        cached = null;
        cachedSet = false;
    }

    private static String textOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private String prompt(Prompter prompter, String label, boolean secret) {
        if (prompter == null) return null;
        try {
            return prompter.read(label, secret);
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }

    private static String testBody(String base, String fast, String deep, String key) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"baseUrl\":\"").append(TuiMain.esc(base)).append("\",");
        sb.append("\"fastModel\":\"").append(TuiMain.esc(fast)).append("\",");
        sb.append("\"deepModel\":\"").append(TuiMain.esc(deep)).append("\"");
        if (key != null && !key.isBlank()) {
            sb.append(",\"apiKey\":\"").append(TuiMain.esc(key)).append("\"");
        }
        return sb.append('}').toString();
    }

    private static String saveBody(String base, String fast, String deep, String key) {
        StringBuilder sb = new StringBuilder("{\"scope\":\"account\",\"values\":{");
        sb.append("\"LLM_BASE_URL\":\"").append(TuiMain.esc(base)).append("\",");
        sb.append("\"LLM_FAST_MODEL\":\"").append(TuiMain.esc(fast)).append("\",");
        sb.append("\"LLM_DEEP_MODEL\":\"").append(TuiMain.esc(deep)).append("\"");
        if (key != null && !key.isBlank()) {
            sb.append(",\"LLM_API_KEY\":\"").append(TuiMain.esc(key)).append("\"");
        }
        // 向导没有备用网关字段；清掉旧账户 backup，避免新 key 被发到无关网关。
        return sb.append("},\"clear\":[\"LLM_BACKUP_URL\"]}").toString();
    }

    private static void printChecks(Terminal t, String body) {
        var j = json(body);
        var checks = j == null ? null : j.getArray("checks");
        if (checks == null) return;
        for (int i = 0; i < checks.size(); i++) {
            var c = checks.getObject(i);
            if (c == null) continue;
            boolean ok = Boolean.TRUE.equals(c.getBoolean("ok"));
            println(t, (ok ? "  ✓ " : "  ✗ ")
                + ("fast".equals(c.getString("tier")) ? "快速" : "深度")
                + " " + nz(c.getString("model"), "")
                + (ok ? " 可用" : " " + nz(c.getString("message"), "失败")));
        }
    }

    private static String errorMessage(TuiHttp.Result r) {
        if (r.status() < 0) return r.body() == null ? "网络错误" : r.body();
        var j = json(r.body());
        String msg = j == null ? null : j.getString("error");
        if (msg == null && j != null) msg = j.getString("message");
        return "HTTP " + r.status() + (msg == null ? "" : " · " + msg);
    }

    private static String sourceLabel(String source) {
        return switch (source) {
            case "account" -> "当前账户";
            case "global" -> "全局配置";
            default -> "未配置";
        };
    }

    private static String attentionLabel(String attention) {
        return switch (attention) {
            case "invalid_key" -> "Key 无效";
            case "insufficient_balance" -> "余额不足";
            case "rate_limited" -> "被限流";
            case "unreachable" -> "网关不可达";
            case "unverified" -> "尚未验证";
            default -> "正常";
        };
    }

    private static String statusLabel(String status) {
        return switch (status == null ? "idle" : status) {
            case "running" -> "运行中";
            case "paused" -> "已暂停";
            case "completed" -> "已完成";
            case "failed" -> "失败";
            case "cancelled" -> "已停止";
            default -> "未开始";
        };
    }

    private static JsonObject json(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return JsonUtils.parseObject(body);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(JsonObject o, String key) {
        return o == null ? null : o.getString(key);
    }

    private static int integer(JsonObject o, String key) {
        Integer v = o == null ? null : o.getInt(key);
        return v == null ? 0 : v;
    }

    private static boolean bool(JsonObject o, String key) {
        return o != null && Boolean.TRUE.equals(o.getBoolean(key));
    }

    private static String nz(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }

    private static void println(Terminal t, String line) {
        if (t == null) return;
        t.writer().println(line);
        t.writer().flush();
    }
}
