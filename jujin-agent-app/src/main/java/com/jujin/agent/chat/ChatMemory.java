package com.jujin.agent.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 对话历史管理
 *
 * <p>管理用户的对话会话和消息历史。
 */
public final class ChatMemory {

    private static final Logger LOG = LoggerFactory.getLogger(ChatMemory.class);

    private static final int MAX_MESSAGES_PER_SESSION = 100;

    /** 会话闲置过期 — 超过 24h 无活跃的会话被清理（历史缺陷：会话只增不减，内存无限增长）。 */
    private static final Duration SESSION_IDLE_TTL = Duration.ofHours(24);

    // userId -> sessionId
    private final Map<String, String> userSessions = new ConcurrentHashMap<>();

    // sessionId -> messages（CopyOnWriteArrayList：并发读写安全 — 历史缺陷：裸 ArrayList
    // 在并发聊天下 add 与迭代竞争，可抛 ConcurrentModificationException）
    private final Map<String, List<ChatMessage>> sessionMessages = new ConcurrentHashMap<>();

    // sessionId -> metadata
    private final Map<String, SessionMetadata> sessionMetadata = new ConcurrentHashMap<>();

    /**
     * 获取或创建用户会话
     */
    public String getOrCreateSession(String userId) {
        return userSessions.computeIfAbsent(userId, uid -> {
            String sessionId = generateSessionId();
            sessionMetadata.put(sessionId, new SessionMetadata(userId, LocalDateTime.now()));
            sessionMessages.put(sessionId, new CopyOnWriteArrayList<>());
            LOG.info("Created new session {} for user {}", sessionId, userId);
            return sessionId;
        });
    }

    /** 惰性清理节流间隔（60s — 高频聊天时不每次都全表扫描）。 */
    private static final long SWEEP_INTERVAL_NANOS = 60_000_000_000L;

    /** 上次清理时间（nanoTime，volatile — 多线程只做节流，无需精确）。 */
    private volatile long lastSweepNanos;

    /** 惰性过期清理 — 顺路清扫闲置超时会话（避免常驻定时器）。 */
    private void sweepStale() {
        long now = System.nanoTime();
        if (now - lastSweepNanos < SWEEP_INTERVAL_NANOS) return;
        lastSweepNanos = now;
        LocalDateTime cutoff = LocalDateTime.now().minus(SESSION_IDLE_TTL);
        sessionMetadata.entrySet().removeIf(e -> e.getValue().lastActiveAt.isBefore(cutoff));
        // 元数据已清理的会话消息与用户映射一并清理
        sessionMessages.keySet().removeIf(sid -> !sessionMetadata.containsKey(sid));
        userSessions.values().removeIf(sid -> !sessionMetadata.containsKey(sid));
    }

    /** 当前会话数（诊断/测试用）。 */
    public int sessionCount() {
        sweepStale();
        return sessionMetadata.size();
    }

    /**
     * 添加消息到会话
     */
    public void addMessage(String sessionId, ChatMessage message) {
        sweepStale();
        List<ChatMessage> messages = sessionMessages.get(sessionId);
        if (messages == null) {
            LOG.warn("Session {} not found, creating new list", sessionId);
            messages = new CopyOnWriteArrayList<>();
            sessionMessages.put(sessionId, messages);
        }

        messages.add(message);

        // 限制消息数量
        while (messages.size() > MAX_MESSAGES_PER_SESSION) {
            messages.remove(0);
        }

        // 更新最后活跃时间
        SessionMetadata metadata = sessionMetadata.get(sessionId);
        if (metadata != null) {
            metadata.lastActiveAt = LocalDateTime.now();
        }
    }

    /**
     * 获取会话消息（CopyOnWriteArrayList 快照迭代，并发安全）
     */
    public List<ChatMessage> getMessages(String sessionId) {
        sweepStale();
        return sessionMessages.getOrDefault(sessionId, List.of());
    }

    /**
     * 获取用户全部会话（含消息），供历史接口使用。最新的在前。
     */
    public List<SessionInfo> sessionsOf(String userId) {
        sweepStale();
        var out = new ArrayList<SessionInfo>();
        String current = userSessions.get(userId);
        for (var e : sessionMetadata.entrySet()) {
            if (!e.getValue().userId.equals(userId)) continue;
            var m = sessionMessages.getOrDefault(e.getKey(), List.of());
            out.add(new SessionInfo(e.getKey(), userId,
                e.getValue().createdAt, e.getValue().lastActiveAt, m.size()));
        }
        out.sort((a, b) -> b.lastActiveAt().compareTo(a.lastActiveAt()));
        return out;
    }

    /** 按 userId 定位当前会话（供清空接口按用户维度清理）。 */
    public String sessionOfUser(String userId) {
        sweepStale();
        return userSessions.get(userId);
    }


    /**
     * 清空会话历史
     */
    public void clearSession(String sessionId) {
        sessionMessages.remove(sessionId);
        sessionMetadata.remove(sessionId);

        // 从userSessions中移除
        userSessions.values().removeIf(sid -> sid.equals(sessionId));

        LOG.info("Cleared session {}", sessionId);
    }



    /**
     * 生成会话ID
     */
    private String generateSessionId() {
        return "sess_" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 会话元数据
     */
    private static class SessionMetadata {
        final String userId;
        final LocalDateTime createdAt;
        LocalDateTime lastActiveAt;

        SessionMetadata(String userId, LocalDateTime createdAt) {
            this.userId = userId;
            this.createdAt = createdAt;
            this.lastActiveAt = createdAt;
        }
    }

    /**
     * 会话信息
     */
    public record SessionInfo(
        String sessionId,
        String userId,
        LocalDateTime createdAt,
        LocalDateTime lastActiveAt,
        int messageCount
    ) {}
}
