package com.jujin.agent.web.handler;

import com.jujin.agent.app.settings.ApiKeyStore;
import com.jujin.agent.web.dto.SettingsViews;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设置页的密钥录入接口。
 *
 * <p>只做三件事：读状态（掩码 + 来源）、写 config.json（白名单）、说清"要重启"。
 * **明文只在请求体里出现一次**：响应、日志、异常信息都不回传。
 */
public final class SettingsHandlers {

    private SettingsHandlers() {}

    /** `GET /api/settings/keys` —— 所有密钥的配置状态（不含明文）。 */
    public static final class ListKeys implements RouteHandler {
        private final ApiKeyStore store;

        @Inject
        public ListKeys(ApiKeyStore store) { this.store = store; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, view(store.status()));
        }
    }

    /**
     * `PUT /api/settings/keys` —— 保存/清除密钥。
     *
     * <p>body：{@code {"values":{"LLM_API_KEY":"..."},"clear":["WEBFETCH_API_KEY"]}}；
     * `values` 里的空串表示"不改"，删除必须显式放在 `clear`。
     */
    public static final class SaveKeys implements RouteHandler {
        private final ApiKeyStore store;

        @Inject
        public SaveKeys(ApiKeyStore store) { this.store = store; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                ctx.sendJson(400, Map.of("error", "需要 JSON 请求体"));
                return;
            }
            var values = new LinkedHashMap<String, String>();
            Object rawValues = body.get("values");
            // bodyAsJson(Map.class) 只保证外层是 Map，嵌套对象仍是 JsonObject
            if (rawValues instanceof JsonObject jo) rawValues = jo.toMap();
            if (rawValues instanceof Map<?, ?> m) {
                for (var e : m.entrySet()) {
                    if (!(e.getKey() instanceof String key)) {
                        ctx.sendJson(400, Map.of("error", "values 的键必须是字符串"));
                        return;
                    }
                    if (e.getValue() != null && !(e.getValue() instanceof String)) {
                        ctx.sendJson(400, Map.of("error", key + " 的值必须是字符串"));
                        return;
                    }
                    values.put(key, e.getValue() == null ? "" : (String) e.getValue());
                }
            } else if (rawValues != null) {
                ctx.sendJson(400, Map.of("error", "values 必须是对象"));
                return;
            }

            List<String> clear = new ArrayList<>();
            Object rawClear = body.get("clear");
            if (rawClear instanceof JsonArray ja) {
                for (int i = 0; i < ja.size(); i++) {
                    String s = ja.getString(i);
                    if (s == null) {
                        ctx.sendJson(400, Map.of("error", "clear 只能包含键名"));
                        return;
                    }
                    clear.add(s);
                }
            } else if (rawClear instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof String s) clear.add(s);
                    else {
                        ctx.sendJson(400, Map.of("error", "clear 只能包含键名"));
                        return;
                    }
                }
            } else if (rawClear != null) {
                ctx.sendJson(400, Map.of("error", "clear 必须是字符串数组"));
                return;
            }

            try {
                var snapshot = store.save(values, clear);
                ctx.sendJson(200, new SettingsViews.KeysSaved(true,
                    snapshot.restartRequired(), snapshot.configPath(), fields(snapshot)));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (IllegalStateException e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    private static SettingsViews.KeyStatus view(ApiKeyStore.Snapshot s) {
        return new SettingsViews.KeyStatus(s.configPath(), s.restartRequired(), fields(s));
    }

    private static List<SettingsViews.KeyField> fields(ApiKeyStore.Snapshot s) {
        return s.fields().stream()
            .map(f -> new SettingsViews.KeyField(f.key(), f.label(), f.usage(), f.requiredFor(),
                f.hint(), f.configured(), f.source(), f.masked()))
            .toList();
    }
}
