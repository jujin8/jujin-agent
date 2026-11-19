package com.jujin.agent.app.settings;

import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.secret.AccountSecretLookup;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 密钥解析：**账户自己的值优先，否则回落全局**。
 *
 * <p>同时实现两个端口：
 * <ul>
 *   <li>{@link AccountSecretLookup} —— 搜索/抓取（content）按显式 accountId 查询；</li>
 *   <li>{@link LlmCredentialSource} —— LLM 传输层按线程上的账户查询。</li>
 * </ul>
 *
 * <p>为什么不缓存：一次主键查询的成本远小于一次 LLM 调用，而缓存需要失效通知
 * （多副本还得靠 TTL）。不缓存换来"保存立即生效"，这是设置页承诺的行为。
 *
 * <p>账户库读失败时**回落全局并 WARN**：密钥表坏了不该让诊断整条链路不可用；
 * 但也不能静默——日志里要能看出"这次用的是全局 key"。
 */
public final class AccountSecretResolver implements AccountSecretLookup, LlmCredentialSource {

    private static final Logger LOG = LoggerFactory.getLogger(AccountSecretResolver.class);

    private final AccountSecretRepository store;
    private final SymbolSource symbols;

    @Inject
    public AccountSecretResolver(AccountSecretRepository store, SymbolSource symbols) {
        this.store = store;
        this.symbols = symbols;
    }

    @Override
    public String lookup(String accountId, String secretKey) {
        if (accountId != null && !accountId.isBlank()
            && AccountSecretKeys.isPerAccount(secretKey)) {
            try {
                var own = store.find(accountId, secretKey);
                if (own.isPresent() && !own.get().isBlank()) return own.get();
            } catch (RuntimeException e) {
                LOG.warn("[secret] 读取账户密钥失败 account={} key={}，回落全局：{}",
                    accountId, secretKey, e.getMessage());
            }
        }
        String global = symbols.resolve(secretKey, null);
        return global == null || global.isBlank() ? null : global;
    }

    @Override
    public String resolve(String accountId) {
        return lookup(accountId, AccountSecretKeys.LLM_API_KEY);
    }
}
