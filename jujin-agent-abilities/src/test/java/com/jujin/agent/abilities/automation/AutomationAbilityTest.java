package com.jujin.agent.abilities.automation;

import com.jujin.agent.runtime.core.ToolStatus;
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
        String seenAccountId;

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
    }

    private static Map<String, Tool> tools(Fake fake) {
        return new AutomationAbility(fake).toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
    }

    @Test
    void toolsPassRequestAccountToSchedules() throws Exception {
        var fake = new Fake();
        var tools = tools(fake);
        tools.get("schedule_create").invokeResult(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "0 9 * * 1-5"));
        assertEquals("local", fake.seenAccountId, "创建必须用 AbilityContext 的账户");

        tools.get("schedule_list").invoke(Map.of());
        assertEquals("local", fake.seenAccountId, "列表必须用 AbilityContext 的账户");

        tools.get("schedule_cancel").invokeResult(Map.of("id", "sch-1"));
        assertEquals("local", fake.seenAccountId, "取消必须用 AbilityContext 的账户");
    }

    @Test
    void createMissingArgsIsFailed() throws Exception {
        var r = tools(new Fake()).get("schedule_create")
            .invokeResult(Map.of("name", "晨报"));
        assertEquals(ToolStatus.FAILED, r.status());
    }

    @Test
    void createCronFailureIsFailed() throws Exception {
        var fake = new Fake();
        fake.createResult = "cron 无法解析或不会有下一次触发：bad\n**没有创建任何任务**。";
        var r = tools(fake).get("schedule_create").invokeResult(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "bad"));
        assertEquals(ToolStatus.FAILED, r.status());
    }

    @Test
    void createSuccessIsOk() throws Exception {
        var r = tools(new Fake()).get("schedule_create").invokeResult(Map.of(
            "name", "晨报", "prompt", "分析 600519", "cron", "0 9 * * 1-5"));
        assertEquals(ToolStatus.OK, r.status());
    }

    @Test
    void cancelMissingOrNotFoundIsFailed_andSuccessIsOk() throws Exception {
        var fake = new Fake();
        var cancel = tools(fake).get("schedule_cancel");
        assertEquals(ToolStatus.FAILED, cancel.invokeResult(Map.of()).status());
        fake.cancel = false;
        assertEquals(ToolStatus.FAILED,
            cancel.invokeResult(Map.of("id", "sch-nope")).status());
        fake.cancel = true;
        assertEquals(ToolStatus.OK, cancel.invokeResult(Map.of("id", "sch-1")).status());
    }
}
