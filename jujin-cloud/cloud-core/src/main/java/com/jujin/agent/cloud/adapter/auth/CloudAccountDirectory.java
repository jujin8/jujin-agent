package com.jujin.agent.cloud.adapter.auth;


import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Optional;

/**
 * cloud 账户目录 —— 账户**只来自已校验的内部 JWT**，不读本地账户文件。
 *
 * <p>当前第一版只返回 token 对应的账户元数据；后续接 BFF `/internal/accounts` 快照时
 * 替换 {@link #find} 的数据源即可。任何请求之外的 accountId 都返回空，
 * {@code RequestAccounts} 会把它映射成 403，而不是回落到 local。
 */
public final class CloudAccountDirectory implements AccountDirectoryPort {

    private final Market defaultMarket;

    @Inject
    public CloudAccountDirectory(
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.default-market:CN}") String market) {
        try {
            this.defaultMarket = Market.valueOf(market == null ? "CN" : market.strip().toUpperCase());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("agent.cloud.default-market 非法: " + market);
        }
    }

    @Override
    public Optional<AccountContext> find(String accountId) {
        if (accountId == null || accountId.isBlank()) return Optional.empty();
        var request = RequestContext.current().orElse(null);
        if (request == null || !accountId.equals(request.accountId())) return Optional.empty();
        return Optional.of(toContext(request));
    }

    @Override
    public List<AccountContext> list() {
        return RequestContext.current().map(r -> List.of(toContext(r))).orElseGet(List::of);
    }

    private AccountContext toContext(RequestAccount request) {
        String name = request.userId() == null || request.userId().isBlank()
            ? request.accountId() : request.userId();
        return new AccountContext(request.accountId(), name, request.userId(), defaultMarket);
    }
}
