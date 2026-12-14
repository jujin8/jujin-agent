package com.jujin.agent.local.http.handler;

import com.jujin.agent.local.http.settings.ApiKeyStore;
import com.jujin.agent.llm.LlmHealthProbe;
import com.jujin.agent.local.http.dto.SettingsViews;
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
 * <p>只做三件事：读状态（掩码 + 来源）、写密钥（白名单）、说清"何时生效"。
 * **明文只在请求体里出现一次**：响应、日志、异常信息都不回传。
 *
 * <p>两种作用域：`global` 写 config.json（重启生效，cloud 下 409）；`account` 写当前账户
 * 的密钥（仅 LLM / 搜索 / 抓取三个键，保存立即生效，未配置回落 global）。
 */
public final class SettingsHandlers {

    private SettingsHandlers() {}

    /** `GET /api/settings/keys` —— 密钥 + LLM 模型/网关的配置状态（密钥不含明文）。 */
    public static final class ListKeys implements RouteHandler {
        private final ApiKeyStore store;

        @Inject
        public ListKeys(ApiKeyStore store) { this.store = store; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String account = currentAccount();
            var snapshot = store.status(account);
            ctx.sendJson(200, new SettingsViews.KeyStatus(
                snapshot.configPath(), account, store.isCloud(),
                snapshot.restartRequired(), fields(snapshot)));
        }
    }

    /**
     * `PUT /api/settings/keys` —— 保存/清除密钥与 LLM 模型/网关。
     *
     * <p>body：{@code {"values":{"LLM_API_KEY":"..."},"clear":["WEBFETCH_API_KEY"]}}；
     * `values` 里的空串表示"不改"，删除必须显式放在 `clear`。
     */
    public static final class SaveKeys implements RouteHandler {
        private final ApiKeyStore store;
        private final LlmHealthProbe healthProbe;

        /** 测试便捷构造：不接缓存失效。 */
        public SaveKeys(ApiKeyStore store) {
            this(store, null);
        }

        @Inject
        public SaveKeys(ApiKeyStore store, LlmHealthProbe healthProbe) {
            this.store = store;
            this.healthProbe = healthProbe;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                ctx.sendJson(400, error(400, "需要 JSON 请求体"));
                return;
            }
            Object rawScope = body.get("scope");
            String scope = rawScope == null ? "global" : String.valueOf(rawScope).trim();
            if (!scope.equals("global") && !scope.equals("account")) {
                ctx.sendJson(400, error(400, "scope 只能是 global 或 account"));
                return;
            }
            String account = currentAccount();
            if (scope.equals("account") && (account == null || account.isBlank())) {
                ctx.sendJson(400, error(400, "缺少账户上下文，无法保存账户配置"));
                return;
            }
            var values = new LinkedHashMap<String, String>();
            Object rawValues = body.get("values");
            // bodyAsJson(Map.class) 只保证外层是 Map，嵌套对象仍是 JsonObject
            if (rawValues instanceof JsonObject jo) rawValues = jo.toMap();
            if (rawValues instanceof Map<?, ?> m) {
                for (var e : m.entrySet()) {
                    if (!(e.getKey() instanceof String key)) {
                        ctx.sendJson(400, error(400, "values 的键必须是字符串"));
                        return;
                    }
                    if (e.getValue() != null && !(e.getValue() instanceof String)) {
                        ctx.sendJson(400, error(400, key + " 的值必须是字符串"));
                        return;
                    }
                    values.put(key, e.getValue() == null ? "" : (String) e.getValue());
                }
            } else if (rawValues != null) {
                ctx.sendJson(400, error(400, "values 必须是对象"));
                return;
            }

            List<String> clear = new ArrayList<>();
            Object rawClear = body.get("clear");
            if (rawClear instanceof JsonArray ja) {
                for (int i = 0; i < ja.size(); i++) {
                    String s = ja.getString(i);
                    if (s == null) {
                        ctx.sendJson(400, error(400, "clear 只能包含键名"));
                        return;
                    }
                    clear.add(s);
                }
            } else if (rawClear instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof String s) clear.add(s);
                    else {
                        ctx.sendJson(400, error(400, "clear 只能包含键名"));
                        return;
                    }
                }
            } else if (rawClear != null) {
                ctx.sendJson(400, error(400, "clear 必须是字符串数组"));
                return;
            }

            try {
                var snapshot = store.save(account, scope, values, clear);
                ctx.sendJson(200, new SettingsViews.KeysSaved(true,
                    !scope.equals("account") && snapshot.restartRequired(),
                    snapshot.configPath(), account, scope, fields(snapshot)));
            } catch (ApiKeyStore.GlobalWriteRejectedException e) {
                ctx.sendJson(409, error(409, e.getMessage()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, error(400, e.getMessage()));
            } catch (IllegalStateException e) {
                ctx.sendJson(500, error(500, e.getMessage()));
            } finally {
                // 账户级 LLM 配置保存/清除后，旧的 health/测试结果都不再可信。
                // 部分字段写入失败也要失效，避免页面继续显示旧状态；搜索/抓取 key
                // 的变化与模型健康无关，不白清验证结果。
                boolean llmChanged = values.keySet().stream().anyMatch(k -> k.startsWith("LLM_"))
                    || clear.stream().anyMatch(k -> k.startsWith("LLM_"));
                if (scope.equals("account") && account != null && !account.isBlank()
                    && llmChanged) {
                    if (healthProbe != null) healthProbe.invalidate(account);
                    // 验证结果按 key 指纹 + endpoint + models 分槽；保存新配置后
                    // 旧槽自然不再匹配，不需要清空 —— 否则 setup 刚测试通过再保存，
                    // 会立刻从“已验证”退回“未验证”。
                }
            }
        }
    }

    /** 当前请求账户；没有作用域（后台/测试直接调）返回 null。 */
    private static String currentAccount() {
        return com.jujin.agent.runtime.identity.RequestContext.current()
            .map(com.jujin.agent.runtime.identity.RequestAccount::accountId)
            .orElse(null);
    }

    private static List<SettingsViews.KeyField> fields(ApiKeyStore.Snapshot s) {
        return s.fields().stream()
            .map(f -> new SettingsViews.KeyField(f.key(), f.label(), f.usage(), f.requiredFor(),
                f.hint(), f.scope(), f.secret(), f.configured(), f.source(), f.value(),
                f.masked(), f.immediate()))
            .toList();
    }

    private static Map<String, Object> error(int status, String message) {
        String code = switch (status) {
            case 400 -> "invalid_request";
            case 401 -> "unauthorized";
            case 404 -> "not_found";
            case 409 -> "conflict";
            case 500 -> "internal_error";
            default -> "http_" + status;
        };
        return Map.of("error", message, "code", code);
    }
}
