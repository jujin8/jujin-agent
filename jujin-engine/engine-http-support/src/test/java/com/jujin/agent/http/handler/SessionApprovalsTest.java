package com.jujin.agent.http.handler;

import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.http.support.ApiException;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code POST /api/sessions/{id}/approvals} —— 人在环（HITL）的唯一入口。
 *
 * <p>为什么现在就把契约钉死：全仓**没有任何调用方**（前端只有一行"等待你的答复"的文案，
 * 没有授权按钮；CLI 也没有）。等前端来对接时，这个端点的行为必须已经明确 ——
 * 否则"授权到底授了什么"会在联调现场被临时发明一遍。
 *
 * <p>它也是 {@code ApprovalPolicy.withGrants} 的**唯一数据来源**：
 * 这里写进 grants 的工具，agent 下一轮才会被放行。
 */
class SessionApprovalsTest {

    private static final String ACC = "local";

    private static SessionKey key(String sid) { return SessionKey.of(ACC, sid); }

    private static void handle(SessionApprovalHandlers.Approvals handler, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> { handler.handle(ctx); return null; });
    }

    private static final class FakeCtx {
        final String sessionId;
        final Map<String, Object> body;
        final Map<String, String> pathVars = new HashMap<>();
        Integer status;
        String json;

        FakeCtx(String sessionId, Map<String, Object> body) {
            this.sessionId = sessionId;
            this.body = body;
            pathVars.put("id", sessionId);
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathVars.get((String) a[0]));
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static SessionApprovalHandlers.Approvals handler(ApprovalGrants grants) {
        return new SessionApprovalHandlers.Approvals(grants);
    }

    /** granted=true → 记入会话授权表；响应回显当前已授权清单。 */
    @Test
    void grantRecordsToolAndEchoesList() throws Exception {
        var grants = new ApprovalGrants();
        var ctx = new FakeCtx("s1", Map.of("tool", "web_fetch", "granted", true));

        handle(handler(grants), ctx.proxy());

        assertEquals(200, ctx.status);
        assertTrue(grants.isGranted(key("s1"), "web_fetch"), "授权必须落到会话授权表里");
        assertTrue(ctx.json.contains("web_fetch"), "响应应回显已授权工具: " + ctx.json);
    }

    /** granted=false → 撤销；再次授权/撤销必须幂等。 */
    @Test
    void revokeRemovesGrant() throws Exception {
        var grants = new ApprovalGrants();
        grants.grant(key("s1"), "web_fetch");

        handle(handler(grants),
            new FakeCtx("s1", Map.of("tool", "web_fetch", "granted", false)).proxy());

        assertFalse(grants.isGranted(key("s1"), "web_fetch"), "撤销后不得再放行");
    }

    /** 授权按会话隔离 —— 一个会话的同意不能泄漏给另一个。 */
    @Test
    void grantsAreScopedPerSession() throws Exception {
        var grants = new ApprovalGrants();

        handle(handler(grants),
            new FakeCtx("s1", Map.of("tool", "web_fetch", "granted", true)).proxy());

        assertTrue(grants.isGranted(key("s1"), "web_fetch"));
        assertFalse(grants.isGranted(key("s2"), "web_fetch"), "授权不得跨会话泄漏");
    }

    /** 缺 tool 必须 400 —— 否则会写进一条空名字的授权，永不过期地放行"空工具"。 */
    @Test
    void missingToolIsRejected() {
        var ctx = new FakeCtx("s1", Map.of("granted", true));

        var ex = assertThrows(ApiException.class, () -> handle(handler(new ApprovalGrants()), ctx.proxy()));

        assertEquals(400, ex.status());
        assertNull(ctx.status, "不应返回成功响应");
    }

    /** 缺会话 id 必须 400（不能用空 sessionId 当分区键）。 */
    @Test
    void missingSessionIdIsRejected() {
        var ctx = new FakeCtx("", Map.of("tool", "web_fetch", "granted", true));

        var ex = assertThrows(ApiException.class, () -> handle(handler(new ApprovalGrants()), ctx.proxy()));

        assertEquals(400, ex.status());
    }
}
