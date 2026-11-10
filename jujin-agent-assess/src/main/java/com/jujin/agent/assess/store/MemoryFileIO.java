package com.jujin.agent.assess.store;

import com.jujin.agent.storage.StoreFormat;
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
 * 记忆文件的 IO 与迁移。
 */
final class MemoryFileIO {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryFileIO.class);
    private static final Set<String> KNOWN_INVEST_STYLES =
        Set.of("momentum", "value", "garp", "quant");

    private final Path baseDir;
    private final Map<String, DiagnosisMemory.PastEntry> cache;
    private final Map<String, String> lastReflections;

    private final java.time.Clock clock;

    MemoryFileIO(Path baseDir,
                 Map<String, DiagnosisMemory.PastEntry> cache,
                 Map<String, String> lastReflections) {
        this(baseDir, cache, lastReflections, java.time.Clock.systemDefaultZone());
    }

    MemoryFileIO(Path baseDir,
                 Map<String, DiagnosisMemory.PastEntry> cache,
                 Map<String, String> lastReflections,
                 java.time.Clock clock) {
        this.baseDir = baseDir;
        this.cache = cache;
        this.lastReflections = lastReflections;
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

    void loadAll() {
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
                        cache.put(key(ticker, parsedStyle), new DiagnosisMemory.PastEntry(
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

    void save(String ticker, DiagnosisMemory.PastEntry entry) {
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
            com.jujin.agent.storage.AtomicFile.writeString(baseDir.resolve(filename(entry.ticker(), entry.investStyle())),
                JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", ticker, e);
        }
    }

    /** 一次性：从旧位置 market/memory 迁移到 diagnosis/memory。 */
    void migrateFromOldLocation(Path homeDir) {
        Path oldDir = homeDir.resolve("market/memory");
        if (!Files.exists(oldDir)) return;
        boolean hasNewData = false;
        if (Files.exists(baseDir)) {
            try (var files = Files.list(baseDir)) {
                hasNewData = files.findAny().isPresent();
            } catch (IOException ignored) {}
        }
        if (hasNewData) {
            try (var files = Files.list(oldDir)) {
                files.forEach(f -> { try { Files.delete(f); } catch (IOException ignored) {} });
            } catch (IOException ignored) {}
            try { Files.delete(oldDir); } catch (IOException ignored) {}
            return;
        }
        try {
            Files.createDirectories(baseDir.getParent());
            try (var files = Files.list(oldDir)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Files.move(f, baseDir.resolve(f.getFileName()));
                }
            }
            Files.delete(oldDir);
            LOG.info("Migrated memory: {} → {}", oldDir, baseDir);
        } catch (IOException e) {
            LOG.warn("Memory directory migration failed: {}", e.getMessage());
        }
    }

    /** 一次性：遗留 {TICKER}.json → {TICKER}_value.json。隐藏文件（.last_reflections.json）跳过。 */
    void migrateLegacyFiles() {
        try (var files = Files.list(baseDir)) {
            files.filter(f -> f.toString().endsWith(".json") && !f.getFileName().toString().startsWith("."))
                .forEach(f -> {
                String name = f.getFileName().toString().replace(".json", "");
                int lastUnderscore = name.lastIndexOf('_');
                if (lastUnderscore > 0 && KNOWN_INVEST_STYLES.contains(name.substring(lastUnderscore + 1)))
                    return;
                try {
                    String json = Files.readString(f);
                    JsonObject obj = JsonUtils.parseObject(json);
                    if (obj != null && (obj.getString("investStyle") == null || obj.getString("investStyle").isBlank())) {
                        obj.put("investStyle", "value");
                        String newName = name + "_value.json";
                        com.jujin.agent.storage.AtomicFile.writeString(baseDir.resolve(newName), JsonUtils.stringify(obj));
                        Files.delete(f);
                        LOG.info("Migrated legacy memory file: {} → {}", name + ".json", newName);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to migrate legacy memory file {}: {}", name, e.getMessage());
                }
            });
        } catch (IOException ignored) {}
    }

    // ═══════════════════════════════════════════════════════════
    // 反思记忆副表
    // ═══════════════════════════════════════════════════════════

    private Path lastReflectionsFile() {
        return baseDir.resolve(".last_reflections.json");
    }

    void saveLastReflections() {
        try {
            var copy = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(copy, DiagnosisMemory.MEMORY_FORMAT_VERSION);
            for (var e : lastReflections.entrySet()) {
                copy.put(e.getKey(), e.getValue());
            }
            com.jujin.agent.storage.AtomicFile.writeString(lastReflectionsFile(), JsonUtils.stringify(copy));
        } catch (IOException e) {
            LOG.warn("Failed to persist lastReflections: {}", e.getMessage());
        }
    }

    void loadLastReflections() {
        Path f = lastReflectionsFile();
        if (!Files.exists(f)) return;
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(f));
            if (obj != null) {
                for (String key : obj.keySet()) {
                    if (StoreFormat.VERSION_KEY.equals(key)) continue; // 版本字段，非条目
                    String val = obj.getString(key);
                    if (val != null) lastReflections.put(key, val);
                }
                LOG.info("Loaded {} lastReflections entries from disk", lastReflections.size());
            }
        } catch (Exception e) {
            LOG.warn("Failed to load lastReflections: {}", e.getMessage());
        }
    }

    void deleteFile(String ticker, String investStyle) {
        try {
            Files.deleteIfExists(baseDir.resolve(filename(ticker, investStyle)));
        } catch (IOException ignored) {}
    }
}
