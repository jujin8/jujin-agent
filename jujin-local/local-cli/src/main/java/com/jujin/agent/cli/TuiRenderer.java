package com.jujin.agent.cli;

import java.util.Locale;
import java.util.Map;

/**
 * **事件 → 屏幕行**（纯函数，可单测）。
 *
 * <h2>字段名以真实协议为准</h2>
 * 第一版按"想当然"的字段写（`name` / `text` / `toolCount`），实际协议是
 * `tool` / **`model_delta{text}`** / `toolCalls` —— 结果工具名显示成 `?`、正文一行都没有。
 * 现在每个 case 都对着 `EventProtocol.dataOf` 与真实 SSE 抓包核对过。
 *
 * <h2>一条行 = 一个动作</h2>
 * 正文是**逐 token 流式**（`model_delta`），所以行分两种：{@code INLINE}（不换行、直接续写）
 * 与 {@code LINE}（换行输出）。渲染器只负责判定，换行由宿主决定。
 */
public final class TuiRenderer {

    private TuiRenderer() {}

    /** 一行：{@code inline=true} 表示"接着上一条写，不换行"。 */
    public record Line(String text, boolean inline) {}

    public record Rendered(java.util.List<Line> lines) {
        public java.util.List<String> texts() {
            return lines.stream().map(Line::text).toList();
        }
    }

    private static Rendered line(String s) { return new Rendered(java.util.List.of(new Line(s, false))); }
    private static Rendered inline(String s) { return new Rendered(java.util.List.of(new Line(s, true))); }
    private static final Rendered NOTHING = new Rendered(java.util.List.of());

    public static Rendered render(SessionEventClient.Frame f) {
        if (f == null || f.type() == null) return NOTHING;
        var data = f.data();
        switch (f.type()) {
            case "turn_state" -> { return NOTHING; }        // 内部状态机，不占屏
            case "turn_started" -> {
                // 只有第 1 轮值得提示"思考中"；后续轮是工具循环，打出来只是刷屏
                long turn = num(data, "turn");
                return turn <= 1 ? line("⏺ 思考中…") : NOTHING;
            }
            case "model_delta" -> {
                String t = str(data, "text");
                return t == null || t.isEmpty() ? NOTHING : inline(t);   // 流式续写
            }
            case "model_responded" -> { return NOTHING; }   // 只要元信息，正文在 delta 里
            case "answer_retracted" -> {
                return line("…（系统校验：上一段回答缺少本轮工具证据，正在重写）");
            }
            case "tool_started" -> {
                String tool = strOr(data, "tool", "?");
                return line("⚙ " + tool);
            }
            case "tool_finished" -> {
                boolean ok = !Boolean.FALSE.equals(data == null ? null : data.get("ok"));
                String tool = strOr(data, "tool", "");
                long ms = num(data, "elapsedMs");
                if (ok) {
                    return line("   ✓" + (tool.isBlank() ? "" : " " + tool)
                        + (ms > 0 ? String.format(Locale.ROOT, " %.1fs", ms / 1000.0) : ""));
                }
                return line("   ✗ " + (tool.isBlank() ? "" : tool + " ")
                    + "失败：" + oneLine(strOr(data, "error", "未知原因")));
            }
            case "finished", "turn_finished" -> {
                int tools = (int) num(data, "toolCalls");
                int turns = (int) num(data, "turns");
                int fails = (int) num(data, "toolFailures");
                String reason = strOr(data, "reason", "");
                var sb = new StringBuilder("─ 本轮");
                if (turns > 0) sb.append(' ').append(turns).append(" 轮");
                if (tools > 0) sb.append(" · ").append(tools).append(" 次工具");
                if (fails > 0) sb.append(" · 失败 ").append(fails);
                // 只有异常结束才显示原因：STOP / MODEL_DONE 都是正常收尾，占屏反而像出错
                boolean normal = reason.isBlank() || "STOP".equals(reason) || "MODEL_DONE".equals(reason);
                if (!normal) sb.append(" · ").append(reason);
                return line(sb.toString());
            }
            case "steer_applied" -> { return line("↩ 已补充到本轮（模型下一次思考时生效）"); }
            case "approval_expired" -> {
                if (data.get("approvalId") != null) return line("⚠ 审批已过期，请重新发起");
                long sec = num(data, "ageSeconds");
                return line("⚠ 上一轮的待确认已经等了 " + (sec / 60) + " 分钟 —— "
                    + "价格/数据可能已变化，需要就重新发起");
            }
            case "turn_stalled" -> {
                long sec = num(data, "idleSeconds");
                return line("⚠ 已经 " + sec + " 秒没有任何进展（可能卡住）—— Ctrl+C 可中止这一轮");
            }
            case "approval_requested" -> {
                Object raw = data.get("calls");
                var names = new java.util.ArrayList<String>();
                if (raw instanceof java.util.List<?> list) {
                    for (Object o : list) {
                        if (o instanceof java.util.Map<?, ?> m) {
                            Object tool = m.get("tool");
                            Object decision = m.get("decision");
                            if ("ASK".equalsIgnoreCase(String.valueOf(decision)) && tool != null) {
                                names.add(String.valueOf(tool));
                            }
                        }
                    }
                }
                String id = strOr(data, "approvalId", "");
                return line("🔐 待审批" + (id.isBlank() ? "" : "（" + id + "）")
                    + "：" + (names.isEmpty() ? "工具" : String.join("、", names))
                    + " —— 请确认后再继续");
            }
            case "approval_decided" -> { return line("审批已记录"); }
            case "approval_resumed" -> { return line("审批完成，继续执行"); }
            case "question_requested" -> {
                String text = strOr(data, "text", "");
                String id = strOr(data, "questionId", "");
                return line("❓ 待答问题" + (id.isBlank() ? "" : "（" + id + "）")
                    + "：" + oneLine(text));
            }
            case "question_answered" -> {
                return line("✓ 问题已回答：" + oneLine(strOr(data, "answer", "")));
            }
            case "question_withdrawn" -> { return line("问题已撤回"); }
            case "message_rewind" -> {
                String turn = strOr(data, "throughTurnId", "");
                long hidden = num(data, "hiddenTurns");
                return line("↩ 已回退到 " + (turn.isBlank() ? "目标轮" : turn)
                    + (hidden > 0 ? "（隐藏 " + hidden + " 轮）" : "")
                    + "；只截断对话上下文，工具副作用不回滚");
            }
            case "watch_event" -> {
                String kind = switch (strOr(data, "kind", "")) {
                    case "PRICE" -> "价格";
                    case "ANNOUNCEMENT" -> "公告";
                    case "EARNINGS" -> "财报";
                    case "FUND_FLOW" -> "资金流";
                    default -> "盯盘";
                };
                String code = strOr(data, "code", "");
                String name = strOr(data, "name", "");
                String label = code.isBlank() ? name
                    : (name.isBlank() ? code : code + " " + name);
                return line("👁 " + kind + (label.isBlank() ? "" : " " + label)
                    + "：" + oneLine(strOr(data, "summary", "")));
            }
            case "watch_review" -> {
                boolean ok = !Boolean.FALSE.equals(data == null ? null : data.get("ok"));
                String text = strOr(data, "text", "");
                String error = strOr(data, "error", "");
                if (ok) {
                    return line("✓ 盯盘复核" + (text.isBlank() ? "" : "：" + oneLine(text)));
                }
                return line("✗ 盯盘复核失败：" + oneLine(error.isBlank() ? "未知原因" : error));
            }
            case "diagnosis_node" -> {
                String node = strOr(data, "node", "");
                String label = strOr(data, "label", node.isBlank() ? "诊断节点" : node);
                String status = strOr(data, "status", "");
                long progress = num(data, "progress");
                String icon = switch (status) {
                    case "start" -> "▶";
                    case "done" -> "✓";
                    case "failed" -> "✗";
                    case "skipped" -> "−";
                    default -> "·";
                };
                var sb = new StringBuilder("  ").append(icon).append(' ')
                    .append(oneLine(label));
                String code = strOr(data, "code", "");
                if (!code.isBlank()) sb.append(" [").append(code).append(']');
                if (progress > 0) sb.append(" · ").append(progress).append('%');
                return line(sb.toString());
            }
            case "turn_bill" -> {
                var billing = map(data, "billing");
                var usage = map(data, "usage");
                String amount = value(billing, "amount");
                String currency = value(billing, "currency");
                String version = value(billing, "priceVersion");
                long in = numAny(usage, "inputTokens");
                long out = numAny(usage, "outputTokens");
                long cache = numAny(usage, "cacheReadTokens")
                    + numAny(usage, "cacheCreationTokens");
                var sb = new StringBuilder("💳 本轮账单 ");
                if (!amount.isBlank()) sb.append(amount);
                if (!currency.isBlank()) sb.append(' ').append(currency);
                if (in > 0 || out > 0) sb.append(" · ").append(in).append(" in / ")
                    .append(out).append(" out");
                if (cache > 0) sb.append(" · 缓存 ").append(cache);
                if (!version.isBlank()) sb.append(" · ").append(version);
                return line(sb.toString());
            }
            case "context_digest" -> {
                boolean degraded = Boolean.TRUE.equals(data.get("degraded"));
                long covers = num(data, "coversUpTo");
                long dropped = num(data, "droppedChars");
                String text = strOr(data, "text", "");
                var sb = new StringBuilder("⤓ 跨轮摘要")
                    .append(degraded ? "失败，保留旧摘要" : "已更新");
                if (covers > 0) sb.append(" · 覆盖到 seq ").append(covers);
                if (dropped > 0) sb.append(" · 丢弃 ").append(dropped).append(" 字符");
                if (!text.isBlank()) sb.append(" · 摘要 ").append(text.length()).append(" 字符");
                return line(sb.toString());
            }
            case "tool_freshness_alert" -> {
                long count = num(data, "count");
                long realtime = num(data, "realtime");
                var entries = list(data, "entries");
                var first = entries.isEmpty() ? "" : value(mapOf(entries.get(0)), "tool");
                return line("⚠ 工具证据过期 " + count + " 条"
                    + (realtime > 0 ? "（实时 " + realtime + "）" : "")
                    + (first.isBlank() ? "" : " · " + oneLine(first))
                    + " —— 需要刷新");
            }
            case "grounding_warn" -> {
                long checked = num(data, "checked");
                var numbers = list(data, "numbers");
                return line("⚠ 数字接地：检查 " + checked + " 个，"
                    + numbers.size() + " 个未找到工具出处"
                    + (numbers.isEmpty() ? "" : "（" + joinHead(numbers, 3) + "）")
                    + "；回答已附脚注");
            }
            case "action_warn" -> {
                var issues = list(data, "issues");
                return line("⚠ 动作接地：" + issues.size() + " 个声明找不到本轮工具记录"
                    + (issues.isEmpty() ? "" : "（" + oneLine(joinHead(issues, 2)) + "）")
                    + "；回答已附脚注");
            }
            case "run_status", "get_task_status" -> {
                String id = strOr(data, "runId", strOr(data, "id", "?"));
                String status = strOr(data, "status", "");
                long progress = num(data, "progress");
                String summary = strOr(data, "summary", "");
                var sb = new StringBuilder("◷ run ").append(id);
                if (!status.isBlank()) sb.append(" · ").append(status);
                if (progress > 0) sb.append(" · ").append(progress).append('%');
                if (!summary.isBlank()) sb.append("：").append(oneLine(summary));
                return line(sb.toString());
            }
            case "run_result", "get_task_result" -> {
                String id = strOr(data, "runId", strOr(data, "id", "?"));
                long offset = num(data, "offset");
                long next = num(data, "nextOffset");
                long chars = num(data, "totalChars");
                String text = str(data, "text");
                if (chars <= 0 && text != null) chars = text.length();
                var sb = new StringBuilder("📄 run ").append(id).append(" 结果");
                if (chars > 0) sb.append("：").append(chars).append(" 字符");
                if (offset > 0) sb.append(" · offset ").append(offset);
                if (next > 0) sb.append(" · 下一页 offset ").append(next);
                return line(sb.toString());
            }
            case "context_rebuild" -> {
                String state = strOr(data, "state", "");
                long attempt = num(data, "attempt");
                long handoff = num(data, "handoffChars");
                return switch (state) {
                    case "required" -> line("⤴ 上下文压缩后仍超预算；下一次发送会做有界重建");
                    case "rebuilding" -> line("↻ 正在重建上下文（第 " + attempt + " 次"
                        + (handoff > 0 ? "，交接 " + handoff + " 字符" : "") + "）");
                    case "completed" -> line("✓ 上下文已重建，旧工具原文未重放");
                    case "failed" -> line("⚠ 上下文重建失败"
                        + (Boolean.TRUE.equals(data.get("exhausted"))
                            ? "，自动重建已停止，请开新会话" : "（下一次发送再试）"));
                    default -> NOTHING;
                };
            }
            case "context_compressed" -> {
                long before = num(data, "before");
                long after = num(data, "after");
                long tools = num(data, "foldedTools");
                long dropped = num(data, "compressedTurns");
                var sb = new StringBuilder("⤓ 上下文压缩：").append(before / 1000).append("k → ")
                    .append(after / 1000).append("k 字符");
                if (tools > 0) sb.append("（折叠 ").append(tools).append(" 条工具结果");
                if (dropped > 0) sb.append(tools > 0 ? "、" : "（").append("压缩 ").append(dropped).append(" 组");
                if (tools > 0 || dropped > 0) sb.append("）");
                return line(sb.toString());
            }
            case "steer_queued" -> {
                long pos = num(data, "position");
                boolean interrupted = "RUN_INTERRUPTED".equals(strOr(data, "reason", ""));
                return line(interrupted
                    ? "⏸ 已停止，这条转入排队（第 " + pos + " 位）—— 发 /continue 才会跑"
                    : "📥 本轮已结束，这条转入排队（第 " + pos + " 位）");
            }
            case "steer_dropped" -> { return line("⚠ 补充没送达（排队已满）—— 请重新发送"); }
            case "resync" -> {
                // 补齐 0 条 = 没有真的丢失，不必占屏（每次新订阅都可能来一帧）
                long n = num(data, "count");
                return n > 0 ? line("⟳ 连接重建，已补齐 " + n + " 条事件") : NOTHING;
            }
            case "message" -> {
                if ("user".equals(str(data, "role"))) return NOTHING;    // 本轮刚打过
                String t = str(data, "text");
                return t == null || t.isBlank() ? NOTHING : line("\n▸ " + t.strip());
            }
            default -> { return NOTHING; }   // 未知类型不打印：宁可少显示，不要刷屏
        }
    }

    private static java.util.Map<?, ?> map(Map<String, Object> d, String k) {
        Object v = d == null ? null : d.get(k);
        return v instanceof java.util.Map<?, ?> m ? m : null;
    }

    private static java.util.Map<?, ?> mapOf(Object o) {
        return o instanceof java.util.Map<?, ?> m ? m : null;
    }

    private static java.util.List<?> list(Map<String, Object> d, String k) {
        Object v = d == null ? null : d.get(k);
        return v instanceof java.util.List<?> l ? l : java.util.List.of();
    }

    private static String value(java.util.Map<?, ?> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v == null ? "" : String.valueOf(v);
    }

    private static long numAny(java.util.Map<?, ?> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? 0 : Long.parseLong(String.valueOf(v)); }
        catch (RuntimeException e) { return 0; }
    }

    private static String joinHead(java.util.List<?> items, int max) {
        var out = new java.util.ArrayList<String>();
        for (int i = 0; i < Math.min(max, items.size()); i++) {
            Object v = items.get(i);
            String s = v instanceof java.util.Map<?, ?> m
                ? value(m, "tool") : String.valueOf(v);
            if (s.isBlank() && v instanceof java.util.Map<?, ?> m) s = value(m, "id");
            if (!s.isBlank()) out.add(s);
        }
        return String.join("、", out);
    }

    private static String oneLine(String s) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= 60 ? t : t.substring(0, 60) + "…";
    }

    private static String str(Map<String, Object> d, String k) {
        Object v = d == null ? null : d.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static String strOr(Map<String, Object> d, String k, String def) {
        String v = str(d, k);
        return v == null || v.isBlank() ? def : v;
    }

    private static long num(Map<String, Object> d, String k) {
        Object v = d == null ? null : d.get(k);
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? 0 : (long) Double.parseDouble(String.valueOf(v)); }
        catch (RuntimeException e) { return 0; }
    }
}
