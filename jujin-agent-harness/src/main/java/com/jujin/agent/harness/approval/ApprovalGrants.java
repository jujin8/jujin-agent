package com.jujin.agent.harness.approval;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
 * <p><b>只在内存</b>：重启后重新问一遍是**正确**的保守行为 —— 持久化授权会让
 * "我什么时候允许过它写盘"变成一个查不清的问题。
 */
public final class ApprovalGrants {

    /** sessionId → 已授权工具名。 */
    private final Map<String, Set<String>> grants = new ConcurrentHashMap<>();

    /** 授权（幂等）。 */
    public void grant(String sessionId, String toolName) {
        if (sessionId == null || toolName == null || toolName.isBlank()) return;
        grants.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet()).add(toolName);
    }

    /** 撤销。 */
    public void revoke(String sessionId, String toolName) {
        var set = grants.get(sessionId);
        if (set == null || toolName == null) return;
        set.remove(toolName);
        if (set.isEmpty()) grants.remove(sessionId);
    }

    /** 是否已授权。 */
    public boolean isGranted(String sessionId, String toolName) {
        var set = grants.get(sessionId);
        return set != null && set.contains(toolName);
    }

    /** 某会话已授权的工具（排序后返回，便于展示）。 */
    public List<String> granted(String sessionId) {
        var set = grants.get(sessionId);
        return set == null ? List.of() : set.stream().sorted().toList();
    }

    /** 会话结束/清理时调用。 */
    public void clear(String sessionId) {
        if (sessionId != null) grants.remove(sessionId);
    }

    /** 当前被授权过的会话数（观测）。 */
    public int sessionCount() {
        return grants.size();
    }
}
