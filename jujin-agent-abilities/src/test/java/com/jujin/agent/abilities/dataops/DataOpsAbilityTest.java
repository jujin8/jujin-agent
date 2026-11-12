package com.jujin.agent.abilities.dataops;

import com.jujin.agent.abilities.support.dataops.DataRefreshService;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 批量工具的 status 透传：refresh_data / recompute_factors 的 PARTIAL 不能被压成 OK。 */
class DataOpsAbilityTest {

    private static final class Fake extends DataRefreshService {
        Fake() { super(null, null); }

        @Override public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays) {
            return ToolResult.counts("合计 2 成功 / 1 失败", 2, 1);
        }

        @Override public ToolResult recomputeFactorsResult(String from, String to) {
            return ToolResult.counts("1 个因子被跳过", 2, 1);
        }
    }

    private static Map<String, Tool> tools() {
        return new DataOpsAbility(new Fake(), null, null)
            .toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
    }

    @Test
    void refreshPartialIsPropagated() throws Exception {
        var r = tools().get("refresh_data").invokeResult(Map.of("kind", "quote"));
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals(2, r.succeeded());
        assertEquals(1, r.failed());
    }

    @Test
    void recomputePartialIsPropagated() throws Exception {
        var r = tools().get("recompute_factors").invokeResult(Map.of());
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals(2, r.succeeded());
        assertEquals(1, r.failed());
    }
}
