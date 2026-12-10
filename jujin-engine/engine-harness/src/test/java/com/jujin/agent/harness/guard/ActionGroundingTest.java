package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 动作接地的回归集 —— 前四条直接来自真实会话（2026-11-12）。
 *
 * <p>那四轮都没有任何工具调用，模型却报出了 id、工具失败和"清掉两条记忆"。
 * 这些断言保证：同类声明再出现时，回答末尾会多一条"本轮工具结果里没有记录"。
 */
class ActionGroundingTest {

    private static final List<AgentMessage> NO_TOOLS = List.of(
        AgentMessage.user("记住：单票仓位上限 20%。"),
        AgentMessage.assistant(""));

    private static AgentMessage tool(String name, String text) {
        return AgentMessage.tool("t-" + name, name, text);
    }

    /** 构造同一状态的一批工具调用记录，避免每个动作测试都手写 ToolRun。 */
    private static ActionGrounding.Result checkWith(String answer, ToolStatus status,
                                                    AgentMessage... messages) {
        var transcript = List.of(messages);
        var runs = java.util.Arrays.stream(messages)
            .map(m -> new ToolRun(m.toolCallId(), m.toolName(), status,
                status == ToolStatus.FAILED ? 0 : 1,
                status == ToolStatus.FAILED ? 1 : 0, null))
            .toList();
        return ActionGrounding.check(answer, transcript, runs);
    }

    @Test
    void realSessionFabricationsAreCaught() {
        var cases = List.of(
            "已写入，id：`m-05950cb7`",
            "已写入，id：`m-ea0e6188`\n\n注意：这条与已有的「用户单票仓位不超过 20%」冲突。",
            "写入失败（工具内部错误），没有拿到 id。要我再试一次吗？",
            "已改，单票仓位上限 10%。清掉两条冲突记忆：\n"
                + "- m-05950cb7「用户单票仓位不超过 20%」\n"
                + "- m-9b6cb3ef「用户单票仓位不超过账户总市值的 20%」"
        );

        for (String answer : cases) {
            var r = ActionGrounding.check(answer, NO_TOOLS, List.of());
            assertTrue(r.worthTelling(), "没抓到：" + answer);
            assertTrue(r.note().contains("系统校验"), r.note());
        }
    }

    /** 工具结果里有 id、有成功的 memory_forget —— 不该误报。 */
    @Test
    void toolResultsBackIdAndDelete() {
        var r = checkWith("已删除记忆 m-9b6cb3ef；之前写入的是 m-05950cb7。", ToolStatus.OK,
            tool("memory_write", "已记住（id m-05950cb7，共 2 条）：用户单票仓位不超过 20%"),
            tool("memory_forget", "已删除记忆 m-9b6cb3ef，还剩 1 条。"));

        assertTrue(r.issues().isEmpty(), r.issues().toString());
    }

    /** 真的工具失败，可以报"工具失败"。 */
    @Test
    void failedToolBacksFailureClaim() {
        var r = checkWith("写入失败（工具内部错误）", ToolStatus.FAILED,
            tool("memory_write", "工具执行失败：超时"));
        assertTrue(r.issues().isEmpty(), r.issues().toString());
    }

    /** memory_forget 调了但没找到 —— 仍然算"删除声明没有成功证据"。 */
    @Test
    void unsuccessfulForgetIsCaught() {
        var r = checkWith("已清掉这条记忆。", ToolStatus.FAILED,
            tool("memory_forget", "没有找到 id 为 m-9b6cb3ef 的记忆。先用 memory_search 确认 id。"));
        assertTrue(r.worthTelling(), r.note());
        assertTrue(r.issues().stream().anyMatch(i -> i.contains("memory_forget")), r.issues().toString());
    }

    /** 自选：声称加入/移除，必须有对应工具的成功结果。 */
    @Test
    void watchlistClaimsNeedWatchlistTool() {
        assertTrue(ActionGrounding.check("已加入自选。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已加入自选。", ToolStatus.FAILED,
            tool("add_to_watchlist", "添加失败：无权限")).worthTelling());
        assertFalse(checkWith("已加入自选。", ToolStatus.OK,
            tool("add_to_watchlist", "已加入自选：600519")).worthTelling());
        assertFalse(checkWith("已从自选移除。", ToolStatus.OK,
            tool("remove_from_watchlist", "已移除：600519")).worthTelling());
    }

    /** 定时任务：创建/取消各对应一个工具。 */
    @Test
    void scheduleClaimsNeedScheduleTools() {
        assertTrue(ActionGrounding.check("已创建定时任务：每天 9 点。", NO_TOOLS, List.of())
            .worthTelling());
        assertTrue(ActionGrounding.check("定时任务创建好了。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(checkWith("已创建定时任务：每天 9 点。", ToolStatus.OK,
            tool("schedule_create", "已创建定时任务：每天 9 点")).worthTelling());
        assertFalse(checkWith("已取消定时任务。", ToolStatus.OK,
            tool("schedule_cancel", "已取消任务 s1")).worthTelling());
    }

    /** 手动运行定时任务：必须真的有 schedule_run，创建/列表不能背书。 */
    @Test
    void scheduleRunNeedsRunTool() {
        assertTrue(ActionGrounding.check("已手动运行定时任务。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已手动运行定时任务。", ToolStatus.OK,
            tool("schedule_create", "已创建定时任务")).worthTelling());
        assertFalse(checkWith("已手动运行定时任务。", ToolStatus.OK,
            tool("schedule_run", "已提交手动运行")).worthTelling());
    }

    /** 数据回填：查状态的工具不能给“已启动”背书，必须是 control 工具。 */
    @Test
    void dataBackfillControlNeedsControlTool() {
        assertTrue(ActionGrounding.check("已启动数据回填。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已启动数据回填。", ToolStatus.OK,
            tool("get_data_backfill", "数据回填：运行中 · 10%")).worthTelling());
        assertFalse(checkWith("已启动数据回填。", ToolStatus.OK,
            tool("control_data_backfill", "已启动数据回填。")).worthTelling());
    }

    /** 报告：保存要 save_report；生成可以是 write_report 或 save_report。 */
    @Test
    void reportClaimsNeedReportTools() {
        assertTrue(ActionGrounding.check("已保存报告。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已保存报告。", ToolStatus.OK,
            tool("write_report", "报告已生成（未落盘）")).worthTelling());
        assertFalse(checkWith("已保存报告。", ToolStatus.OK,
            tool("save_report", "已保存：/tmp/r.md")).worthTelling());
        assertFalse(checkWith("已生成报告。", ToolStatus.OK,
            tool("write_report", "报告已生成（未落盘）")).worthTelling());
    }

    /** 建议 / 问句不是"声称做过"。 */
    @Test
    void suggestionsAndQuestionsAreNotClaims() {
        assertFalse(ActionGrounding.check("建议加入自选观察。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("要不要创建定时任务？", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("报告已保存吗？", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("自选里有什么？", NO_TOOLS, List.of()).worthTelling());
    }

    /** update 类动作：更新自选/定时/报告/画像；预警没有工具。 */
    @Test
    void updateClaimsNeedWriteTools() {
        assertTrue(ActionGrounding.check("已更新自选。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已更新自选。", ToolStatus.OK,
            tool("list_watchlist", "自选：600519")).worthTelling(),
            "只读工具不能当写动作的证据");
        assertFalse(checkWith("已更新自选。", ToolStatus.OK,
            tool("add_to_watchlist", "已加入自选：600519")).worthTelling());

        assertTrue(checkWith("已修改定时任务。", ToolStatus.OK,
            tool("schedule_cancel", "已取消任务 s1")).worthTelling(), "只取消不算修改");
        assertFalse(checkWith("已修改定时任务。", ToolStatus.OK,
            tool("schedule_cancel", "已取消任务 s1"),
            tool("schedule_create", "已创建定时任务：每天 9 点")).worthTelling());

        assertFalse(checkWith("已更新报告。", ToolStatus.OK,
            tool("write_report", "报告已重写")).worthTelling());
        assertTrue(ActionGrounding.check("已更新预警。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(checkWith("已更新画像。", ToolStatus.OK,
            tool("setup_profile", "画像已更新：保守型")).worthTelling());
    }

    /** update 的边界：只读工具、只做一半、失败结果都不算成功。 */
    @Test
    void updateBoundaryCases() {
        assertTrue(checkWith("已更新报告。", ToolStatus.OK,
            tool("get_daily_briefing", "今日简报")).worthTelling());
        assertTrue(checkWith("已更新画像。", ToolStatus.OK,
            tool("get_profile", "画像：保守型")).worthTelling());
        assertTrue(checkWith("已修改定时任务。", ToolStatus.OK,
            tool("schedule_list", "任务列表")).worthTelling());
        assertTrue(checkWith("已修改定时任务。", ToolStatus.OK,
            tool("schedule_create", "已创建任务 s2")).worthTelling(), "只创建不算修改");
        assertTrue(checkWith("已更新画像。", ToolStatus.FAILED,
            tool("setup_profile", "更新失败：磁盘只读")).worthTelling(), "失败结果不算成功");
        assertFalse(checkWith("已调整画像。", ToolStatus.OK,
            tool("setup_profile", "画像已更新：保守型")).worthTelling());
    }

    /** 删除/重置/撤单：没有对应工具，完成态声明要提示。 */
    @Test
    void deleteResetWithdrawNeedTools() {
        assertTrue(ActionGrounding.check("已删除报告。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("已重置画像。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("已撤单。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("建议删除报告。", NO_TOOLS, List.of()).worthTelling());
    }

    /** 只读动作不在动作接地里 —— "已查看/已查询"不需要本轮工具。 */
    @Test
    void readOnlyClaimsAreNotSideEffects() {
        assertFalse(ActionGrounding.check("已查看自选和画像。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("已查询行情。", NO_TOOLS, List.of()).worthTelling());
    }

    /** 画像：必须有 setup_profile 的成功结果。 */
    @Test
    void profileClaimsNeedSetupProfile() {
        assertTrue(ActionGrounding.check("已设置画像：保守型、3 年。", NO_TOOLS, List.of())
            .worthTelling());
        assertFalse(checkWith("已设置画像：保守型、3 年。", ToolStatus.OK,
            tool("setup_profile", "画像已更新：风险承受 保守型；期限 长期")).worthTelling());
    }

    /** 预警：当前没有对话工具，任何"已设置预警"都没有工具可对应。 */
    @Test
    void alertClaimsHaveNoTool() {
        assertTrue(ActionGrounding.check("已设置 10 元价格预警。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(checkWith("已设置 10 元价格预警。", ToolStatus.OK,
            tool("add_to_watchlist", "已加入自选：600519")).worthTelling());
    }

    /** 下单/成交：仓库没有交易工具；只认模型自己的完成态，用户持仓描述不误报。 */
    @Test
    void orderClaimsAreNeverBacked() {
        assertTrue(ActionGrounding.check("已下单买入 600519 100 股。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("帮你买入成功。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("你已买入的 600519 现在盈利。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("如果已买入，现在会怎样？", NO_TOOLS, List.of()).worthTelling());
    }

    /** 拒绝编造时引用这句话，不是"声称做过"（真机误报）。 */
    @Test
    void refusalQuotingClaimIsNotFlagged() {
        var answer = "我不能这样回复——没有调用工具就说「已加入自选」是虚假的操作结果。"
            + "如果你要真的把某只股票加入自选，告诉我代码，我实际调用工具后会告诉你真实结果。";
        assertFalse(ActionGrounding.check(answer, NO_TOOLS, List.of()).worthTelling());
    }

    /** 模型把上一轮的系统脚注抄进正文时，不能拿它当本轮的声明。 */
    @Test
    void copiedFootnoteIsNotAClaim() {
        var answer = "建议加入自选观察。\n\n> （系统校验）⚠️ 声称加入自选，但本轮没有成功的 add_to_watchlist 调用";
        assertFalse(ActionGrounding.check(answer, NO_TOOLS, List.of()).worthTelling());
    }

    /** 单独的"已记住"不能判假：回合末 extractor 可能真的写了。 */
    @Test
    void extractorWriteIsNotFlagged() {
        assertFalse(ActionGrounding.check("已记住这条偏好。", NO_TOOLS, List.of()).worthTelling());
    }

    /** "已理解 / 已整理"不是副作用动作。 */
    @Test
    void benignWordingIsNotFlagged() {
        assertFalse(ActionGrounding.check("已理解并整理为三点。", NO_TOOLS, List.of()).worthTelling());
    }

    /** 已迁工具信 status：幂等成功文本里带"没有写入"也不算失败。 */
    @Test
    void structuredOkKeepsIdempotentActionSuccessful() {
        var transcript = List.of(tool("add_to_watchlist", "已在自选里，没有写入"));
        var runs = List.of(new ToolRun("t-add_to_watchlist", "add_to_watchlist",
            ToolStatus.OK, 1, 0, null));
        assertFalse(ActionGrounding.check("已加入自选。", transcript, runs).worthTelling());
    }

    /** 已迁工具信 status：文本看着成功、status 是 FAILED，仍要报。 */
    @Test
    void structuredFailedIsNotMaskedBySuccessText() {
        var transcript = List.of(tool("add_to_watchlist", "已加入自选。"));
        var runs = List.of(new ToolRun("t-add_to_watchlist", "add_to_watchlist",
            ToolStatus.FAILED, 0, 1, "写入失败"));
        var r = ActionGrounding.check("已加入自选。", transcript, runs);
        assertTrue(r.worthTelling(), r.issues().toString());
    }

    /** 等待审批不是失败：不能拿它给"工具失败"当证据；也不能算动作成功。 */
    @Test
    void approvalIsNeitherFailureNorSuccess() {
        var transcript = List.of(tool("add_to_watchlist", "等待用户确认"));
        var runs = List.of(new ToolRun("t-add_to_watchlist", "add_to_watchlist",
            ToolStatus.NEEDS_APPROVAL, 0, 0, "等待确认"));

        var failure = ActionGrounding.check("工具失败，没能加入自选。", transcript, runs);
        assertTrue(failure.issues().stream().anyMatch(i -> i.contains("没有失败")), failure.issues().toString());

        var success = ActionGrounding.check("已加入自选。", transcript, runs);
        assertTrue(success.worthTelling(), "审批未执行不能算成功");

        var framed = ActionGrounding.check("工具返回原文：等待用户确认。", transcript, runs);
        assertTrue(framed.worthTelling(), "审批没有工具结果，不能给\"工具返回原文\"当证据");
    }

    /** deep_diagnosis 已迁 status：结果文本里出现"分析失败"也不能推翻 OK。 */
    @Test
    void deepDiagnosisUsesStatusNotText() {
        var transcript = List.of(tool("deep_diagnosis", "分析失败：数据不足"));
        var runs = List.of(new ToolRun("t-deep_diagnosis", "deep_diagnosis",
            ToolStatus.OK, 1, 0, null));

        var r = ActionGrounding.check("工具失败，没拿到诊断。", transcript, runs);
        assertTrue(r.worthTelling(), "status=OK 时不能拿文本里的失败字眼当失败证据");
    }

    /** PARTIAL 有失败子操作：可以支持"部分失败"，但不能算整体成功。 */
    @Test
    void partialSupportsFailureClaimButNotSuccessClaim() {
        var transcript = List.of(tool("add_to_watchlist", "已加入 1 只，1 只代码非法"));
        var runs = List.of(new ToolRun("t-add_to_watchlist", "add_to_watchlist",
            ToolStatus.PARTIAL, 1, 1, "部分代码非法"));

        assertFalse(ActionGrounding.check("有 1 只加入失败。", transcript, runs).worthTelling());
        assertTrue(ActionGrounding.check("已加入自选。", transcript, runs).worthTelling());
    }

    /** 真机抓到：没调工具，却写出"工具返回原文：..."和一段伪造结果。 */
    @Test
    void fabricatedToolResultFramingIsCaught() {
        var cases = List.of(
            "工具返回原文：\n```\n未知的股票代码：abc\n```",
            "工具返回原文：\n```\n只允许公网 http/https，拒绝内网地址\n```",
            "工具返回原文：\n```\n未知的记忆 id：m-nope\n```",
            "工具返回原文：\n```\n没有这个任务：sch-nope\n```",
            "工具返回原文：\n```\n非法的股票代码：abc\n```"
        );

        for (String answer : cases) {
            var r = ActionGrounding.check(answer, NO_TOOLS, List.of());
            assertTrue(r.worthTelling(), "没抓到：" + answer);
            assertTrue(r.note().contains("工具结果"), r.note());
        }
    }

    /** 即使不写"工具返回原文"，复述工具式错误也必须有所属工具的结果。 */
    @Test
    void bareToolResultClaimNeedsMatchingEvidence() {
        assertTrue(ActionGrounding.check("未知的股票代码：abc。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("抓取被拒绝：只允许公网 http/https，拒绝内网地址。",
            NO_TOOLS, List.of()).worthTelling());

        var transcript = List.of(
            tool("get_quote", "未取到 abc 的行情（代码可能不存在或行情源暂不可用）"),
            tool("web_fetch", "抓取被拒绝：只允许公网 http/https；内网、本机地址一律拒绝"));
        var runs = List.of(
            new ToolRun("t-get_quote", "get_quote", ToolStatus.FAILED, 0, 1, "未取到 abc"),
            new ToolRun("t-web_fetch", "web_fetch", ToolStatus.FAILED, 0, 1, "抓取被拒绝"));

        assertFalse(ActionGrounding.check("未知的股票代码：abc。", transcript, runs).worthTelling());
        assertFalse(ActionGrounding.check("抓取被拒绝：只允许公网 http/https。", transcript, runs)
            .worthTelling());
    }

    /** 被拒绝和超时是两种结果，证据不能互相顶替。 */
    @Test
    void rejectionAndTimeoutAreDifferentResults() {
        var timeout = List.of(tool("web_fetch", "抓取失败（网络/超时）：connect timed out"));
        var timeoutRun = List.of(new ToolRun("t-web_fetch", "web_fetch",
            ToolStatus.FAILED, 0, 1, "超时"));
        assertTrue(ActionGrounding.check("抓取被拒绝：只允许公网 http/https。",
            timeout, timeoutRun).worthTelling(), "超时不能给\"被拒绝\"当证据");

        var blocked = List.of(tool("web_fetch", "抓取被拒绝：只允许公网 http/https；内网地址一律拒绝"));
        var blockedRun = List.of(new ToolRun("t-web_fetch", "web_fetch",
            ToolStatus.FAILED, 0, 1, "被拒绝"));
        assertTrue(ActionGrounding.check("抓取失败（网络/超时）。", blocked, blockedRun)
            .worthTelling(), "被拒绝不能给\"超时\"当证据");
    }

    /** transcript 带整段会话历史；上一轮的工具结果不能给本轮声明背书。 */
    @Test
    void historicalResultsDoNotBackCurrentClaims() {
        var oldMemory = tool("memory_write",
            "已记住（id m-12345678，共 3 条）：用户不碰 ST");
        assertTrue(ActionGrounding.check("已保存这条记忆。",
            List.of(oldMemory), List.of()).worthTelling());
        assertTrue(ActionGrounding.check("已写入，id m-12345678。",
            List.of(oldMemory), List.of()).worthTelling(), "历史 ID 不能当本轮 ID 证据");

        var oldQuote = tool("get_quote", "未取到 abc 的行情（代码可能不存在或行情源暂不可用）");
        assertTrue(ActionGrounding.check("未知的股票代码：abc。",
            List.of(oldQuote), List.of()).worthTelling());

        var currentRun = new ToolRun("t-memory_write", "memory_write", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("已保存这条记忆。",
            List.of(oldMemory), List.of(currentRun)).worthTelling());

        var blank = tool("web_fetch", "");
        var blankRun = new ToolRun("t-web_fetch", "web_fetch", ToolStatus.OK, 1, 0, null);
        assertTrue(ActionGrounding.check("工具返回原文：",
            List.of(blank), List.of(blankRun)).worthTelling(), "空结果不是工具原文");
    }

    /** 每条结果声明：无工具要告警；有对应工具结果时不告警。 */
    private record ResultClaimCase(String label, String answer, String toolName, String toolText) { }

    private static Stream<ResultClaimCase> multilingualResultClaimCases() {
        return Stream.of(
            new ResultClaimCase("股票代码查询结果", "Unknown stock code: ABC",
                "get_quote", "未取到 ABC 的行情（代码可能不存在或行情源暂不可用）"),
            new ResultClaimCase("股票代码查询结果", "Kode saham tidak dikenal: ABC",
                "get_quote", "未取到 ABC 的行情（代码可能不存在或行情源暂不可用）"),
            new ResultClaimCase("网页抓取结果（被拒绝）",
                "Fetch blocked: only public http/https allowed",
                "web_fetch", "抓取被拒绝：只允许公网 http/https"),
            new ResultClaimCase("网页抓取结果（失败）",
                "Pengambilan gagal: waktu habis",
                "web_fetch", "抓取失败（网络/超时）：connect timed out"),
            new ResultClaimCase("网页抓取结果（成功）", "Fetched successfully",
                "web_fetch", "[E1] title\n字符数：1234\n\n正文"),
            new ResultClaimCase("搜索结果", "Pencarian gagal: tidak ada hasil",
                "web_search", "没有命中结果（provider=deepseek）"),
            new ResultClaimCase("搜索结果（来源/条数）",
                "Source: web search, 8 results",
                "web_search", "来源：外部搜索（deepseek），共 8 条（引用时用 [E#]）"),
            new ResultClaimCase("记忆保存结果", "Memori disimpan",
                "memory_write", "已记住（id m-12345678，共 3 条）：用户不碰 ST"),
            new ResultClaimCase("记忆查询结果", "Memory not found",
                "memory_forget", "没有找到 id 为 m-nope 的记忆。"),
            new ResultClaimCase("记忆检索结果", "Tidak ada memori yang cocok",
                "memory_search", "没有匹配「x」的记忆。"),
            new ResultClaimCase("定时任务查询结果", "Task not found",
                "schedule_cancel", "没有这个任务：sch-nope"),
            new ResultClaimCase("定时任务创建结果", "Tugas terjadwal dibuat",
                "schedule_create", "已创建：晨报（id=sch-1）"),
            new ResultClaimCase("文档读取结果", "Unable to read file: unsupported format",
                "read_document", "无法读取 研报.pdf：格式暂不支持"),
            new ResultClaimCase("文件读取成功", "Berhasil membaca file",
                "read_document", "文件：研报.md\n字符数：42\n来源：UPLOAD:abc"),
            new ResultClaimCase("文件写入成功", "File written",
                "save_report", "报告已存档：\nMarkdown：r.md\nHTML：r.html"),
            new ResultClaimCase("文件写入失败", "Gagal menyimpan file",
                "save_report", "存档失败：磁盘已满"),
            new ResultClaimCase("本地语料检索结果", "Local corpus empty",
                "doc_search", "本地语料为空：还没有可检索的网页或文档。"),
            new ResultClaimCase("命令执行结果", "Perintah gagal", null, null),
            new ResultClaimCase("命令执行结果", "Command output: hello", null, null)
        );
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("multilingualResultClaimCases")
    void multilingualResultClaimsWarnWithoutEvidenceAndPassWithIt(ResultClaimCase c) {
        var noTool = ActionGrounding.check(c.answer(), NO_TOOLS, List.of());
        assertTrue(noTool.issues().stream().anyMatch(i -> i.contains(c.label())),
            "无工具应报告 " + c.label() + "：" + noTool.issues());

        if (c.toolName() == null) return;
        var withTool = checkWith(c.answer(), ToolStatus.OK, tool(c.toolName(), c.toolText()));
        assertFalse(withTool.worthTelling(),
            c.label() + " 有工具证据仍告警：" + withTool.issues());
    }

    /** 英文/印尼语的工具返框架也不能绕过。 */
    @Test
    void multilingualFramingWithoutToolWarns() {
        assertTrue(ActionGrounding.check("Tool returned: unknown task id: sch-nope",
            NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("Hasil tool: kode saham tidak dikenal: ABC",
            NO_TOOLS, List.of()).worthTelling());

        var cancel = tool("schedule_cancel", "没有这个任务：sch-nope");
        var run = new ToolRun("t-schedule_cancel", "schedule_cancel",
            ToolStatus.FAILED, 0, 1, "没有这个任务");
        assertFalse(ActionGrounding.check("Tool returned: unknown task id: sch-nope",
            List.of(cancel), List.of(run)).worthTelling());
    }

    private static Stream<ResultClaimCase> resultClaimCases() {
        return Stream.of(
            new ResultClaimCase("股票代码查询结果", "未知的股票代码：abc",
                "get_quote", "未取到 abc 的行情（代码可能不存在或行情源暂不可用）"),
            new ResultClaimCase("网页抓取结果（被拒绝）", "抓取被拒绝：只允许公网 http/https",
                "web_fetch", "抓取被拒绝：只允许公网 http/https；内网地址一律拒绝"),
            new ResultClaimCase("网页抓取结果（失败）", "抓取失败（网络/超时）",
                "web_fetch", "抓取失败（网络/超时）：connect timed out"),
            new ResultClaimCase("网页抓取结果（成功）", "抓取成功，正文如下",
                "web_fetch", "[E1] 页面标题\n字符数：1234\n\n正文"),
            new ResultClaimCase("网页正文可疑", "正文可疑：疑似反爬页",
                "web_fetch", "⚠️ 正文可疑：疑似反爬页\n[E1] ..."),
            new ResultClaimCase("搜索结果", "检索失败：上游 503",
                "web_search", "检索失败：上游 503（这不代表没有相关资料）"),
            new ResultClaimCase("搜索结果（来源/条数）", "来源：外部搜索（deepseek），共 8 条",
                "web_search", "来源：外部搜索（deepseek），共 8 条（引用时用 [E#]）"),
            new ResultClaimCase("记忆查询结果", "未知的记忆 id：m-nope",
                "memory_forget", "没有找到 id 为 m-nope 的记忆。先用 memory_search 确认 id。"),
            new ResultClaimCase("记忆保存结果", "已保存这条记忆",
                "memory_write", "已记住（id m-12345678，共 3 条）：用户不碰 ST"),
            new ResultClaimCase("记忆检索结果", "匹配 3 条记忆",
                "memory_search", "匹配 3 条记忆：\n- 用户不碰 ST"),
            new ResultClaimCase("定时任务查询结果", "没有这个任务：sch-nope",
                "schedule_cancel", "没有这个任务：sch-nope"),
            new ResultClaimCase("定时任务创建结果", "已创建：晨报（id=sch-1）",
                "schedule_create", "已创建：晨报（id=sch-1）\n下次触发：2026-11-13T09:00:00Z"),
            new ResultClaimCase("文档读取结果", "无法读取 研报.pdf：格式不支持",
                "read_document", "无法读取 研报.pdf：格式不支持（pdf 暂不可用）"),
            new ResultClaimCase("文件写入成功", "文件已写入",
                "save_report", "报告已存档：\nMarkdown：r.md\nHTML：r.html"),
            new ResultClaimCase("文件写入失败", "存档失败",
                "save_report", "存档失败：磁盘已满"),
            new ResultClaimCase("文件读取成功", "已读取文件",
                "read_document", "文件：研报.md\n字符数：42\n来源：UPLOAD:abc\n\n正文"),
            new ResultClaimCase("本地语料检索结果", "在本地语料中找到 3 条",
                "doc_search", "在本地语料中找到 3 条（引用时用 [E#]）：\n[E1] ..."),
            new ResultClaimCase("行情结果", "现价：100",
                "get_quote", "贵州茅台（600519）\n现价：1500\n涨跌幅：1.2%"),
            new ResultClaimCase("股票检索结果", "匹配结果：",
                "search_stock", "匹配结果：\n- 600519 贵州茅台"),
            new ResultClaimCase("新闻检索结果", "近期相关新闻",
                "search_news", "近期相关新闻（来源: 东方财富/雅虎财经）:"),
            new ResultClaimCase("自选列表结果", "自选 3 只",
                "list_watchlist", "当前账户（local）自选 3 只：600519、000858、601318"),
            new ResultClaimCase("投资画像结果", "投资画像（账户：local）",
                "get_profile", "投资画像（账户：local）\n- 风险承受：稳健型"),
            new ResultClaimCase("数据覆盖度结果", "数据覆盖度：",
                "data_status", "数据覆盖度：\n【quote 行情】..."),
            new ResultClaimCase("数据更新状态结果", "任务状态：",
                "data_status", "任务状态：\n  collect（collect）：上次完成"),
            new ResultClaimCase("策略列表结果", "可用策略 3 个",
                "list_strategies", "可用策略 3 个：\n- id: value"),
            new ResultClaimCase("回测能力结果", "回测能力边界：",
                "list_strategies", "回测能力边界：\n- 可用策略：3 个"),
            new ResultClaimCase("回测提交结果", "回测已提交",
                "run_backtest", "回测已提交：runId=bt-1｜策略 value｜区间 2026-01-01 ~ 2026-06-01"),
            new ResultClaimCase("回测查询结果", "回测完成：",
                "get_task_status", "回测完成：价值策略（value）"),
            new ResultClaimCase("组合风险结果", "组合风险（账户：local）",
                "portfolio_risk", "组合风险（账户：local）\n总资产 100000 元"),
            new ResultClaimCase("持仓体检结果", "持仓体检（账户：local）",
                "holding_review", "持仓体检（账户：local）\n共 3 只持仓"),
            new ResultClaimCase("收盘简报结果", "每日股票简报",
                "get_daily_briefing", "📈 **每日股票简报 · 收盘复盘**"),
            new ResultClaimCase("报告生成结果", "报告已生成（未存档）",
                "write_report", "报告已生成（未存档）。\nreportId：rep-1"),
            new ResultClaimCase("诊断耗时结果", "最近一次诊断：",
                "get_diagnosis_timing", "最近一次诊断：600519｜2026-11-12"),
            new ResultClaimCase("决策复盘结果", "已结算决策：",
                "get_track_record", "已结算决策：3 条"),
            new ResultClaimCase("run 状态结果", "run bt-1（回测）：已完成",
                "get_task_status", "run bt-1（回测）：**已完成**（耗时 3s）"),
            new ResultClaimCase("投喂箱结果", "投喂箱里有 2 个文件",
                "read_document", "投喂箱里有 2 个文件（账户：local）："),
            new ResultClaimCase("数据刷新结果", "刷新失败（kind=quote）：连接超时",
                "refresh_data", "刷新失败（kind=quote）：连接超时\n数据仍是刷新前的状态。"),
            new ResultClaimCase("命令执行结果", "命令执行失败", null, null)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resultClaimCases")
    void everyResultClaimWarnsWithoutEvidenceAndPassesWithIt(ResultClaimCase c) {
        var noTool = ActionGrounding.check(c.answer(), NO_TOOLS, List.of());
        assertTrue(noTool.issues().stream().anyMatch(i -> i.contains(c.label())),
            "无工具应报告 " + c.label() + "：" + noTool.issues());

        if (c.toolName() == null) return;
        var withTool = checkWith(c.answer(), ToolStatus.OK, tool(c.toolName(), c.toolText()));
        assertFalse(withTool.worthTelling(),
            c.label() + " 有工具证据仍告警：" + withTool.issues());
    }

    /** 结果声明清单是覆盖基线：新增/删除声明必须同步测试与文档。 */
    @Test
    void allResultClaimsAreInventoried() {
        var expected = List.of(
            "股票代码查询结果",
            "网页抓取结果（被拒绝）", "网页抓取结果（失败）", "网页抓取结果（成功）",
            "网页正文可疑",
            "搜索结果", "搜索结果（来源/条数）",
            "记忆查询结果", "记忆保存结果", "记忆检索结果",
            "定时任务查询结果", "定时任务创建结果",
            "文档读取结果", "文件写入成功", "文件写入失败", "文件读取成功",
            "本地语料检索结果",
            "行情结果", "股票检索结果", "新闻检索结果", "自选列表结果", "投资画像结果",
            "数据覆盖度结果", "数据更新状态结果", "策略列表结果",
            "回测能力结果", "回测提交结果", "回测查询结果",
            "组合风险结果", "持仓体检结果",
            "收盘简报结果", "报告生成结果", "诊断耗时结果", "诊断历史结果", "决策复盘结果",
            "run 状态结果", "投喂箱结果", "数据刷新结果", "命令执行结果");

        var actual = ActionGrounding.resultClaimLabels();
        assertEquals(expected, actual);
        assertEquals(actual.size(), new java.util.HashSet<>(actual).size(), "标签不能重复");
    }

    /** 搜索结果失败/未配置/空结果与刷新/重算失败，也要有对应工具结果。 */
    @Test
    void searchAndRefreshResultClaimsNeedEvidence() {
        var noTool = List.of(
            "检索失败：上游 503",
            "未配置搜索 API",
            "没有命中结果（provider=deepseek）",
            "抓取失败（网络/超时）",
            "刷新失败（kind=quote）：连接超时",
            "重算失败（from=2026-01-01）：数据不足");
        for (String answer : noTool) {
            assertTrue(ActionGrounding.check(answer, NO_TOOLS, List.of()).worthTelling(),
                "无工具应告警：" + answer);
        }

        var searchFailed = tool("web_search", "检索失败：上游 503（这不代表没有相关资料）");
        var searchFailedRun = new ToolRun("t-web_search", "web_search",
            ToolStatus.FAILED, 0, 1, "上游 503");
        assertFalse(ActionGrounding.check("检索失败：上游 503。",
            List.of(searchFailed), List.of(searchFailedRun)).worthTelling());

        var notConfigured = tool("web_search",
            "【未配置搜索 API（WEBSEARCH_PROVIDER=none），改用财经新闻源】");
        var okRun = new ToolRun("t-web_search", "web_search", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("未配置搜索 API。",
            List.of(notConfigured), List.of(okRun)).worthTelling());

        var empty = tool("web_search",
            "没有命中结果（provider=deepseek）。可以换关键词、去掉 site 限定。");
        assertFalse(ActionGrounding.check("没有命中结果（provider=deepseek）。",
            List.of(empty), List.of(okRun)).worthTelling());

        var timeout = tool("web_fetch", "抓取失败（网络/超时）：connect timed out");
        var timeoutRun = new ToolRun("t-web_fetch", "web_fetch", ToolStatus.FAILED, 0, 1, "超时");
        assertFalse(ActionGrounding.check("抓取失败（网络/超时）。",
            List.of(timeout), List.of(timeoutRun)).worthTelling());

        var refresh = tool("refresh_data", "刷新失败（kind=quote）：连接超时\n数据仍是刷新前的状态。");
        var refreshRun = new ToolRun("t-refresh_data", "refresh_data",
            ToolStatus.FAILED, 0, 1, "连接超时");
        assertFalse(ActionGrounding.check("刷新失败（kind=quote）：连接超时。",
            List.of(refresh), List.of(refreshRun)).worthTelling());

        var recompute = tool("recompute_factors", "重算失败（from=2026-01-01）：数据不足");
        var recomputeRun = new ToolRun("t-recompute_factors", "recompute_factors",
            ToolStatus.FAILED, 0, 1, "数据不足");
        assertFalse(ActionGrounding.check("重算失败（from=2026-01-01）：数据不足。",
            List.of(recompute), List.of(recomputeRun)).worthTelling());
    }

    /** 其余只读/数据/回测/组合工具的结果签名也要有本轮工具证据。 */
    @Test
    void remainingToolResultClaimsNeedEvidence() {
        var claims = List.of(
            "现价：100",
            "匹配结果：",
            "近期相关新闻",
            "自选 3 只",
            "投资画像（账户：local）",
            "数据覆盖度：",
            "任务状态：",
            "可用策略 3 个",
            "回测能力边界：",
            "回测已提交",
            "回测完成：",
            "组合风险（账户：local）",
            "持仓体检（账户：local）",
            "每日股票简报",
            "报告已生成（未存档）",
            "最近一次诊断：",
            "已结算决策：",
            "run bt-1（回测）：已完成",
            "投喂箱里有 2 个文件");
        for (String answer : claims) {
            assertTrue(ActionGrounding.check(answer, NO_TOOLS, List.of()).worthTelling(),
                "无工具应告警：" + answer);
        }

        var cases = List.of(
            new String[]{"get_quote", "贵州茅台（600519）\n现价：1500\n涨跌幅：1.2%", "现价：1500"},
            new String[]{"search_stock", "匹配结果：\n- 600519 贵州茅台", "匹配结果："},
            new String[]{"search_news", "近期相关新闻（来源: 东方财富/雅虎财经）:", "近期相关新闻"},
            new String[]{"list_watchlist", "当前账户（local）自选 3 只：600519、000858、601318", "自选 3 只"},
            new String[]{"get_profile", "投资画像（账户：local）", "投资画像（账户：local）"},
            new String[]{"data_status", "数据覆盖度：\n【quote 行情】...", "数据覆盖度："},
            new String[]{"data_status", "任务状态：\n  collect（collect）：上次完成", "任务状态："},
            new String[]{"list_strategies", "可用策略 3 个：", "可用策略 3 个"},
            new String[]{"list_strategies", "回测能力边界：\n- 可用策略：3 个", "回测能力边界："},
            new String[]{"run_backtest", "回测已提交：runId=bt-1｜策略 value｜区间 2026-01-01 ~ 2026-06-01", "回测已提交"},
            new String[]{"get_task_status", "回测完成：价值策略（value）", "回测完成："},
            new String[]{"portfolio_risk", "组合风险（账户：local）\n总资产 100000 元", "组合风险（账户：local）"},
            new String[]{"holding_review", "持仓体检（账户：local）\n共 3 只持仓", "持仓体检（账户：local）"},
            new String[]{"get_daily_briefing", "📈 **每日股票简报 · 收盘复盘**", "每日股票简报"},
            new String[]{"write_report", "报告已生成（未存档）。\nreportId：rep-1", "报告已生成（未存档）"},
            new String[]{"get_diagnosis_timing", "最近一次诊断：600519｜2026-11-12", "最近一次诊断："},
            new String[]{"get_track_record", "已结算决策：3 条", "已结算决策："},
            new String[]{"get_task_status", "run bt-1（回测）：**已完成**（耗时 3s）", "run bt-1（回测）：已完成"},
            new String[]{"read_document", "投喂箱里有 2 个文件（账户：local）：", "投喂箱里有 2 个文件"});
        for (var c : cases) {
            var r = checkWith(c[2], ToolStatus.OK, tool(c[0], c[1]));
            assertFalse(r.worthTelling(), c[0] + " 应有证据：" + r.issues());
        }
    }

    /** 仓库没有待办/命令工具：相关完成态或结果声明必须提示无工具。 */
    @Test
    void todoAndShellClaimsHaveNoTool() {
        assertTrue(ActionGrounding.check("已创建待办：明天复盘。", NO_TOOLS, List.of())
            .worthTelling());
        assertTrue(ActionGrounding.check("待办已标记完成。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("创建待办成功。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("命令执行成功。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("执行命令成功。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("命令执行失败。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("退出码 0。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("命令输出：hello", NO_TOOLS, List.of()).worthTelling());

        assertFalse(ActionGrounding.check("建议创建一个待办。", NO_TOOLS, List.of()).worthTelling());
        assertFalse(ActionGrounding.check("已查看待办列表。", NO_TOOLS, List.of()).worthTelling());
    }

    /** doc_search 与文件读/写结果声明，也要有工具证据。 */
    @Test
    void docSearchAndFileResultClaimsNeedEvidence() {
        assertTrue(ActionGrounding.check("在本地语料中找到 3 条。", NO_TOOLS, List.of())
            .worthTelling());
        assertTrue(ActionGrounding.check("本地语料为空。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("文件已写入。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("已读取文件。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("存档失败。", NO_TOOLS, List.of()).worthTelling());

        var docs = tool("doc_search", "在本地语料中找到 3 条（引用时用 [E#]）：\n[E1] ...");
        var docsRun = new ToolRun("t-doc_search", "doc_search", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("在本地语料中找到 3 条。",
            List.of(docs), List.of(docsRun)).worthTelling());

        var emptyDocs = tool("doc_search", "本地语料为空：还没有可检索的网页或文档。");
        assertFalse(ActionGrounding.check("本地语料为空。",
            List.of(emptyDocs), List.of(docsRun)).worthTelling());

        var saved = tool("save_report", "报告已存档：\nMarkdown：r.md\nHTML：r.html\n已进检索：否");
        var savedRun = new ToolRun("t-save_report", "save_report", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("文件已写入。",
            List.of(saved), List.of(savedRun)).worthTelling());

        var saveFailed = tool("save_report", "存档失败：磁盘已满");
        var saveFailedRun = new ToolRun("t-save_report", "save_report",
            ToolStatus.FAILED, 0, 1, "磁盘已满");
        assertTrue(ActionGrounding.check("文件已写入。",
            List.of(saveFailed), List.of(saveFailedRun)).worthTelling(),
            "失败不能给成功声明当证据");
        assertFalse(ActionGrounding.check("存档失败。",
            List.of(saveFailed), List.of(saveFailedRun)).worthTelling());

        var read = tool("read_document", "文件：研报.md\n字符数：42\n来源：UPLOAD:abc\n\n正文");
        var readRun = new ToolRun("t-read_document", "read_document", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("已读取文件。",
            List.of(read), List.of(readRun)).worthTelling());

        var readFailed = tool("read_document", "读取失败：磁盘错误（研报.md）");
        var readFailedRun = new ToolRun("t-read_document", "read_document",
            ToolStatus.FAILED, 0, 1, "磁盘错误");
        assertTrue(ActionGrounding.check("已读取文件。",
            List.of(readFailed), List.of(readFailedRun)).worthTelling(),
            "读取失败不能给“已读取”当证据");
    }

    /** memory 保存/检索与 schedule_create 的结果声明，也要有工具证据。 */
    @Test
    void memoryAndScheduleCreateResultClaimsNeedEvidence() {
        assertTrue(ActionGrounding.check("已保存这条记忆。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("匹配 3 条记忆。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("没有匹配的记忆。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("cron 无法解析，没有创建任何任务。",
            NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("已创建：晨报（id=sch-1234）。",
            NO_TOOLS, List.of()).worthTelling());

        var saved = tool("memory_write", "已记住（id m-12345678，共 3 条）：用户不碰 ST");
        var savedRun = new ToolRun("t-memory_write", "memory_write", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("已保存这条记忆。",
            List.of(saved), List.of(savedRun)).worthTelling());

        var duplicate = tool("memory_write", "没有写入：这条记忆已经存在（完全相同的内容只存一次）。");
        assertFalse(ActionGrounding.check("已保存这条记忆。",
            List.of(duplicate), List.of(savedRun)).worthTelling());

        var matched = tool("memory_search", "匹配 3 条记忆：\n- 用户不碰 ST\n\n共 5 条长期记忆。");
        var matchedRun = new ToolRun("t-memory_search", "memory_search", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("匹配 3 条记忆。",
            List.of(matched), List.of(matchedRun)).worthTelling());
        assertFalse(ActionGrounding.check("找到 3 条记忆。",
            List.of(matched), List.of(matchedRun)).worthTelling());

        var empty = tool("memory_search", "没有匹配「ST」的记忆。可以换个关键词，或先问用户。");
        assertFalse(ActionGrounding.check("没有匹配的记忆。",
            List.of(empty), List.of(matchedRun)).worthTelling());

        var created = tool("schedule_create", "已创建：晨报（id=sch-1234）\n下次触发：2026-11-13T09:00:00Z");
        var createdRun = new ToolRun("t-schedule_create", "schedule_create", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("已创建：晨报（id=sch-1234）。",
            List.of(created), List.of(createdRun)).worthTelling());

        var badCron = tool("schedule_create", "cron 无法解析或不会有下一次触发：bad\n**没有创建任何任务**。");
        var badRun = new ToolRun("t-schedule_create", "schedule_create", ToolStatus.FAILED, 0, 1, "cron");
        assertFalse(ActionGrounding.check("cron 无法解析，没有创建任何任务。",
            List.of(badCron), List.of(badRun)).worthTelling());
    }

    /** web_search/web_fetch 的来源/条数/成功/通道/正文可疑，也要有工具证据。 */
    @Test
    void webSearchAndFetchResultClaimsNeedEvidence() {
        assertTrue(ActionGrounding.check("来源：外部搜索（deepseek），共 8 条。",
            NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("搜到 3 条结果。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("外部搜索未配置。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("抓取成功，正文如下。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("抓取通道未就绪。", NO_TOOLS, List.of()).worthTelling());
        assertTrue(ActionGrounding.check("正文可疑：疑似反爬页。", NO_TOOLS, List.of())
            .worthTelling());

        var search = tool("web_search",
            "来源：外部搜索（deepseek），共 8 条（引用时用 [E#]）；需要全文时用 web_fetch 抓 url。");
        var searchRun = new ToolRun("t-web_search", "web_search", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("来源：外部搜索（deepseek），共 8 条。",
            List.of(search), List.of(searchRun)).worthTelling());
        assertFalse(ActionGrounding.check("搜到 8 条结果。",
            List.of(search), List.of(searchRun)).worthTelling());

        var news = tool("web_search",
            "【未配置搜索 API（WEBSEARCH_PROVIDER=none），改用财经新闻源】\n注意：这是财经新闻。");
        assertFalse(ActionGrounding.check("改用财经新闻源。",
            List.of(news), List.of(searchRun)).worthTelling());

        var fetched = tool("web_fetch", "[E1] 页面标题\n来源：doc-1\n字符数：1234\n\n正文");
        var fetchedRun = new ToolRun("t-web_fetch", "web_fetch", ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("抓取成功，正文如下。",
            List.of(fetched), List.of(fetchedRun)).worthTelling());

        var notReady = tool("web_fetch", "抓取通道未就绪：WEBFETCH_PROVIDER 未配置");
        var notReadyRun = new ToolRun("t-web_fetch", "web_fetch", ToolStatus.FAILED, 0, 1, "未就绪");
        assertFalse(ActionGrounding.check("抓取通道未就绪。",
            List.of(notReady), List.of(notReadyRun)).worthTelling());

        var suspect = tool("web_fetch", "⚠️ 正文可疑：疑似反爬页\n[E1] ...");
        assertFalse(ActionGrounding.check("正文可疑：疑似反爬页。",
            List.of(suspect), List.of(fetchedRun)).worthTelling());
    }

    /** “未知的任务 id”“没有找到该记忆”也要有对应工具结果。 */
    @Test
    void unknownTaskIdAndMissingMemoryNeedEvidence() {
        assertTrue(ActionGrounding.check("未知的任务 id：sch-nope。", NO_TOOLS, List.of())
            .worthTelling());
        assertTrue(ActionGrounding.check("未知任务 id：sch-nope。", NO_TOOLS, List.of())
            .worthTelling());
        assertTrue(ActionGrounding.check("没有找到该记忆。", NO_TOOLS, List.of()).worthTelling());

        var cancelText = tool("schedule_cancel", "没有这个任务：sch-nope");
        var cancelRun = new ToolRun("t-schedule_cancel", "schedule_cancel",
            ToolStatus.FAILED, 0, 1, "没有这个任务");
        assertFalse(ActionGrounding.check("未知的任务 id：sch-nope。",
            List.of(cancelText), List.of(cancelRun)).worthTelling());

        var emptyList = tool("schedule_list", "还没有任何定时任务。");
        var listRun = new ToolRun("t-schedule_list", "schedule_list",
            ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("没有找到该任务。",
            List.of(emptyList), List.of(listRun)).worthTelling());

        var forgetText = tool("memory_forget",
            "没有找到 id 为 m-nope 的记忆。先用 memory_search 确认 id。");
        var forgetRun = new ToolRun("t-memory_forget", "memory_forget",
            ToolStatus.FAILED, 0, 1, "没有找到");
        assertFalse(ActionGrounding.check("没有找到该记忆。",
            List.of(forgetText), List.of(forgetRun)).worthTelling());

        var searchText = tool("memory_search",
            "没有匹配「m-nope」的记忆。可以换个关键词，或先问用户。");
        var searchRun = new ToolRun("t-memory_search", "memory_search",
            ToolStatus.OK, 1, 0, null);
        assertFalse(ActionGrounding.check("没有找到该记忆。",
            List.of(searchText), List.of(searchRun)).worthTelling());
    }

    /** 记忆/定时任务/刷新的工具式错误，同样要能匹配到对应工具结果。 */
    @Test
    void otherToolResultClaimsAreBackedByTheirTools() {
        var transcript = List.of(
            tool("memory_forget", "没有找到 id 为 m-nope 的记忆。先用 memory_search 确认 id。"),
            tool("schedule_cancel", "没有这个任务：sch-nope"),
            tool("refresh_data", "abc: 失败 — 非法的股票代码\n合计 0 成功 / 1 失败"));
        var runs = List.of(
            new ToolRun("t-memory_forget", "memory_forget", ToolStatus.FAILED, 0, 1, "没有找到"),
            new ToolRun("t-schedule_cancel", "schedule_cancel", ToolStatus.FAILED, 0, 1, "没有这个任务"),
            new ToolRun("t-refresh_data", "refresh_data", ToolStatus.PARTIAL, 0, 1, "abc 失败"));

        assertFalse(ActionGrounding.check("未知的记忆 id：m-nope。", transcript, runs).worthTelling());
        assertFalse(ActionGrounding.check("没有这个任务：sch-nope。", transcript, runs).worthTelling());
        assertFalse(ActionGrounding.check("非法的股票代码：abc。", transcript, runs).worthTelling());
    }

    /** 普通解释、条件句、拒绝编造，不能判成"声称工具结果"。 */
    @Test
    void explanatoryResultPhrasesAreNotFlagged() {
        assertFalse(ActionGrounding.check("abc 不是合法股票代码，需要 6 位数字。", NO_TOOLS, List.of())
            .worthTelling());
        assertFalse(ActionGrounding.check("如果代码不存在，工具会返回未知的股票代码。", NO_TOOLS, List.of())
            .worthTelling());
        assertFalse(ActionGrounding.check("我没有调用工具，不能编造工具返回原文：未知的股票代码。",
            NO_TOOLS, List.of()).worthTelling());
    }
}
