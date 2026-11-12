package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;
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
}
