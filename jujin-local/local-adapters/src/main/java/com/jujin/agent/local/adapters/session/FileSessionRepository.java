package com.jujin.agent.local.adapters.session;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Account-scoped JSONL/meta/queue files under accounts/<id>/sessions/<sid>/. */
public final class FileSessionRepository implements SessionRepository {

    private static final Logger LOG = LoggerFactory.getLogger(FileSessionRepository.class);
    private static final String EVENTS_FILE = "events.jsonl";
    private static final String META_FILE = "meta.json";
    private static final String QUEUE_FILE = "queue.json";

    private final Path baseDir;

    @Inject
    public FileSessionRepository(@Inject("homeDir") Path baseDir) {
        this.baseDir = baseDir;
    }

    @Override public boolean eventsExist(String accountId, String sessionId) {
        return Files.isRegularFile(eventsFile(accountId, sessionId));
    }

    @Override public List<EventProtocol.Envelope> loadEvents(String accountId, String sessionId) {
        Path file = eventsFile(accountId, sessionId);
        if (!Files.isRegularFile(file)) return List.of();
        var out = new ArrayList<EventProtocol.Envelope>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try { out.add(parse(line)); }
                catch (RuntimeException ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("会话事件读取失败 session={}: {}", sessionId, e.getMessage());
            return List.of();
        }
        out.sort((a, b) -> Long.compare(a.seq(), b.seq()));
        return out;
    }

    @Override public void appendEvent(String accountId, String sessionId,
                                      EventProtocol.Envelope envelope) {
        try {
            Path dir = sessionDir(accountId, sessionId);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(EVENTS_FILE), JsonUtils.toJson(envelope.toMap()) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("会话事件写入失败 session={}: {}", sessionId, e.getMessage());
        }
    }

    @Override public long eventsSize(String accountId, String sessionId) {
        try {
            Path file = eventsFile(accountId, sessionId);
            return Files.isRegularFile(file) ? Files.size(file) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    @Override public boolean replaceEvents(String accountId, String sessionId,
                                           List<EventProtocol.Envelope> replacement) {
        try {
            Path file = eventsFile(accountId, sessionId);
            Files.createDirectories(file.getParent());
            var sb = new StringBuilder();
            for (var e : replacement) sb.append(JsonUtils.toJson(e.toMap())).append('\n');
            Path tmp = file.resolveSibling(EVENTS_FILE + ".compact");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException e) {
            LOG.warn("会话事件重写失败 session={}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    @Override public List<String> sessionIds(String accountId) {
        Path dir = baseDir.resolve(StoragePaths.accountPath(accountId, "sessions"));
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.filter(Files::isDirectory).map(p -> p.getFileName().toString()).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override public StoredMeta loadMeta(String accountId, String sessionId) {
        Path dir = sessionDir(accountId, sessionId);
        if (!Files.isDirectory(dir)) return null;
        boolean visible = true;
        Instant updated = Instant.EPOCH;
        Path f = dir.resolve(META_FILE);
        if (Files.isRegularFile(f)) {
            try {
                var o = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                if (o != null) {
                    visible = !Boolean.FALSE.equals(o.getBoolean("visible"));
                    String u = o.getString("updatedAt");
                    if (u != null && !u.isBlank()) updated = Instant.parse(u);
                }
            } catch (Exception ignored) {}
        }
        return new StoredMeta(visible, updated);
    }

    @Override public void saveMeta(String accountId, String sessionId, StoredMeta meta) {
        try {
            Path dir = sessionDir(accountId, sessionId);
            Files.createDirectories(dir);
            var m = new LinkedHashMap<String, Object>();
            m.put("visible", meta.visible());
            m.put("updatedAt", meta.updatedAt().toString());
            Files.writeString(dir.resolve(META_FILE), JsonUtils.toJson(m), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("会话可见性写入失败 session={}: {}", sessionId, e.getMessage());
        }
    }

    @Override public boolean deleteSession(String accountId, String sessionId) {
        if (accountId == null || sessionId == null) return false;
        Path dir = sessionDir(accountId, sessionId);
        if (!Files.isDirectory(dir)) return false;
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            return true;
        } catch (IOException e) {
            LOG.warn("会话永久删除失败 session={}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    @Override public void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue q) {
        Path dir = sessionDir(accountId, sessionId);
        Path file = dir.resolve(QUEUE_FILE);
        try {
            if (q == null || q.empty()) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(dir);
            var root = JsonUtils.object();
            root.put("paused", q.paused());
            var arr = root.newArray("items");
            for (var it : q.items()) {
                var o = arr.addObject();
                o.put("message", it.message());
                o.put("hitl", it.hitl());
                o.put("at", it.at());
                o.put("written", it.messageWritten());
            }
            Path tmp = dir.resolve(QUEUE_FILE + ".tmp");
            Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("会话 {} 队列落盘失败: {}", sessionId, e.getMessage());
        }
    }

    @Override public SessionStore.SavedQueue loadQueue(String accountId, String sessionId) {
        Path file = sessionDir(accountId, sessionId).resolve(QUEUE_FILE);
        if (!Files.isRegularFile(file)) return SessionStore.SavedQueue.EMPTY;
        try {
            var root = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (root == null) return SessionStore.SavedQueue.EMPTY;
            var items = new ArrayList<SessionStore.QueuedItem>();
            var arr = root.getArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    if (o == null) continue;
                    String text = o.getString("message");
                    if (text == null || text.isBlank()) continue;
                    items.add(new SessionStore.QueuedItem(text,
                        Boolean.TRUE.equals(o.getBoolean("hitl")),
                        o.getLong("at") == null ? 0L : o.getLong("at"),
                        Boolean.TRUE.equals(o.getBoolean("written"))));
                }
            }
            return new SessionStore.SavedQueue(items, Boolean.TRUE.equals(root.getBoolean("paused")));
        } catch (IOException | RuntimeException e) {
            LOG.warn("会话 {} 队列读取失败（按空队列处理）: {}", sessionId, e.getMessage());
            return SessionStore.SavedQueue.EMPTY;
        }
    }

    @Override public List<SessionKey> sessionsWithQueues() {
        List<SessionKey> out = new ArrayList<>();
        Path accounts = baseDir.resolve("accounts");
        if (!Files.isDirectory(accounts)) return out;
        try (var accts = Files.list(accounts)) {
            for (Path a : accts.toList()) {
                Path sessions = a.resolve("sessions");
                if (!Files.isDirectory(sessions)) continue;
                String accountId = a.getFileName().toString();
                try (var sess = Files.list(sessions)) {
                    for (Path sdir : sess.toList()) {
                        if (!Files.isRegularFile(sdir.resolve(QUEUE_FILE))) continue;
                        String sessionId = sdir.getFileName().toString();
                        if (!loadQueue(accountId, sessionId).empty()) {
                            out.add(SessionKey.of(accountId, sessionId));
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOG.warn("扫描待恢复队列失败: {}", e.getMessage());
        }
        return out;
    }

    private Path sessionDir(String accountId, String sessionId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "sessions")).resolve(sessionId);
    }

    private Path eventsFile(String accountId, String sessionId) {
        return sessionDir(accountId, sessionId).resolve(EVENTS_FILE);
    }

    private static EventProtocol.Envelope parse(String line) {
        var o = JsonUtils.parseObject(line);
        int v = o.getInt("v") == null ? EventProtocol.VERSION : o.getInt("v");
        long seq = o.getLong("seq") == null ? 0 : o.getLong("seq");
        String type = o.getString("type");
        long at = o.getLong("at") == null ? 0 : o.getLong("at");
        var dataObj = o.getObject("data");
        Map<String, Object> d = dataObj == null ? Map.of() : dataObj.toMap();
        return new EventProtocol.Envelope(v, seq, type, at, d);
    }
}
