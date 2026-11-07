package com.jujin.agent.data;

import com.jujin.agent.data.Market;

/**
 * 账户上下文 —— <b>账户是数据分区，不是身份</b>。
 *
 * <p>本产品单人单机、无登录层：{@code local} 账户开箱即用，TUI 与本地浏览器直接用它。
 * 多账户解决的是"同一个人管多个组合（实盘/模拟/家人账户）"，不是"多个用户"。
 *
 * <p>{@code operatorId} 为未来云端多用户预留：本地场景恒为 {@code null}（不伪造身份）。
 * 上云时只加身份层，不改数据模型 —— 这正是把它放在这里而不是散在 handler 的原因。
 */
public record AccountContext(
    String accountId,
    String accountName,
    String operatorId,
    Market defaultMarket) {

    /** 无登录的本地账户 id（首装自动创建）。 */
    public static final String LOCAL_ID = "local";

    public AccountContext {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不得为空");
        }
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException(
                "accountId 非法（只允许字母/数字/下划线/连字符，1..64）: " + accountId);
        }
    }

    /** 本地账户：无 operator，默认 A 股。 */
    public static AccountContext local() {
        return new AccountContext(LOCAL_ID, "本地账户", null, Market.CN);
    }

    /** 是否本地（未绑定任何外部身份）。 */
    public boolean isLocal() {
        return operatorId == null || operatorId.isBlank();
    }
}
