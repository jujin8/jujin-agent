package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.abilities.backtest.BacktestAbility;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `/api/abilities` —— 客户端从这里知道"agent 会什么"。
 *
 * <p>为什么必须由服务端给：Web 与 TUI 都要展示能力与工具，各自推导必然漂移。
 */
class AbilityRoutesTest {

    private static final class FakeCtx {
        final Map<String, String> pathVars = new HashMap<>();
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathVars.get((String) a[0]));
                    case "sendJson" -> { json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]); yield null; }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> t) {
            if (t == boolean.class) return false;
            if (t == int.class) return 0;
            if (t == long.class) return 0L;
            if (t == Optional.class) return Optional.empty();
            return null;
        }
    }

    private static AbilityCatalog catalog() {
        return new AbilityCatalog(List.of(new BacktestAbility(List.of())));
    }

    @Test
    void listsAbilitiesWithTools() throws Exception {
        var ctx = new FakeCtx();
        new AbilityHandlers.ListAbilities(catalog()).handle(ctx.proxy());

        assertNotNull(ctx.json);
        assertTrue(ctx.json.contains("\"abilityCount\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"id\":\"backtest\""), ctx.json);
        assertTrue(ctx.json.contains("list_strategies"), ctx.json);
        assertTrue(ctx.json.contains("aigu_signal_study"), ctx.json);
        // 副作用与成本都给出 —— 前端据此标"会改东西/会花钱"
        assertTrue(ctx.json.contains("\"sensitivity\":\"READ\""), ctx.json);
        assertTrue(ctx.json.contains("\"mayNeedApproval\":false"), ctx.json);
    }

    /** 回测里只有 `cancel_task` 是写操作，必须出现在审批清单；其余只读工具不进。 */
    @Test
    void cancelBacktestIsTheOnlyApprovalTool() throws Exception {
        var ctx = new FakeCtx();
        new AbilityHandlers.ListAbilities(catalog()).handle(ctx.proxy());
        assertTrue(ctx.json.contains("\"approvalRequired\":[\"cancel_task\"]"), ctx.json);
        assertTrue(ctx.json.contains("\"sensitivity\":\"WRITE\""), ctx.json);
    }

    @Test
    void unknownAbilitySaysWhichExist() throws Exception {
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "nope");
        var ex = assertThrows(RuntimeException.class,
            () -> new AbilityHandlers.AbilityTools(catalog()).handle(ctx.proxy()));
        assertTrue(String.valueOf(ex.getMessage()).contains("未知能力")
            || String.valueOf(ex.getCause()).contains("未知能力"),
            String.valueOf(ex.getMessage()));
    }

    @Test
    void abilityToolsReturnsSchema() throws Exception {
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "backtest");
        new AbilityHandlers.AbilityTools(catalog()).handle(ctx.proxy());
        assertTrue(ctx.json.contains("\"schema\""), ctx.json);
        assertTrue(ctx.json.contains("list_strategies"), ctx.json);
    }
}
