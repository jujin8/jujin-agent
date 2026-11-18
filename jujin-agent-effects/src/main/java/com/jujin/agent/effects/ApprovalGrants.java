package com.jujin.agent.effects;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;

/**
 * 会话级授权 —— 用户说过"可以"之后，**同一会话内**这个工具不再问。
 *
 * <p><b>为什么需要它（而不是每次都问）</b>：agent 一轮里可能要调同一个写工具多次。
 * 每次都问等于让用户替 agent 点确认按钮 —— 那是把 agent 变成宏。
 * 但"永久记住"也不行：授权的作用域应该是**这次会话这一串操作**，不是这台机器上的所有将来。
 *
 * <p><b>作用域为什么是 session 而不是 account</b>：账户是数据分区（可能长期存在、多人共用），
 * 会话是一次具体任务。用户同意"存这份报告"并不意味着以后所有会话都能自己存。
 *
 * <p><b>local 只在内存，cloud 共享持久化 + TTL</b>：重启后重新问一遍是 local 的
 * 保守行为；cloud 为了多副本一致会落表，但必须带过期时间，不能变成永久授权。
 */
public final class ApprovalGrants {

    /** 云端共享授权的默认寿命；到期后重新询问。 */
    public static final long DEFAULT_TTL_MS = 24 * 60 * 60 * 1000L;

    private final ApprovalGrantStore store;
    private final long ttlMs;

    /** 无容器/测试：单进程内存实现。 */
    public ApprovalGrants() {
        this(new InMemoryApprovalGrantStore());
    }

    public ApprovalGrants(ApprovalGrantStore store) {
        this(store, DEFAULT_TTL_MS);
    }

    public ApprovalGrants(ApprovalGrantStore store, long ttlMs) {
        this.store = store == null ? new InMemoryApprovalGrantStore() : store;
        this.ttlMs = ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS;
    }

    /** 授权（幂等）。 */
    public void grant(SessionKey key, String toolName) {
        store.grant(key, toolName, ttlMs);
    }

    /** 撤销。 */
    public void revoke(SessionKey key, String toolName) {
        store.revoke(key, toolName);
    }

    /** 是否已授权。 */
    public boolean isGranted(SessionKey key, String toolName) {
        return store.isGranted(key, toolName);
    }

    /** 某会话已授权的工具（排序后返回，便于展示）。 */
    public List<String> granted(SessionKey key) {
        return store.granted(key);
    }

    /** 会话结束/清理时调用。 */
    public void clear(SessionKey key) {
        store.clear(key);
    }

    /** 当前被授权过的会话数（观测）。 */
    public int sessionCount() {
        return store.sessionCount();
    }

    public void purgeExpired() {
        store.purgeExpired(System.currentTimeMillis());
    }
}
