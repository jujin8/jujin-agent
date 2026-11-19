package com.jujin.agent.storage.setting;

import java.util.Set;

/**
 * 允许按账户覆盖的**非密钥**配置。
 *
 * <p>只覆盖 LLM 的模型与网关；搜索/抓取的 provider 与 base URL 仍是全局。
 * 值以明文落 {@code account_setting}，与 `config.json` 的模型/URL 同级，不做掩码。
 */
public final class AccountSettingKeys {

    public static final String LLM_BASE_URL = "LLM_BASE_URL";
    public static final String LLM_BACKUP_URL = "LLM_BACKUP_URL";
    public static final String LLM_FAST_MODEL = "LLM_FAST_MODEL";
    public static final String LLM_DEEP_MODEL = "LLM_DEEP_MODEL";

    /** 允许按账户覆盖的键（顺序即设置页顺序）。 */
    public static final Set<String> PER_ACCOUNT =
        Set.of(LLM_BASE_URL, LLM_BACKUP_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL);

    private AccountSettingKeys() {}

    public static boolean isPerAccount(String key) {
        return key != null && PER_ACCOUNT.contains(key);
    }
}
