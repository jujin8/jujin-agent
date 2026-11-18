package com.jujin.agent.web.handler;

import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.db.FileRunStore;
import com.jujin.agent.web.openapi.ApiContracts;
import com.jujin.agent.web.openapi.Schema;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * schema 与真实 handler 响应的一致性抽样。
 *
 * <p>契约不是"写一份好看的 JSON"：这里直接调用 handler，拿真实 JSON 反向校验
 * required/类型/数组元素。RunView / ChatAccepted / BatchStatus 是三种典型形状，
 * 覆盖"全字段"、"可选字段"、"列表嵌套"三种情况。
 */
class ApiSchemaConformanceTest {

    private static final class FakeCtx {
        final String pathValue;
        Integer status;
        String json;

        FakeCtx(String pathValue) { this.pathValue = pathValue; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathValue);
                    case "queryParam" -> Optional.empty();
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    @Test
    void runViewMatchesActualGetRunResponse(@TempDir Path home) throws Exception {
        var runs = new FileRunStore(home);
        var run = runs.create("diagnosis.full", "acc-a", "测试 run");
        var ctx = new FakeCtx(run.id().value());

        RequestContext.run(RequestAccount.local("acc-a"), () -> {
            try {
                new RunHandlers.GetRun(runs, new RequestAccounts(null)).handle(ctx.proxy());
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        assertEquals(200, ctx.status);
        validate("RunView", JsonUtils.parseObject(ctx.json).toMap());
    }

    @Test
    void chatAcceptedMatchesActualResponseBody() {
        var body = ChatHandlers.acceptedBody("queued(2)", "s1", "/api/sessions/");
        validate("ChatAccepted", body);
        var plain = ChatHandlers.acceptedBody(null, "s1", "/api/sessions/");
        validate("ChatAccepted", plain);
    }

    @Test
    void batchStatusMatchesActualResponse(@TempDir Path home) throws Exception {
        var service = new BatchScoringService(home, null, null, List.of());
        var ctx = new FakeCtx(null);
        new AnalysisBatchRunHandlers.BatchStatus(service).handle(ctx.proxy());

        assertEquals(200, ctx.status);
        validate("BatchStatus", JsonUtils.parseObject(ctx.json).toMap());
    }

    // ── 最小 JSON Schema 校验器 ─────────────────────────────

    private static void validate(String component, Object value) {
        validate(schema(component), value, component);
    }

    private static Schema schema(String name) {
        var s = ApiContracts.components().get(name);
        assertNotNull(s, "components 缺少 schema: " + name);
        return s;
    }

    private static void validate(Schema schema, Object value, String path) {
        switch (schema) {
            case Schema.Ref r -> validate(schema(r.name()), value, path);
            case Schema.Nullable n -> {
                if (value != null) validate(n.inner(), value, path);
            }
            case Schema.Value v -> {
                switch (v.type()) {
                    case "string" -> assertTrue(value instanceof String,
                        path + " 必须是 string，实际 " + typeOf(value));
                    case "integer" -> assertTrue(value instanceof Number
                            && ((Number) value).doubleValue() == Math.rint(((Number) value).doubleValue()),
                        path + " 必须是 integer，实际 " + value);
                    case "number" -> assertTrue(value instanceof Number,
                        path + " 必须是 number，实际 " + typeOf(value));
                    case "boolean" -> assertTrue(value instanceof Boolean,
                        path + " 必须是 boolean，实际 " + typeOf(value));
                    default -> { }
                }
                if (!v.enumValues().isEmpty()) {
                    assertTrue(v.enumValues().contains(String.valueOf(value)),
                        path + " 必须是枚举 " + v.enumValues() + "，实际 " + value);
                }
            }
            case Schema.ArrayOf a -> {
                assertTrue(value instanceof List, path + " 必须是数组，实际 " + typeOf(value));
                int i = 0;
                for (Object item : (List<?>) value) validate(a.items(), item, path + "[" + i++ + "]");
            }
            case Schema.ObjectOf o -> {
                assertTrue(value instanceof Map, path + " 必须是对象，实际 " + typeOf(value));
                var map = (Map<?, ?>) value;
                for (String required : o.required()) {
                    assertTrue(map.containsKey(required), path + " 缺少必填字段 " + required);
                }
                for (var e : o.properties().entrySet()) {
                    if (map.containsKey(e.getKey())) {
                        validate(e.getValue(), map.get(e.getKey()), path + "." + e.getKey());
                    }
                }
            }
            case Schema.Freeform ignored -> { }
        }
    }

    private static String typeOf(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName();
    }
}
