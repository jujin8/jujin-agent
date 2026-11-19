package com.jujin.agent.web.handler;

import com.jujin.agent.app.settings.ApiKeyStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 设置页写密钥的入参形状：`bodyAsJson(Map.class)` 只保证外层是 Map，
 * 嵌套对象/数组仍是 JsonObject/JsonArray —— 曾经把 `{"values":{...}}` 误判成"不是对象"。
 */
class SettingsHandlersTest {

    @TempDir
    Path homeDir;

    private static final class FakeCtx {
        Object body;
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "pathVar" -> Optional.empty();
                    case "queryParam" -> Optional.empty();
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private ApiKeyStore store(Path config) {
        return new ApiKeyStore(config, k -> null, k -> null, k -> null);
    }

    @Test
    void savesValuesNestedAsJsonObject() throws Exception {
        Path config = homeDir.resolve("config.json");
        var ctx = new FakeCtx();
        ctx.body = Map.of("values",
            JsonUtils.parseObject("{\"LLM_API_KEY\":\"secret-key-123456\"}"));

        new SettingsHandlers.SaveKeys(store(config)).handle(ctx.proxy());

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(Files.readString(config).contains("\"LLM_API_KEY\": \"secret-key-123456\""),
            "值必须落到 config.json");
        assertFalse(ctx.json.contains("secret-key-123456"), "响应不能回传明文：" + ctx.json);
        assertTrue(ctx.json.contains("\"configured\":true"), ctx.json);
    }

    @Test
    void rejectsUnknownKeysWithoutWriting() throws Exception {
        Path config = homeDir.resolve("config.json");
        var ctx = new FakeCtx();
        ctx.body = Map.of("values", JsonUtils.parseObject("{\"FOO\":\"x\"}"));

        new SettingsHandlers.SaveKeys(store(config)).handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertFalse(Files.exists(config), "校验失败不落盘");
    }
}
