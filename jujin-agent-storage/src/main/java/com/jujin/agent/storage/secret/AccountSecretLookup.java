package com.jujin.agent.storage.secret;

/**
 * 密钥查询端口 —— 账户覆盖优先，未配置时回落到全局。
 *
 * <p>实现方（app 里的 resolver）负责"哪一层赢了"；调用方只问"这个账户现在能用的值是什么"。
 * 返回 {@code null} 表示**账户与全局都没有**，调用方必须显式降级，不能当成空串。
 */
@FunctionalInterface
public interface AccountSecretLookup {

    /**
     * @param accountId 可为 null（没有账户上下文的后台线程）= 只查全局
     * @param secretKey 见 {@link AccountSecretKeys}
     * @return 生效值；未配置返回 null
     */
    String lookup(String accountId, String secretKey);
}
