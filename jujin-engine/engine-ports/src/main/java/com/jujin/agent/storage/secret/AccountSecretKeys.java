package com.jujin.agent.storage.secret;

import java.util.Set;

/**
 * 可以按账户覆盖的密钥 —— **只有三个**。
 *
 * <p>为什么是这三个：它们直接决定"谁为这次调用付费"（LLM 调用、外部搜索、网页抓取）。
 * 其余密钥（Infoway / TickFlow / 通知 Webhook）仍只有一份全局值。
 * LLM 的非密钥配置（模型/主备网关）由 {@code storage.setting.AccountSettingKeys} 管理；
 * 搜索/抓取的 provider 与 base URL 仍是全局。
 *
 * <p>未知键一律按"全局"处理：写入端会拒绝，读取端回落到全局。
 */
public final class AccountSecretKeys {

    public static final String LLM_API_KEY = "LLM_API_KEY";
    public static final String WEBSEARCH_API_KEY = "WEBSEARCH_API_KEY";
    public static final String WEBFETCH_API_KEY = "WEBFETCH_API_KEY";

    /** 允许按账户覆盖的键（顺序即设置页顺序）。 */
    public static final Set<String> PER_ACCOUNT =
        Set.of(LLM_API_KEY, WEBSEARCH_API_KEY, WEBFETCH_API_KEY);

    private AccountSecretKeys() {}

    public static boolean isPerAccount(String key) {
        return key != null && PER_ACCOUNT.contains(key);
    }
}
