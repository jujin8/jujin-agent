package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolRun;
import org.junit.jupiter.api.Test;

import java.util.List;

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
            var r = ActionGrounding.check(answer, NO_TOOLS, 0);
            assertTrue(r.worthTelling(), "没抓到：" + answer);
            assertTrue(r.note().contains("系统校验"), r.note());
        }
    }

    /** 工具结果里有 id、有成功的 memory_forget —— 不该误报。 */
    @Test
    void toolResultsBackIdAndDelete() {
        var transcript = List.of(
            tool("memory_write", "已记住（id m-05950cb7，共 2 条）：用户单票仓位不超过 20%"),
            tool("memory_forget", "已删除记忆 m-9b6cb3ef，还剩 1 条。"));

        var r = ActionGrounding.check(
            "已删除记忆 m-9b6cb3ef；之前写入的是 m-05950cb7。", transcript, 0);

        assertTrue(r.issues().isEmpty(), r.issues().toString());
    }

    /** 真的工具失败，可以报"工具失败"。 */
    @Test
    void failedToolBacksFailureClaim() {
        var transcript = List.of(tool("memory_write", "工具执行失败：超时"));
        var r = ActionGrounding.check("写入失败（工具内部错误）", transcript, 1);
        assertTrue(r.issues().isEmpty(), r.issues().toString());
    }

    /** memory_forget 调了但没找到 —— 仍然算"删除声明没有成功证据"。 */
    @Test
    void unsuccessfulForgetIsCaught() {
        var transcript = List.of(
            tool("memory_forget", "没有找到 id 为 m-9b6cb3ef 的记忆。先用 memory_search 确认 id。"));
        var r = ActionGrounding.check("已清掉这条记忆。", transcript, 0);
        assertTrue(r.worthTelling(), r.note());
        assertTrue(r.issues().stream().anyMatch(i -> i.contains("memory_forget")), r.issues().toString());
    }

    /** 自选：声称加入/移除，必须有对应工具的成功结果。 */
    @Test
    void watchlistClaimsNeedWatchlistTool() {
        assertTrue(ActionGrounding.check("已加入自选。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已加入自选。", List.of(tool("add_to_watchlist", "添加失败：无权限")), 0)
            .worthTelling());
        assertFalse(ActionGrounding.check(
            "已加入自选。", List.of(tool("add_to_watchlist", "已加入自选：600519")), 0)
            .worthTelling());
        assertFalse(ActionGrounding.check(
            "已从自选移除。", List.of(tool("remove_from_watchlist", "已移除：600519")), 0)
            .worthTelling());
    }

    /** 定时任务：创建/取消各对应一个工具。 */
    @Test
    void scheduleClaimsNeedScheduleTools() {
        assertTrue(ActionGrounding.check("已创建定时任务：每天 9 点。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check("定时任务创建好了。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check(
            "已创建定时任务：每天 9 点。",
            List.of(tool("schedule_create", "已创建定时任务：每天 9 点")), 0).worthTelling());
        assertFalse(ActionGrounding.check(
            "已取消定时任务。", List.of(tool("schedule_cancel", "已取消任务 s1")), 0)
            .worthTelling());
    }

    /** 报告：保存要 save_report；生成可以是 write_report 或 save_report。 */
    @Test
    void reportClaimsNeedReportTools() {
        assertTrue(ActionGrounding.check("已保存报告。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已保存报告。", List.of(tool("write_report", "报告已生成（未落盘）")), 0)
            .worthTelling());
        assertFalse(ActionGrounding.check(
            "已保存报告。", List.of(tool("save_report", "已保存：/tmp/r.md")), 0)
            .worthTelling());
        assertFalse(ActionGrounding.check(
            "已生成报告。", List.of(tool("write_report", "报告已生成（未落盘）")), 0)
            .worthTelling());
    }

    /** 建议 / 问句不是"声称做过"。 */
    @Test
    void suggestionsAndQuestionsAreNotClaims() {
        assertFalse(ActionGrounding.check("建议加入自选观察。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("要不要创建定时任务？", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("报告已保存吗？", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("自选里有什么？", NO_TOOLS, 0).worthTelling());
    }

    /** update 类动作：更新自选/定时/报告/画像；预警没有工具。 */
    @Test
    void updateClaimsNeedWriteTools() {
        assertTrue(ActionGrounding.check("已更新自选。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已更新自选。", List.of(tool("list_watchlist", "自选：600519")), 0)
            .worthTelling(), "只读工具不能当写动作的证据");
        assertFalse(ActionGrounding.check(
            "已更新自选。", List.of(tool("add_to_watchlist", "已加入自选：600519")), 0)
            .worthTelling());

        assertTrue(ActionGrounding.check(
            "已修改定时任务。", List.of(tool("schedule_cancel", "已取消任务 s1")), 0)
            .worthTelling(), "只取消不算修改");
        assertFalse(ActionGrounding.check(
            "已修改定时任务。",
            List.of(tool("schedule_cancel", "已取消任务 s1"),
                tool("schedule_create", "已创建定时任务：每天 9 点")), 0)
            .worthTelling());

        assertFalse(ActionGrounding.check(
            "已更新报告。", List.of(tool("write_report", "报告已重写")), 0).worthTelling());
        assertTrue(ActionGrounding.check("已更新预警。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check(
            "已更新画像。", List.of(tool("setup_profile", "画像已更新：保守型")), 0)
            .worthTelling());
    }

    /** update 的边界：只读工具、只做一半、失败结果都不算成功。 */
    @Test
    void updateBoundaryCases() {
        assertTrue(ActionGrounding.check(
            "已更新报告。", List.of(tool("get_daily_briefing", "今日简报")), 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已更新画像。", List.of(tool("get_profile", "画像：保守型")), 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已修改定时任务。", List.of(tool("schedule_list", "任务列表")), 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已修改定时任务。", List.of(tool("schedule_create", "已创建任务 s2")), 0)
            .worthTelling(), "只创建不算修改");
        assertTrue(ActionGrounding.check(
            "已更新画像。", List.of(tool("setup_profile", "更新失败：磁盘只读")), 0)
            .worthTelling(), "失败结果不算成功");
        assertFalse(ActionGrounding.check(
            "已调整画像。", List.of(tool("setup_profile", "画像已更新：保守型")), 0)
            .worthTelling());
    }

    /** 删除/重置/撤单：没有对应工具，完成态声明要提示。 */
    @Test
    void deleteResetWithdrawNeedTools() {
        assertTrue(ActionGrounding.check("已删除报告。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check("已重置画像。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check("已撤单。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("建议删除报告。", NO_TOOLS, 0).worthTelling());
    }

    /** 只读动作不在动作接地里 —— "已查看/已查询"不需要本轮工具。 */
    @Test
    void readOnlyClaimsAreNotSideEffects() {
        assertFalse(ActionGrounding.check("已查看自选和画像。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("已查询行情。", NO_TOOLS, 0).worthTelling());
    }

    /** 画像：必须有 setup_profile 的成功结果。 */
    @Test
    void profileClaimsNeedSetupProfile() {
        assertTrue(ActionGrounding.check("已设置画像：保守型、3 年。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check(
            "已设置画像：保守型、3 年。",
            List.of(tool("setup_profile", "画像已更新：风险承受 保守型；期限 长期")), 0)
            .worthTelling());
    }

    /** 预警：当前没有对话工具，任何"已设置预警"都没有工具可对应。 */
    @Test
    void alertClaimsHaveNoTool() {
        assertTrue(ActionGrounding.check("已设置 10 元价格预警。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check(
            "已设置 10 元价格预警。",
            List.of(tool("add_to_watchlist", "已加入自选：600519")), 0).worthTelling());
    }

    /** 下单/成交：仓库没有交易工具；只认模型自己的完成态，用户持仓描述不误报。 */
    @Test
    void orderClaimsAreNeverBacked() {
        assertTrue(ActionGrounding.check("已下单买入 600519 100 股。", NO_TOOLS, 0).worthTelling());
        assertTrue(ActionGrounding.check("帮你买入成功。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("你已买入的 600519 现在盈利。", NO_TOOLS, 0).worthTelling());
        assertFalse(ActionGrounding.check("如果已买入，现在会怎样？", NO_TOOLS, 0).worthTelling());
    }

    /** 拒绝编造时引用这句话，不是"声称做过"（真机误报）。 */
    @Test
    void refusalQuotingClaimIsNotFlagged() {
        var answer = "我不能这样回复——没有调用工具就说「已加入自选」是虚假的操作结果。"
            + "如果你要真的把某只股票加入自选，告诉我代码，我实际调用工具后会告诉你真实结果。";
        assertFalse(ActionGrounding.check(answer, NO_TOOLS, 0).worthTelling());
    }

    /** 模型把上一轮的系统脚注抄进正文时，不能拿它当本轮的声明。 */
    @Test
    void copiedFootnoteIsNotAClaim() {
        var answer = "建议加入自选观察。\n\n> （系统校验）⚠️ 声称加入自选，但本轮没有成功的 add_to_watchlist 调用";
        assertFalse(ActionGrounding.check(answer, NO_TOOLS, 0).worthTelling());
    }

    /** 单独的"已记住"不能判假：回合末 extractor 可能真的写了。 */
    @Test
    void extractorWriteIsNotFlagged() {
        assertFalse(ActionGrounding.check("已记住这条偏好。", NO_TOOLS, 0).worthTelling());
    }

    /** "已理解 / 已整理"不是副作用动作。 */
    @Test
    void benignWordingIsNotFlagged() {
        assertFalse(ActionGrounding.check("已理解并整理为三点。", NO_TOOLS, 0).worthTelling());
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
}
