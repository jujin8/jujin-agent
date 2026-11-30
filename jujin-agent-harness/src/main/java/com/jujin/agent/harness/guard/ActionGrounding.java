package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolRun;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * **动作 / 工具结果接地** —— 回答里声称"已经做过"的事，本轮工具有没有对应记录？
 *
 * <h2>为什么需要</h2>
 * 真实会话里抓到过两类：一类声称「已写入 id m-xxx」「写入失败（工具内部错误）」
 * 「清掉两条冲突记忆」，而那一轮**没有任何工具调用**；另一类没调工具却写
 * 「工具返回原文：未知的股票代码 / 抓取被拒绝 / 没有这个任务」——
 * 用户会据此相信数据变了或查询做过了，实际什么都没发生。
 *
 * <p>{@link NumberGrounding} 只校验数字，管不到这类"动作/结果声明"。这里做四件很窄的事：
 * <ol>
 *   <li><b>记忆 ID</b>：正文里的 {@code m-xxxxxxxx} 必须在本轮工具结果里出现过；</li>
 *   <li><b>工具失败声明</b>：说"工具失败/内部错误"时，本轮必须真的有失败的工具调用；</li>
 *   <li><b>删除记忆声明</b>：说"清掉/删除…记忆"时，本轮必须有成功的 {@code memory_forget}；</li>
 *   <li><b>非动作结果声明</b>：复述"未知的股票代码/抓取被拒绝/没有命中结果/没有这个任务"等
 *       工具式措辞时，本轮必须有对应工具结果文本（"工具返回原文"框架本身也算一种声明）。</li>
 * </ol>
 *
 * <h2>刻意不做的</h2>
 * <ul>
 *   <li><b>不把单独的"已记住"判假</b>：回合末 {@code MemoryExtractor} 可能真的写了，
 *       只是模型没看到 id；只有它声称了具体 id 才校验 id。</li>
 *   <li><b>不重试、不改写</b>：只加脚注 + {@code action_warn} 事件，和数字接地同一套原则。</li>
 *   <li><b>不校验开放式结论</b>：只认工具真实会说的措辞（"未知的股票代码"等），
 *       普通解释、条件句、拒绝转述不碰 —— 误报一次，用户就不信这条提示了。</li>
 * </ul>
 */
public final class ActionGrounding {

    /** 记忆 id：{@code m-} + 8 位十六进制（AgentMemoryStore 的生成规则）。 */
    private static final Pattern MEMORY_ID =
        Pattern.compile("\\bm-[0-9a-f]{8}\\b", Pattern.CASE_INSENSITIVE);

    /** "工具失败 / 写入错误 / 操作异常" —— 对工具结果的声明。 */
    private static final Pattern TOOL_FAILURE_CLAIM = Pattern.compile(
        "(工具|调用|操作|写入|保存|删除|创建|更新|修改|设置|取消).{0,6}(失败|错误|异常)|工具内部错误");

    /** "清掉/删除…记忆" —— 只有 memory_forget 能做。 */
    private static final Pattern FORGET_CLAIM = Pattern.compile(
        "(清掉|删掉|已删除|删除了|已移除|移除了).{0,8}记忆|memory_forget",
        Pattern.CASE_INSENSITIVE);

    /** 工具结果里的失败迹象（用于判断"失败声明"有没有证据、动作是否成功）。 */
    private static final Pattern FAILURE_EVIDENCE = Pattern.compile(
        "失败|错误|异常|没有找到|未找到|无法|没有写入|拒绝|不允许");

    /**
     * 模型声称"这是工具返回的原文"。真实会话里它没调工具也这样写，
     * 后面通常跟一段伪造的工具输出（代码块）。
     */
    private static final Pattern TOOL_RESULT_FRAMING = Pattern.compile(
        "(工具|调用|接口|函数)\\s*(调用)?\\s*(返回|输出|结果|提示|报错)"
            + "[^\\n:：]{0,10}[:：]"
            + "|(?i)(tool|function|api)\\s*(?:returned|output|result|response)\\s*[:：]"
            + "|(?i)(alat|tool|fungsi)\\s*(?:mengembalikan|output|hasil|respons)\\s*[:：]"
            + "|(?i)hasil\\s+(?:dari\\s+)?(?:tool|alat|fungsi)\\s*[:：]");

    /** 声明式规则清单的标签（测试/文档用）；规则本体在 {@link ActionRules}。 */
    static List<String> resultClaimLabels() {
        return ActionRules.RESULT_CLAIMS.stream().map(ActionRules.ResultClaim::label).toList();
    }

    /** 用于比对的结果文本（工具名 + 原文 + 执行状态）。 */
    private record ToolEvidence(String toolName, String text, ToolStatus status) { }

    /**
     * 校验结果。
     *
     * @param issues 发现的问题（每条一句人话）
     * @param note   给用户看的脚注（没有问题时空串）
     */
    public record Result(List<String> issues, String note) {

        public Result {
            issues = issues == null ? List.of() : List.copyOf(issues);
            note = note == null ? "" : note;
        }

        public boolean worthTelling() {
            return !issues.isEmpty();
        }

        public static Result clean() {
            return new Result(List.of(), "");
        }
    }

    private ActionGrounding() { }

    /**
     * 已迁结构化状态的工具 —— 这些工具的成功/失败**只看 status**，不再猜文本。
     *
     * <p>文本兜底是迁移期的桥：`memory_write` 的"已在，没有写入"是幂等成功，
     * `add_to_watchlist` 的"已在自选"也是成功；拿"没有/未"当失败会误伤。
     * 反过来，某些工具成功文案里带"失败"二字（如报告标题），也不能据此判失败。
     */
    private static final Set<String> STRUCTURED_TOOLS = Set.of(
        // Phase 2a：副作用
        "memory_write", "memory_forget", "memory_read", "add_to_watchlist", "remove_from_watchlist",
        "setup_profile", "schedule_create", "schedule_cancel", "save_report",
        // Phase 2b：批量
        "refresh_data", "holding_review", "recompute_factors",
        // Phase 2c：只读/搜索
        "get_quote", "web_search", "web_fetch", "doc_search", "read_document",
        "get_daily_briefing", "data_sources",
        // Phase 2d：深度诊断（覆盖不足 / 降级也走 status）
        "deep_diagnosis",
        // P0 新增数据/组合/预警/回测工具：显式 status（空结果 OK、语义失败 FAILED）
        "get_price_history", "get_fundamentals", "list_holdings", "record_trade",
        "list_alerts", "create_price_alert", "cancel_price_alert",
        // P1 新增：大盘/板块/报告读取/数据校验/定时暂停恢复
        "get_market_overview", "read_report",
        "data_quality_check", "schedule_set_enabled",
        "stock_event_research", "sector_event_research", "data_status", "aigu_signal_study",
        // P2 新增：批量自选报价/交易日历/模型健康
        "get_quotes", "get_market_status", "get_model_health",
        // 长任务生命周期：取消是写操作；状态/结果仍走文本 claim（兼容历史台账）
        "cancel_task");

    /**
     * 校验一段最终回答。
     *
     * <p>每个 {@link ToolRun} 带结构化 status：已迁工具直接信 status；
     * 未迁工具仍用工具结果文本做兜底（成功/失败迹象），避免迁移期漏判。
     *
     * @param answer     最终正文（可空）
     * @param transcript 本轮完整消息（含 user/assistant/tool）
     * @param toolRuns   本轮逐次工具调用记录（来自 {@code Outcome.toolRuns()}）
     */
    public static Result check(String answer, List<AgentMessage> transcript, List<ToolRun> toolRuns) {
        return analyze(answer, transcript, toolRuns);
    }

    private static Result analyze(String answer, List<AgentMessage> transcript,
                                  List<ToolRun> toolRuns) {
        if (answer == null || answer.isBlank()) return Result.clean();
        String textAnswer = sanitize(answer);

        Set<String> knownIds = new LinkedHashSet<>();
        Set<String> successfulTools = new LinkedHashSet<>();
        Map<String, String> toolTexts = new HashMap<>();
        boolean failureEvidence = false;
        boolean forgetSucceeded = false;

        // 本轮调用 id：outcome.transcript() 前面挂着整段会话历史，
        // 结果/ID 证据只能认这些 id，不能让上一轮的工具结果给本轮声明背书。
        Set<String> currentCallIds = new HashSet<>();
        if (toolRuns != null) {
            for (var run : toolRuns) {
                if (run != null && run.toolCallId() != null) currentCallIds.add(run.toolCallId());
            }
        }

        if (transcript != null) {
            for (var m : transcript) {
                if (m == null || m.role() != AgentMessage.Role.TOOL) continue;
                String text = m.text() == null ? "" : m.text();
                if (m.toolCallId() != null) toolTexts.put(m.toolCallId(), text);
                if (m.toolCallId() == null || !currentCallIds.contains(m.toolCallId())) continue;
                Matcher id = MEMORY_ID.matcher(text);
                while (id.find()) knownIds.add(id.group().toLowerCase(Locale.ROOT));
            }
        }

        boolean structuredMode = toolRuns != null && !toolRuns.isEmpty();
        if (structuredMode) {
            for (var run : toolRuns) {
                if (run == null || run.toolName() == null) continue;
                boolean structured = STRUCTURED_TOOLS.contains(run.toolName());

                if (structured) {
                    // 已迁工具：**只信 status**，不再从结果文本猜"没有/未/失败"
                    if (run.status() == ToolStatus.FAILED) failureEvidence = true;
                    // PARTIAL 里有失败子操作：可以支持"部分失败"，但不能算整体成功
                    if (run.status() == ToolStatus.PARTIAL && run.failed() > 0) failureEvidence = true;
                    if (run.status() == ToolStatus.OK) successfulTools.add(run.toolName());
                    if ("memory_forget".equals(run.toolName())
                        && run.status() == ToolStatus.OK) {
                        forgetSucceeded = true;
                    }
                    continue;
                }

                // 未迁工具：迁移期的文本兜底，迁一个删一个
                String text = run.toolCallId() == null ? "" : toolTexts.getOrDefault(run.toolCallId(), "");
                boolean failedText = FAILURE_EVIDENCE.matcher(text).find();
                if (run.status() == ToolStatus.FAILED || failedText) failureEvidence = true;
                if (run.status() == ToolStatus.OK && !failedText) successfulTools.add(run.toolName());
                if ("memory_forget".equals(run.toolName())
                    && run.status() == ToolStatus.OK && !failedText) {
                    forgetSucceeded = true;
                }
            }
        }

        var toolEvidence = new ArrayList<ToolEvidence>();
        if (structuredMode) {
            for (var run : toolRuns) {
                if (run == null || run.toolName() == null) continue;
                // 审批/被拒没有"工具结果"，不能拿来给"工具返回原文"当证据
                if (run.status() == ToolStatus.NEEDS_APPROVAL || run.status() == ToolStatus.DENIED) {
                    continue;
                }
                String text = run.toolCallId() == null ? "" : toolTexts.getOrDefault(run.toolCallId(), "");
                // 空结果是没拿到正文，不是"工具返回了原文"
                if (text.isBlank()) continue;
                toolEvidence.add(new ToolEvidence(run.toolName(), text, run.status()));
            }
        }

        var issues = new ArrayList<String>();

        for (String raw : memoryIds(textAnswer)) {
            if (!knownIds.contains(raw.toLowerCase(Locale.ROOT))) {
                issues.add("记忆 id `" + raw + "` 不在本轮工具结果里");
            }
        }

        if (TOOL_FAILURE_CLAIM.matcher(textAnswer).find() && !failureEvidence) {
            issues.add("声称工具失败，但本轮没有失败的工具调用记录");
        }

        if (FORGET_CLAIM.matcher(textAnswer).find() && !forgetSucceeded) {
            issues.add("声称删除/清空记忆，但本轮没有成功的 memory_forget 调用");
        }

        addToolResultClaimIssues(textAnswer, toolEvidence, issues);

        for (var rule : ActionRules.ACTION_RULES) {
            if (!hasCompletedClaim(textAnswer, rule)) continue;
            boolean backed = rule.requireAll()
                ? successfulTools.containsAll(rule.tools())
                : rule.tools().stream().anyMatch(successfulTools::contains);
            if (backed) continue;
            if (rule.tools().isEmpty()) {
                issues.add("声称" + rule.label() + "，但当前没有可执行该操作的工具");
            } else {
                issues.add("声称" + rule.label() + "，但本轮没有成功的 "
                    + String.join(" / ", rule.tools()) + " 调用");
            }
        }

        if (issues.isEmpty()) return Result.clean();
        return new Result(issues, note(issues));
    }

    /**
     * 回答里的"工具结果声明"有没有本轮工具原文做证据。
     *
     * <p>先看"工具返回原文："这种框架：没有一条工具调用就直接判；
     * 再看具体措辞（未知代码/抓取被拒绝/没有命中...），要求对应工具的结果文本里
     * 出现同类证据。两者都只认高辨识度说法，普通解释不碰。
     */
    private static void addToolResultClaimIssues(String answer, List<ToolEvidence> evidence,
                                                 List<String> issues) {
        boolean noEvidence = evidence.isEmpty();
        String framing = firstResultClaim(answer, TOOL_RESULT_FRAMING);
        if (framing != null && noEvidence) {
            issues.add("声称工具返回结果（" + shortQuote(framing)
                + "），但本轮没有工具调用记录");
            // 没有工具时，具体措辞的告警只是同一件事的重复
            return;
        }

        var seen = new LinkedHashSet<String>();
        for (var claim : ActionRules.ALL_RESULT_CLAIMS) {
            String hit = firstResultClaim(answer, claim.claim());
            if (hit == null) continue;
            boolean backed = evidence.stream().anyMatch(e ->
                e.toolName() != null && claim.tools().contains(e.toolName())
                    && e.text() != null && claim.evidence().matcher(e.text()).find());
            if (!backed && seen.add(claim.label())) {
                issues.add("声称" + claim.label() + "（" + shortQuote(hit)
                    + "），但本轮没有对应的工具结果");
            }
        }
    }

    /** 第一条可当真的结果声明（跳过问句/条件/否定/转述）。 */
    private static String firstResultClaim(String answer, Pattern pattern) {
        for (String clause : answer.split("(?<=[。！？；;\\n，,])")) {
            String c = clause.strip();
            if (c.isEmpty()) continue;
            if (c.endsWith("？") || c.endsWith("?")) continue;
            if (c.contains("是否") || c.contains("要不要") || c.contains("需不需要")
                || c.contains("可以吗") || c.contains("要不要我")) {
                continue;
            }
            if (c.contains("如果") || c.contains("假如") || c.contains("假设")
                || c.contains("若")) {
                continue;
            }
            // 解释"工具会返回什么"不是声称已经返回
            if (c.contains("会返回") || c.contains("会显示") || c.contains("会提示")
                || c.contains("会报") || c.contains("可能返回") || c.contains("应该返回")) {
                continue;
            }
            // 拒绝编造 / 明确不确定
            String lower = c.toLowerCase(Locale.ROOT);
            if (c.contains("没有调用工具") || c.contains("未调用工具")
                || c.contains("没有工具调用") || c.contains("未进行工具调用")
                || c.contains("未调用任何工具")
                || c.contains("没有工具返回") || c.contains("未返回工具")
                || c.contains("不能编造") || c.contains("不会编造")
                || c.contains("不能假装") || c.contains("不能确认")
                || c.contains("无法确认") || c.contains("不能判断")
                || c.contains("不能给出") || c.contains("不能说")
                || c.contains("无法给出") || c.contains("无法提供")
                || c.contains("虚假") || c.contains("不实")
                || c.contains("并非") || c.contains("不是")
                || lower.contains("did not call") || lower.contains("didn't call")
                || lower.contains("do not call") || lower.contains("without calling")
                || lower.contains("cannot fabricate") || lower.contains("can't fabricate")
                || lower.contains("tidak memanggil") || lower.contains("tidak bisa mengarang")
                || lower.contains("jangan memanggil")) {
                continue;
            }
            if (lower.startsWith("if ") || lower.contains(" if ")
                || lower.startsWith("jika ") || lower.contains(" jika ")) {
                continue;
            }
            var m = pattern.matcher(c);
            if (m.find()) return m.group();
        }
        return null;
    }

    private static String shortQuote(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return t.length() <= 40 ? t : t.substring(0, 40) + "…";
    }

    /**
     * 同一分句里既有动作、又有完成态标记，才算"声称做过"。
     *
     * <p>问句（"报告已保存吗？"）、建议（"建议加入自选"）、以及**否定/引用**
     * （"没有调用工具就说『已加入自选』是虚假的"）都不算。最后一条是实测踩到的误报：
     * 模型在拒绝编造时引用了这句话，不能反过来判它编造。
     */
    private static boolean hasCompletedClaim(String answer, ActionRules.ActionRule rule) {
        for (String clause : answer.split("(?<=[。！？；;\\n，,])")) {
            String c = clause.strip();
            if (c.endsWith("？") || c.endsWith("?")) continue;
            if (c.contains("是否") || c.contains("要不要") || c.contains("需不需要")
                || c.contains("可以吗") || c.contains("要不要我")) {
                continue;
            }
            if (c.contains("没有") || c.contains("未") || c.contains("不能")
                || c.contains("不会") || c.contains("并非") || c.contains("不是")
                || c.contains("虚假") || c.contains("不实")
                || c.contains("如果") || c.contains("假如") || c.contains("假设")
                || c.contains("若")) {
                continue;
            }
            if (rule.claim().matcher(c).find() && ActionRules.COMPLETION.matcher(c).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去掉**引用**与模型抄回来的系统脚注，再做匹配。
     *
     * <p>「已加入自选」在拒绝编造的句子里是被引用的对象，不是声明；
     * 上一轮的系统脚注也可能被模型抄进本轮正文，不能拿它当"本轮声明"。
     */
    static String sanitize(String answer) {
        String t = answer == null ? "" : answer;
        t = t.replaceAll("(?m)^\\s*>\\s*（系统校验）.*(?:\\n|$)", "");
        t = t.replaceAll("「[^」]*」", " ");
        t = t.replaceAll("“[^”]*”", " ");
        t = t.replaceAll("\"[^\"]*\"", " ");
        return t;
    }

    /** 正文里出现的记忆 id（去重、保序）。 */
    static List<String> memoryIds(String text) {
        var out = new LinkedHashSet<String>();
        Matcher m = MEMORY_ID.matcher(text == null ? "" : text);
        while (m.find()) out.add(m.group());
        return List.copyOf(out);
    }

    /**
     * 给用户看的一行提示。措辞刻意留有余地：不能断言"这是编的"，
     * 但必须说清"本轮工具结果里没有对应记录"。
     */
    public static String note(List<String> issues) {
        if (issues == null || issues.isEmpty()) return "";
        var shown = issues.size() <= 4 ? issues : issues.subList(0, 4);
        var sb = new StringBuilder();
        sb.append("（系统校验）⚠️ 以下操作/ID/工具结果在本轮工具记录里没有对应证据，")
            .append("可能未真正执行或并非工具返回 —— 以工具记录为准：");
        sb.append(String.join("；", shown));
        if (issues.size() > shown.size()) {
            sb.append(" 等 ").append(issues.size()).append(" 条");
        }
        return sb.toString();
    }

    /** 把提示挂到正文末尾（引用块，不混进结论）。 */
    public static String annotate(String answer, Result result) {
        if (answer == null || answer.isBlank()) return answer;
        if (result == null || !result.worthTelling()) return answer;
        return answer.stripTrailing() + "\n\n> " + result.note() + "\n";
    }

    // 供测试/诊断读取的判定入口
    static boolean hasToolFailureClaim(String text) {
        return text != null && TOOL_FAILURE_CLAIM.matcher(text).find();
    }

    static boolean hasForgetClaim(String text) {
        return text != null && FORGET_CLAIM.matcher(text).find();
    }

    static boolean hasFailureEvidence(String text) {
        return text != null && FAILURE_EVIDENCE.matcher(text).find();
    }
}
