package com.jujin.agent.runtime.identity;

import java.lang.ScopedValue;

/**
 * 当前请求可用的 Token Gateway 租户 token。
 *
 * <p>由 cloud 认证层在请求边界绑定；LLM 客户端只在调用上游时读取，
 * 业务代码不需要关心它。为空时回退到本地直连 provider 的 key。
 */
public final class GatewayTokenContext {

    private static final ScopedValue<String> CURRENT = ScopedValue.newInstance();

    private GatewayTokenContext() { }

    public static <T, X extends Throwable> T call(String token,
            ScopedValue.CallableOp<? extends T, X> work) throws X {
        return ScopedValue.where(CURRENT, token == null ? "" : token).call(work);
    }

    public static String current() {
        return CURRENT.isBound() ? CURRENT.get() : "";
    }
}
