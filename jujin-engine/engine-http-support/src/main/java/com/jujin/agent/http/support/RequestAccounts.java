package com.jujin.agent.http.support;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * 请求账户解析器 —— HTTP Handler 取账户的**唯一入口**。
 *
 * <p>它只从 {@link RequestContext}（由入口认证层绑定）取 accountId，再按 id 查
 * 数据分区元数据；**不再提供 current 语义**。本地多账户由
 * {@code LocalAccountContextFilter} 通过 {@code X-JJ-Account} 选择，云端由
 * {@code CloudAuthFilter} 从内部 token 绑定 —— Handler 不参与选择，也不接受
 * 客户端传入的 accountId 作为授权依据。
 *
 * <p>为什么账户不存在要明确失败：回退到 {@code local} 会把 A 账户的请求写进
 * B 账户的数据目录，而且看起来一切正常。这里宁可 403。
 */
public final class RequestAccounts {

    private final AccountDirectoryPort accounts;

    @Inject
    public RequestAccounts(AccountDirectoryPort accounts) {
        this.accounts = accounts;
    }

    /** 当前请求的账户 id；缺失请求上下文时 fail-closed。 */
    public String id() {
        return RequestContext.require().accountId();
    }

    /**
     * 客户端显式传了账户参数时，只允许与当前请求账户一致。
     *
     * <p>不允许把 {@code ?account=} / {@code ?userId=} 当成跨账户读取的钥匙：
     * 本地多账户通过请求头切换，云端由认证层决定。传了别的账户直接 400，
     * 不静默忽略（静默会让调用方以为读的是自己指定的账户）。
     */
    public void requireSame(String requested, String label) {
        if (requested != null && !requested.isBlank() && !requested.strip().equals(id())) {
            throw new ApiException(400, label + " 不得指定其他账户");
        }
    }

    /** 当前请求账户的数据分区元数据；未知账户不回退。 */
    public AccountContext require() {
        String accountId = id();
        return accounts.find(accountId).orElseThrow(() ->
            new ApiException(403, "账户不存在或无权访问：" + accountId));
    }
}
