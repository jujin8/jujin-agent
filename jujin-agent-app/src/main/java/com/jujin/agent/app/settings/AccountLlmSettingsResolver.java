package com.jujin.agent.app.settings;

import com.jujin.agent.assess.core.LlmModelKeySource;
import com.jujin.agent.assess.core.LlmModelKeys;
import com.jujin.agent.assess.llm.LlmClientDefault;
import com.jujin.agent.assess.llm.LlmEndpoint;
import com.jujin.agent.assess.llm.LlmSettingsSource;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.storage.setting.AccountSettingKeys;
import com.jujin.agent.storage.setting.AccountSettingRepository;
import com.jujin.agent.storage.setting.LlmGatewayLookup;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * 账户生效的 LLM 模型/网关解析 —— **账户值优先，未配置回落 Global**。
 *
 * <p>Global 在构造期快照（config.json 改动仍需重启）；账户每次现读 `account_setting`，
 * 不缓存，保存立即生效。读账户库失败 → WARN + 回落 Global，不让诊断整条链路不可用。
 *
 * <p><b>网关对语义</b>：账户覆盖了主网关但没覆盖备用网关时，备用网关置空 ——
 * 绝不把账户 key 发往与账户主网关无关的全局备用网关。需要备用网关必须显式填写。
 *
 * <p>同时实现三个端口：
 * <ul>
 *   <li>{@link LlmSettingsSource} —— LLM router 按账户建客户端；</li>
 *   <li>{@link LlmModelKeySource} —— 诊断指纹按账户换模型；</li>
 *   <li>{@link LlmGatewayLookup} —— 抓取复用 LLM key 时按账户生效网关判断。</li>
 * </ul>
 */
public final class AccountLlmSettingsResolver
        implements LlmSettingsSource, LlmModelKeySource, LlmGatewayLookup {

    private static final Logger LOG = LoggerFactory.getLogger(AccountLlmSettingsResolver.class);

    private final AccountSettingRepository store;
    private final String globalBaseUrl;
    private final String globalBackupUrl;
    private final String globalFastModel;
    private final String globalDeepModel;

    @Inject
    public AccountLlmSettingsResolver(AccountSettingRepository store, SymbolSource symbols) {
        this.store = store;
        this.globalBaseUrl = base(symbols.resolve("LLM_BASE_URL", null));
        this.globalBackupUrl = trimToNull(symbols.resolve("LLM_BACKUP_URL", null));
        this.globalFastModel = model(symbols.resolve("LLM_FAST_MODEL", null),
            LlmClientDefault.DEFAULT_FAST_MODEL);
        this.globalDeepModel = model(symbols.resolve("LLM_DEEP_MODEL", null),
            LlmClientDefault.DEFAULT_DEEP_MODEL);
    }

    @Override
    public LlmEndpoint resolve(String accountId, LlmTier tier) {
        Map<String, String> own = overrides(accountId);
        String base = own.containsKey(AccountSettingKeys.LLM_BASE_URL)
            ? normalizeBase(own.get(AccountSettingKeys.LLM_BASE_URL))
            : globalBaseUrl;
        String backup;
        if (own.containsKey(AccountSettingKeys.LLM_BASE_URL)) {
            // 换主网关时不能沿用全局备用网关：否则账户 key 会被发到无关网关。
            backup = blankToNull(own.get(AccountSettingKeys.LLM_BACKUP_URL));
        } else {
            backup = own.containsKey(AccountSettingKeys.LLM_BACKUP_URL)
                ? normalizeBase(own.get(AccountSettingKeys.LLM_BACKUP_URL))
                : globalBackupUrl;
        }
        String fast = model(own.get(AccountSettingKeys.LLM_FAST_MODEL), globalFastModel);
        String deep = model(own.get(AccountSettingKeys.LLM_DEEP_MODEL), globalDeepModel);
        String selected = tier == LlmTier.FAST ? fast : deep;
        return new LlmEndpoint(base, backup, selected);
    }

    @Override
    public String effectiveBaseUrl(String accountId) {
        return resolve(accountId, LlmTier.FAST).baseUrl();
    }

    @Override
    public String modelKey(String accountId) {
        Map<String, String> own = overrides(accountId);
        if (own.isEmpty()) return null;

        LlmEndpoint fast = resolve(accountId, LlmTier.FAST);
        LlmEndpoint deep = resolve(accountId, LlmTier.DEEP);
        String effective = LlmModelKeys.compose(fast.model(), deep.model(), deep.model(),
            fast.baseUrl());
        // 与客户端实际行为对齐：thinking 档用 deep。globalThinkingModel 只用于旧指纹兼容，
        // 不应让它导致"只改备用网关"也换模型键。
        String global = LlmModelKeys.compose(globalFastModel, globalDeepModel,
            globalDeepModel, globalBaseUrl);
        return effective.equals(global) ? null : effective;
    }

    /** 账户覆盖；没有/读失败返回空 Map。 */
    private Map<String, String> overrides(String accountId) {
        if (accountId == null || accountId.isBlank()) return Map.of();
        try {
            return store.findAll(accountId);
        } catch (RuntimeException e) {
            LOG.warn("[llm-settings] 读取账户配置失败 account={}，回落全局：{}",
                accountId, e.getMessage());
            return Map.of();
        }
    }

    private static String base(String raw) {
        return raw == null || raw.isBlank()
            ? LlmClientDefault.DEFAULT_BASE_URL : raw.trim();
    }

    /** 账户填写的网关：去掉尾部斜杠，避免 endpoint 拼出 `//chat/completions`。 */
    private static String normalizeBase(String raw) {
        String v = base(raw);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private static String model(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }

    private static String trimToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }
}
