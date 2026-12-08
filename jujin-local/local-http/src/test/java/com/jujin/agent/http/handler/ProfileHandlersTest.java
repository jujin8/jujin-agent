package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.adapters.profile.UserProfileStore;
import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.agent.http.support.ApiException;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code PUT /api/profile} —— 画像写入的参数校验与账户归属。
 *
 * <p>重点不是"能不能存"，而是**传错值会不会静默改数据**：
 * 该接口曾经把非法枚举吃成默认值并返回 {@code 200 success}，
 * 而画像会影响选股口径（{@code StrategyPlugin} / {@code ScoreSlot}）。
 */
class ProfileHandlersTest {

    private static final String ACC = "local";

    private static void handle(RouteHandler handler, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx);
            return null;
        });
    }

    /** 只实现 handler 用到的那几个方法，其余走默认值。 */
    private static final class FakeCtx {
        final Map<String, Object> body;
        final Map<String, String> query = new HashMap<>();
        Integer status;
        String json;

        FakeCtx(Map<String, Object> body) { this.body = body; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "bodyAsJson" -> body;
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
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

    private static ProfileHandlers.PutProfile handler(Path dir) {
        return new ProfileHandlers.PutProfile(new UserProfileStore(dir),
            new RequestAccounts(new AccountStore(dir)));
    }

    /** 传了枚举里没有的值 —— 必须 400，且把可选值告诉调用方。 */
    @Test
    void rejectsUnknownEnumValue(@TempDir Path dir) {
        var ctx = new FakeCtx(Map.of("riskTolerance", "MODERATE"));

        var ex = assertThrows(ApiException.class, () -> handle(handler(dir), ctx.proxy()));

        assertEquals(400, ex.status(), "非法枚举应报 400 而不是静默兜底");
        assertTrue(ex.getMessage().contains("MODERATE"), "错误信息应回显收到的值: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("CONSERVATIVE"), "错误信息应列出可选值: " + ex.getMessage());
        assertNull(ctx.status, "不应向客户端返回成功响应");
    }

    /** 没传字段仍然用默认值 —— 合法路径不能被上面的严格化误伤。 */
    @Test
    void defaultsWhenFieldAbsent(@TempDir Path dir) throws Exception {
        var ctx = new FakeCtx(Map.of());

        handle(handler(dir), ctx.proxy());

        assertEquals(200, ctx.status);
        var saved = new UserProfileStore(dir).load("local");
        assertTrue(saved.isPresent(), "画像应归属当前账户 local");
        assertEquals("CONSERVATIVE", saved.get().riskTolerance().name(), "缺省字段用默认值");
    }

    /** 大小写不敏感（旧实现用默认 Locale 的 toUpperCase，在土耳其语区域会出问题）。 */
    @Test
    void enumValueIsCaseInsensitive(@TempDir Path dir) throws Exception {
        var ctx = new FakeCtx(Map.of("riskTolerance", "balanced"));

        handle(handler(dir), ctx.proxy());

        assertEquals(200, ctx.status);
        assertEquals("BALANCED", new UserProfileStore(dir).load("local").orElseThrow()
            .riskTolerance().name());
    }

    /** body 里传别的 userId 不能跨账户写。 */
    @Test
    void rejectsForeignUserIdInBody(@TempDir Path dir) {
        var ctx = new FakeCtx(Map.of("userId", "family", "riskTolerance", "BALANCED"));

        var ex = assertThrows(ApiException.class, () -> handle(handler(dir), ctx.proxy()));

        assertEquals(400, ex.status());
        assertTrue(ex.getMessage().contains("userId"), ex.getMessage());
        assertNull(ctx.status, "不应写入任何画像");
    }

    /** 画像落在 accounts/<当前账户>/ 下，不是字面量账户名。 */
    @Test
    void profileGoesToCurrentAccountDir(@TempDir Path dir) throws Exception {
        handle(handler(dir), new FakeCtx(Map.of()).proxy());

        assertTrue(Files.exists(dir.resolve("accounts/local/profile.json")),
            "画像应在 accounts/local/profile.json，实际: "
                + Files.walk(dir).filter(Files::isRegularFile).toList());
    }
}
