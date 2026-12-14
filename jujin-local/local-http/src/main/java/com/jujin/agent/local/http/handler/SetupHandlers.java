package com.jujin.agent.local.http.handler;

import com.jujin.agent.local.http.setup.SetupStatusService;
import com.jujin.agent.local.http.setup.SetupVerificationCache;
import com.jujin.agent.llm.LlmCredentialSource;
import com.jujin.agent.llm.LlmEndpoint;
import com.jujin.agent.llm.LlmSettingsSource;
import com.jujin.agent.llm.LlmTier;
import com.jujin.agent.llm.SetupLlmTester;
import com.jujin.agent.local.runtime.LocalHostProfile;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.http.dto.SetupViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 单机首启向导 —— 只在 local profile 且请求来自 loopback 时存在。
 *
 * <p>这是“0 门禁”本机 UI 的少数写入口之一，边界刻意收紧：
 * 非 local/非 loopback 一律 404（不是 403，避免端点枚举）；测试接口不返回
 * 上游响应体、不记录 key，且请求换了网关时必须显式带 key，防止把已保存的
 * key 发给任意 URL。
 */
public final class SetupHandlers {

    private SetupHandlers() {}

    /** `GET /api/setup/status` —— 默认零网络，`?probe=1` 才探测 /models。 */
    public static final class Status implements RouteHandler {
        private final SetupStatusService service;

        @Inject
        public Status(SetupStatusService service) {
            this.service = service;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (denyUnlessLocal(ctx)) return;
            boolean probe = "1".equals(ctx.queryParam("probe", String.class).orElse(null));
            ctx.setHeader("Cache-Control", "no-store");
            ctx.sendJson(200, service.status(currentAccount(), probe));
        }
    }

    /** `POST /api/setup/llm/test` —— 不落库、不写日志正文、不返回上游 body。 */
    public static final class LlmTest implements RouteHandler {
        private final LlmSettingsSource settings;
        private final LlmCredentialSource credentials;
        private final SetupLlmTester tester;
        private final SetupVerificationCache verification;

        @Inject
        public LlmTest(LlmSettingsSource settings, LlmCredentialSource credentials,
                       SetupLlmTester tester, SetupVerificationCache verification) {
            this.settings = settings;
            this.credentials = credentials;
            this.tester = tester;
            this.verification = verification;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (denyUnlessLocal(ctx)) return;
            Map<String, Object> body;
            try {
                body = ctx.bodyAsJson(Map.class);
            } catch (Exception e) {
                // bodyAsJson 对空/非 JSON 会抛解析异常；这是客户端输入问题，不是 500。
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(400, error(400, "需要合法的 JSON 请求体"));
                return;
            }
            if (body == null) {
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(400, error(400, "需要 JSON 请求体"));
                return;
            }

            String account = currentAccount();
            String effectiveBase = effectiveBase(account);
            String effectiveKey = credentials.resolve(account);
            String effectiveFast = settings.resolve(account, LlmTier.FAST).model();
            String effectiveDeep = settings.resolve(account, LlmTier.DEEP).model();

            String requestedBase = str(body, "baseUrl");
            String base = requestedBase.isBlank() ? effectiveBase
                : SetupLlmTester.normalizeBase(requestedBase);
            boolean sameGateway = sameBase(base, effectiveBase);

            String requestedKey = str(body, "apiKey").trim();
            if (!sameGateway && requestedKey.isEmpty()) {
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(400, error(400,
                    "测试其他网关必须同时填写 API Key（不会把已保存的 key 发到新地址）"));
                return;
            }
            String key = requestedKey.isEmpty() ? effectiveKey : requestedKey;
            if (key == null || key.isBlank()) {
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(400, error(400, "请填写 API Key"));
                return;
            }

            String fast = model(body, "fastModel", effectiveFast);
            String deep = model(body, "deepModel", effectiveDeep);
            try {
                var result = tester.test(account, base, key, fast, deep);
                for (var check : result.checks()) {
                    if (check.ok()) {
                        verification.record(account, base, fast, deep, key, check.tier());
                    }
                }
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(200, toView(result));
            } catch (SetupLlmTester.BusyException e) {
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(409, error(409, e.getMessage()));
            } catch (IllegalArgumentException e) {
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(400, error(400, e.getMessage()));
            } catch (RuntimeException e) {
                // 不回显异常里的 URL/key；只给可操作信息。
                ctx.setHeader("Cache-Control", "no-store");
                ctx.sendJson(500, error(500, "连接测试失败，请检查网关地址后重试"));
            }
        }

        private String effectiveBase(String account) {
            LlmEndpoint endpoint = settings.resolve(account, LlmTier.FAST);
            return endpoint == null ? "" : endpoint.baseUrl();
        }

        private static String model(Map<String, Object> body, String key, String fallback) {
            String v = str(body, key);
            return v.isBlank() ? fallback : v;
        }

        private static SetupViews.LlmTestResponse toView(SetupLlmTester.Result result) {
            List<SetupViews.Check> checks = new ArrayList<>();
            for (var c : result.checks()) {
                checks.add(new SetupViews.Check(c.tier(), c.model(), c.ok(), c.httpStatus(),
                    c.latencyMs(), c.finishReason(), c.errorKind(), c.message()));
            }
            return new SetupViews.LlmTestResponse(result.ok(), List.copyOf(checks),
                result.message());
        }
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static boolean sameBase(String a, String b) {
        return normalize(a).equals(normalize(b));
    }

    private static String normalize(String v) {
        String s = v == null ? "" : v.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String currentAccount() {
        return RequestContext.current()
            .map(com.jujin.agent.runtime.identity.RequestAccount::accountId)
            .orElse(null);
    }

    private static boolean denyUnlessLocal(HttpExchange ctx) throws Exception {
        if (!LocalHostProfile.isCloud() && isLoopback(ctx.remoteAddress())) return false;
        ctx.setHeader("Cache-Control", "no-store");
        ctx.sendJson(404, error(404, "not found"));
        return true;
    }

    /** 只认环回；空/解析失败 fail closed。 */
    public static boolean isLoopback(String remoteAddress) {
        if (remoteAddress == null) return false;
        String s = remoteAddress.trim();
        if (s.isEmpty()) return false;
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        int zone = s.indexOf('%');
        if (zone > 0) s = s.substring(0, zone);
        try {
            return InetAddress.getByName(s).isLoopbackAddress();
        } catch (java.net.UnknownHostException | RuntimeException e) {
            return false;
        }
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
