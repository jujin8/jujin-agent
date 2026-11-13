package com.jujin.agent.cloud;

import com.jujin.agent.runtime.identity.GatewayTokenContext;
import com.jujin.agent.runtime.identity.GatewayTokenRegistry;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * cloud profile 的请求认证入口 —— **只认内部 JWT，不认本地账户/header**。
 *
 * <p>顺序与 local 过滤器相同（CORS/health/ScopeFilter 之后），但 cloud 模块不会注册
 * {@code LocalAccountContextFilter}：本地默认账户在云端是一条必须不存在的回退路径。
 *
 * <p>失败一律 401；成功只把 {@link RequestAccount} 放进 {@link RequestContext}，
 * 业务层仍通过 {@code RequestAccounts} 取账户。
 */
public final class CloudAuthFilter implements HttpFilter {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String GATEWAY_TOKEN_HEADER = "X-Gateway-Token";
    public static final int ORDER = -30;

    private final CloudJwtVerifier verifier;
    private final CloudGatewayTokenClient gatewayTokens;

    @Inject
    public CloudAuthFilter(
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.jwt-secret:}") String secret,
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.jwt-audience:jujin-agent}") String audience,
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.jwt-issuer:}") String issuer,
            CloudGatewayTokenClient gatewayTokens) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                "cloud profile 缺少 agent.cloud.jwt-secret（JJ_CLOUD_JWT_SECRET），拒绝启动");
        }
        this.verifier = new CloudJwtVerifier(secret.strip(), audience, issuer);
        this.gatewayTokens = gatewayTokens;
    }

    /** 测试/嵌入用：直接注入已配置的 verifier。 */
    public CloudAuthFilter(CloudJwtVerifier verifier) {
        this(verifier, null);
    }

    public CloudAuthFilter(CloudJwtVerifier verifier, CloudGatewayTokenClient gatewayTokens) {
        this.verifier = verifier;
        this.gatewayTokens = gatewayTokens;
    }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        String authorization = ctx.header("Authorization").map(String::strip).orElse("");
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            unauthorized(ctx, "缺少内部 Bearer token");
            return;
        }
        String token = authorization.substring(7).strip();
        RequestAccount request;
        try {
            request = verifier.verify(token);
        } catch (CloudJwtVerifier.InvalidTokenException e) {
            unauthorized(ctx, e.getMessage());
            return;
        }

        String requestId = ctx.header(REQUEST_ID_HEADER)
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .orElse(request.requestId());
        if (requestId != null && !requestId.isBlank()) {
            request = new RequestAccount(request.userId(), request.accountId(), requestId,
                request.roles());
        }
        RequestAccount bound = request;
        String gatewayToken = ctx.header(GATEWAY_TOKEN_HEADER).orElse("").strip();
        String source = source(ctx.path());
        if (gatewayToken.isEmpty()) {
            gatewayToken = GatewayTokenRegistry.get(bound.accountId(), source);
        }
        if (gatewayToken.isEmpty() && gatewayTokens != null && gatewayTokens.enabled()) {
            var fetched = gatewayTokens.fetchToken(bound.accountId(), source);
            gatewayToken = fetched.value();
            if (!gatewayToken.isEmpty()) {
                GatewayTokenRegistry.put(bound.accountId(), source, gatewayToken,
                    fetched.expiresInSeconds());
            }
        }
        String gateway = gatewayToken;
        GatewayTokenContext.call(gateway, () -> RequestContext.call(bound, () -> {
            next.handle(ctx);
            return null;
        }));
    }

    private static String source(String path) {
        if (path == null) return "agent";
        if (path.contains("/diagnose")) return "diagnosis";
        if (path.contains("/chat")) return "chat";
        return "agent";
    }

    private static void unauthorized(HttpExchange ctx, String detail) throws Exception {
        ctx.sendJson(401, Map.of(
            "error", "内部认证失败",
            "code", "UNAUTHORIZED",
            "detail", detail == null ? "" : detail));
    }

    @Override
    public int order() {
        return ORDER;
    }
}
