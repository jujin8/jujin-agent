package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemoryKeys;
import com.jujin.agent.assess.store.DiagnosisMemoryStore;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 记忆文件的 IO。
 */
final class MemoryFileIO implements DiagnosisMemoryStore.MemoryIO {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryFileIO.class);
    private static final Set<String> KNOWN_INVEST_STYLES =
        Set.of("momentum", "value", "garp", "quant");
    private final Path baseDir;
    private final java.time.Clock clock;

    MemoryFileIO(Path baseDir, java.time.Clock clock) {
        this.baseDir = baseDir;
        this.clock = clock;
    }

    // ═══════════════════════════════════════════════════════════
    // 路径
    // ═══════════════════════════════════════════════════════════

    Path baseDir() { return baseDir; }

    static String key(String ticker) {
        return ticker.toUpperCase();
    }

    static String key(String ticker, String investStyle) {
        return ticker.toUpperCase()
            + (investStyle != null && !investStyle.isBlank() ? "_" + investStyle : "");
    }

    static String filename(String ticker, String investStyle) {
        return investStyle != null && !investStyle.isBlank()
            ? ticker + "_" + investStyle + ".json"
            : ticker + ".json";
    }

    // ═══════════════════════════════════════════════════════════
    // 加载 / 保存
    // ═══════════════════════════════════════════════════════════

    @Override
    public Map<String, DiagnosisMemory.PastEntry> loadAll() {
        var loaded = new LinkedHashMap<String, DiagnosisMemory.PastEntry>();
        try (var files = Files.list(baseDir)) {
            files.filter(f -> f.toString().endsWith(".json") && !f.getFileName().toString().startsWith("."))
                .forEach(f -> {
                try {
                    String name = f.getFileName().toString().replace(".json", "");
                    String ticker, investStyle;
                    int lastUnderscore = name.lastIndexOf('_');
                    if (lastUnderscore > 0 && KNOWN_INVEST_STYLES.contains(name.substring(lastUnderscore + 1))) {
                        ticker = name.substring(0, lastUnderscore);
                        investStyle = name.substring(lastUnderscore + 1);
                    } else {
                        ticker = name;
                        investStyle = null;
                    }
                    String json = Files.readString(f);
                    JsonObject obj = JsonUtils.parseObject(json);
                    if (obj != null) {
                        int version = StoreFormat.readVersion(obj);
                        if (version > DiagnosisMemory.MEMORY_FORMAT_VERSION) {
                            LOG.warn("Memory entry {} uses format v{} > code v{} — 尽力解析（字段缺省兼容）",
                                f.getFileName(), version, DiagnosisMemory.MEMORY_FORMAT_VERSION);
                        }
                        String parsedStyle = obj.getString("investStyle");
                        if (parsedStyle == null || parsedStyle.isBlank())
                            parsedStyle = investStyle;
                        loaded.put(key(ticker, parsedStyle), new DiagnosisMemory.PastEntry(
                            ticker, parsedStyle,
                            obj.getString("market"), obj.getString("date"), obj.getString("decision"),
                            obj.getInt("confidence") != null ? obj.getInt("confidence") : 0,
                            obj.getInt("position") != null ? obj.getInt("position") : 0,
                            obj.getString("reasoning"),
                            Boolean.TRUE.equals(obj.get("pending")),
                            obj.getString("rawReturn"), obj.getString("alphaReturn"),
                            obj.getString("holdingDays"), obj.getString("reflection"),
                            obj.getString("reports"),
                            // 旧文件没有这两列 → 按"待验证"默认；过期日按日期+TTL 推出来，
                            // 这样旧记忆**不会永久占用**，也不会因缺字段被当成永久
                            obj.getInt("importance") != null
                                ? obj.getInt("importance") : DiagnosisMemory.DEFAULT_IMPORTANCE,
                            obj.getString("expiresAt") != null
                                ? obj.getString("expiresAt")
                                : legacyExpiresAt(obj.getString("date"),
                                    obj.getInt("importance") != null
                                        ? obj.getInt("importance")
                                        : DiagnosisMemory.DEFAULT_IMPORTANCE),
                            // 旧文件没有口径标记 → 空串 = 未标注，判为"未失效"（可证明才判死）
                            obj.getString("caliber") != null ? obj.getString("caliber") : ""
                        ));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse diagnosis memory entry: {}", e.getMessage());
                }
            });
        } catch (IOException ignored) {}
        return loaded;
    }

    /** 旧文件没有 expiresAt → 用「日期 + 该重要度的 TTL」推算（空 = 永久）。 */
    private String legacyExpiresAt(String date, int importance) {
        int days = DiagnosisMemory.ttlDaysFor(importance);
        if (days <= 0) return "";
        try {
            String d = date == null ? "" : date.strip();
            var base = d.length() >= 10
                ? java.time.LocalDate.parse(d.substring(0, 10))
                : java.time.LocalDate.now(clock);
            return base.plusDays(days).toString();
        } catch (RuntimeException e) {
            return java.time.LocalDate.now(clock).plusDays(days).toString();
        }
    }

    @Override
    public void save(DiagnosisMemory.PastEntry entry) {
        try {
            var m = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, DiagnosisMemory.MEMORY_FORMAT_VERSION);
            m.put("ticker", entry.ticker());
            m.put("investStyle", entry.investStyle());
            m.put("market", entry.market());
            m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            if (entry.rawReturn() != null) m.put("rawReturn", entry.rawReturn());
            if (entry.alphaReturn() != null) m.put("alphaReturn", entry.alphaReturn());
            if (entry.holdingDays() != null) m.put("holdingDays", entry.holdingDays());
            if (entry.reflection() != null) m.put("reflection", entry.reflection());
            if (entry.reportsJson() != null) m.put("reports", entry.reportsJson());
            m.put("importance", entry.importance());
            if (entry.expiresAt() != null) m.put("expiresAt", entry.expiresAt());
            if (entry.caliber() != null && !entry.caliber().isBlank()) m.put("caliber", entry.caliber());
            com.jujin.agent.config.AtomicFile.writeString(baseDir.resolve(filename(entry.ticker(), entry.investStyle())),
                JsonUtils.toJson(m));
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", entry.ticker(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 反思记忆副表
    // ═══════════════════════════════════════════════════════════

    private Path lastReflectionsFile() {
        return baseDir.resolve(".last_reflections.json");
    }

    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> REFLECTION_LOCKS =
        new java.util.concurrent.ConcurrentHashMap<>();

    private Object reflectionLock() {
        return REFLECTION_LOCKS.computeIfAbsent(
            lastReflectionsFile().toAbsolutePath().normalize(), k -> new Object());
    }

    private void writeLastReflectionsLocked(Map<String, String> reflections) throws IOException {
        var copy = new LinkedHashMap<String, Object>();
        StoreFormat.putVersion(copy, DiagnosisMemory.MEMORY_FORMAT_VERSION);
        copy.putAll(reflections);
        com.jujin.agent.config.AtomicFile.writeString(lastReflectionsFile(), JsonUtils.toJson(copy));
    }

    private LinkedHashMap<String, String> readLastReflectionsFile() {
        var loaded = new LinkedHashMap<String, String>();
        Path f = lastReflectionsFile();
        if (!Files.exists(f)) return loaded;
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(f));
            if (obj != null) {
                for (String key : obj.keySet()) {
                    if (StoreFormat.VERSION_KEY.equals(key)) continue; // 版本字段，非条目
                    String val = obj.getString(key);
                    if (val != null) loaded.put(key, val);
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to load lastReflections: {}", e.getMessage());
        }
        return loaded;
    }

    @Override
    public void saveLastReflections(Map<String, String> reflections) {
        synchronized (reflectionLock()) {
            try {
                writeLastReflectionsLocked(reflections);
            } catch (IOException e) {
                LOG.warn("Failed to persist lastReflections: {}", e.getMessage());
            }
        }
    }

    @Override
    public void saveLastReflection(String key, String reflection) {
        if (key == null || key.isBlank() || reflection == null) return;
        synchronized (reflectionLock()) {
            try {
                var merged = readLastReflectionsFile();
                merged.put(key, reflection);
                writeLastReflectionsLocked(merged);
            } catch (IOException e) {
                LOG.warn("Failed to persist lastReflection: {}", e.getMessage());
            }
        }
    }

    @Override
    public void deleteLastReflection(String key) {
        if (key == null || key.isBlank()) return;
        synchronized (reflectionLock()) {
            try {
                var merged = readLastReflectionsFile();
                if (merged.remove(key) == null) return;
                writeLastReflectionsLocked(merged);
            } catch (IOException e) {
                LOG.warn("Failed to delete lastReflection: {}", e.getMessage());
            }
        }
    }

    @Override
    public Map<String, String> loadLastReflections() {
        synchronized (reflectionLock()) {
            var loaded = readLastReflectionsFile();
            if (!loaded.isEmpty()) {
                LOG.info("Loaded {} lastReflections entries from disk", loaded.size());
            }
            return loaded;
        }
    }

    @Override
    public void delete(String ticker, String investStyle) {
        try {
            Files.deleteIfExists(baseDir.resolve(filename(ticker, investStyle)));
        } catch (IOException ignored) {}
    }
}
