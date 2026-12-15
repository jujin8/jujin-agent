package com.jujin.agent.local.http;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;
import java.util.UUID;

/**
 * local profile 的请求账户入口 —— **默认 local，本地多账户可显式选择**。
 *
 * <p>它不是鉴权：本地版仍只监听环回地址，header 只是“这次请求看哪个账户的数据”。
 * 账户必须已在本地 {@link AccountStore} 中存在，非法/未知 id 直接 400，
 * 不会回落到别的账户。
 *
 * <p>绑定后，Handler/Service 通过 {@link RequestContext#require()} 取账户；
 * 不再读取 {@link AccountStore#current()}。后者只保留为本地 UI 的默认偏好。
 *
 * <p>顺序在 CORS/health/ScopeFilter 之后、LLM 门控之前：
 * {@link #ORDER} = -30。
 */
public final class LocalAccountContextFilter implements HttpFilter {

    public static final String ACCOUNT_HEADER = "X-JJ-Account";
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final int ORDER = -30;

    private final AccountStore accounts;

    @Inject
    public LocalAccountContextFilter(AccountStore accounts) {
        this.accounts = accounts;
    }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        String requested = ctx.header(ACCOUNT_HEADER).map(String::strip).orElse("");
        String accountId = requested.isEmpty() ? accounts.currentId() : requested;

        var account = accounts.find(accountId).orElse(null);
        if (account == null) {
            ctx.sendJson(400, Map.of(
                "error", "未知或非法的本地账户：" + accountId,
                "code", "ACCOUNT_NOT_FOUND",
                "hint", "不传 " + ACCOUNT_HEADER + " 时使用当前本地账户"));
            return;
        }

        String requestId = ctx.header(REQUEST_ID_HEADER)
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .orElseGet(() -> UUID.randomUUID().toString());
        String userId = account.operatorId() == null || account.operatorId().isBlank()
            ? "local" : account.operatorId();
        var requestAccount = new RequestAccount(userId, account.accountId(), requestId, java.util.Set.of());
        RequestContext.call(requestAccount, () -> {
            next.handle(ctx);
            return null;
        });
    }

    @Override
    public int order() {
        return ORDER;
    }
}
