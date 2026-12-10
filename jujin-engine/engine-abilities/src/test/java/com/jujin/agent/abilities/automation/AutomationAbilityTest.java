package com.jujin.agent.abilities.automation;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 定时任务的写操作：缺参/解析失败/取消失败都必须是 FAILED，不是默认 OK。 */
class AutomationAbilityTest {

    private static final class Fake implements AutomationAbility.Schedules {
        String createResult = "已创建：晨报（id=sch-1）";
        boolean cancel = true;
        boolean pause = true;
        boolean resume = true;
        String seenAccountId;
        RunResult run = new RunResult(RunOutcome.STARTED, "已提交手动运行：sch-1");

        @Override public String create(String accountId, String name, String prompt, String cron) {
            seenAccountId = accountId;
            return createResult;
        }
        @Override public List<String> list(String accountId) {
            seenAccountId = accountId;
            return List.of();
        }
        @Override public boolean cancel(String accountId, String id) {
            seenAccountId = accountId;
            return cancel;
        }
        @Override public boolean pause(String accountId, String id) {
            seenAccountId = accountId;
            return pause;
        }
        @Override public boolean resume(String accountId, String id) {
            seenAccountId = accountId;
            return resume;
        }
        @Override public RunResult run(String accountId, String id) {
            seenAccountId = accountId;
            return run;
        }
    }

    private static Map<String, Tool> tools(Fake fake) {
        return new AutomationAbility(fake).toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
    }

    @Test
    void toolsPassRequestAccountToSchedules() throws Exception {
        var fake = new Fake();
        var tools = tools(fake);
        tools.get("schedule_create").invoke(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "0 9 * * 1-5"));
        assertEquals("local", fake.seenAccountId, "创建必须用 AbilityContext 的账户");

        tools.get("schedule_list").invoke(Map.of());
        assertEquals("local", fake.seenAccountId, "列表必须用 AbilityContext 的账户");

        tools.get("schedule_cancel").invoke(Map.of("id", "sch-1"));
        assertEquals("local", fake.seenAccountId, "取消必须用 AbilityContext 的账户");
    }

    @Test
    void createMissingArgsIsFailed() throws Exception {
        var r = tools(new Fake()).get("schedule_create")
            .invoke(Map.of("name", "晨报"));
        assertEquals(ToolStatus.FAILED, r.status());
    }

    @Test
    void createCronFailureIsFailed() throws Exception {
        var fake = new Fake();
        fake.createResult = "cron 无法解析或不会有下一次触发：bad\n**没有创建任何任务**。";
        var r = tools(fake).get("schedule_create").invoke(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "bad"));
        assertEquals(ToolStatus.FAILED, r.status());
    }

    @Test
    void createSuccessIsOk() throws Exception {
        var r = tools(new Fake()).get("schedule_create").invoke(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "0 9 * * 1-5"));
        assertEquals(ToolStatus.OK, r.status());
    }

    @Test
    void cancelMissingOrNotFoundIsFailed_andSuccessIsOk() throws Exception {
        var fake = new Fake();
        var cancel = tools(fake).get("schedule_cancel");
        assertEquals(ToolStatus.FAILED, cancel.invoke(Map.of()).status());
        fake.cancel = false;
        assertEquals(ToolStatus.FAILED,
            cancel.invoke(Map.of("id", "sch-nope")).status());
        fake.cancel = true;
        assertEquals(ToolStatus.OK, cancel.invoke(Map.of("id", "sch-1")).status());
    }

    // ── schedule_set_enabled ─────────────────────────────────

    @Test
    void setEnabledPauseSuccessMissingAndFailureAreDistinguished() throws Exception {
        var fake = new Fake();
        var set = tools(fake).get("schedule_set_enabled");

        assertEquals(ToolStatus.FAILED, set.invoke(Map.of()).status(), "缺 id 必须失败");
        assertEquals(ToolStatus.FAILED, set.invoke(Map.of("id", "  ", "enabled", false)).status());
        assertEquals(ToolStatus.FAILED, set.invoke(Map.of("id", "sch-1")).status(), "缺 enabled 必须失败");

        fake.pause = false;
        var missing = set.invoke(Map.of("id", "sch-nope", "enabled", false));
        assertEquals(ToolStatus.FAILED, missing.status(), missing.text());
        assertTrue(missing.text().contains("没有这个任务或暂停失败"), missing.text());

        fake.pause = true;
        var ok = set.invoke(Map.of("id", "sch-1", "enabled", false));
        assertEquals(ToolStatus.OK, ok.status(), ok.text());
        assertTrue(ok.text().contains("已暂停"), ok.text());
        assertTrue(ok.text().contains("schedule_set_enabled(enabled=true)"), "要告诉用户如何恢复: " + ok.text());
        assertEquals("local", fake.seenAccountId, "暂停必须用 AbilityContext 的账户");
        assertEquals(Sensitivity.WRITE, set.sensitivity(), "暂停改状态，必须进审批");
    }

    // ── schedule_run ─────────────────────────────────────────

    @Test
    void runMissingIdIsFailed() throws Exception {
        var r = tools(new Fake()).get("schedule_run").invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
    }

    @Test
    void runAcceptedIsOkAndRejectedIsFailed() throws Exception {
        var fake = new Fake();
        var run = tools(fake).get("schedule_run");

        var ok = run.invoke(Map.of("id", "sch-1"));
        assertEquals(ToolStatus.OK, ok.status(), ok.text());
        assertTrue(ok.text().contains("已提交"), ok.text());
        assertEquals("local", fake.seenAccountId, "手动运行必须用 AbilityContext 的账户");
        assertEquals(Sensitivity.WRITE, run.sensitivity());
        assertEquals(CostTier.HEAVY, run.costTier(), "会跑一轮完整分析，属于高成本");

        fake.run = new AutomationAbility.Schedules.RunResult(
            AutomationAbility.Schedules.RunOutcome.BUSY, "任务已在手动运行：sch-1");
        var busy = run.invoke(Map.of("id", "sch-1"));
        assertEquals(ToolStatus.FAILED, busy.status(), busy.text());
        assertTrue(busy.text().contains("已在手动运行"), busy.text());
    }

    @Test
    void setEnabledResumeSuccessMissingAndCronFailureAreDistinguished() throws Exception {
        var fake = new Fake();
        var set = tools(fake).get("schedule_set_enabled");

        assertEquals(ToolStatus.FAILED, set.invoke(Map.of()).status(), "缺 id 必须失败");

        fake.resume = false;
        var missing = set.invoke(Map.of("id", "sch-nope", "enabled", true));
        assertEquals(ToolStatus.FAILED, missing.status(), missing.text());
        assertTrue(missing.text().contains("无法排期"), "要说明 cron 无法排期这一可能: " + missing.text());

        fake.resume = true;
        var ok = set.invoke(Map.of("id", "sch-1", "enabled", true));
        assertEquals(ToolStatus.OK, ok.status(), ok.text());
        assertTrue(ok.text().contains("已恢复"), ok.text());
        assertEquals("local", fake.seenAccountId);
        assertEquals(Sensitivity.WRITE, set.sensitivity());
    }
}
