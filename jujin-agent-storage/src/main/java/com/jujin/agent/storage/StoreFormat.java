package com.jujin.agent.storage;


import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 存储格式版本统一工具 — 所有持久化格式的版本读写统一走这里，避免各 store 自造轮子。
 *
 * <h3>三种载体</h3>
 * <ol>
 *   <li><b>JSON 整文件</b>：顶层 {@code "v": N} 字段（缺省视为 v1）。</li>
 *   <li><b>JSONL 文件</b>：首行 {@code {"_meta":{"v":N,"kind":"<格式名>"}}}，
 *       文件创建时写入一次（append-only 安全）；旧文件无头行视为 v1。</li>
 *   <li><b>数据库（SQLite 主库）</b>：{@code app_meta(k,v)} 键值表，约定键 {@code schema:<table>}
 *       记录表结构版本、{@code data:<store>} 记录数据语义版本。</li>
 * </ol>
 *
 * <p>版本是"事实记录 + 变更信号"，不是自动迁移框架：
 * 读到更高版本时记 WARN（调用方决定拒读或尽力解析），格式破坏性变更由迭代代码自行处理。
 */
public final class StoreFormat {

    private static final Logger LOG = LoggerFactory.getLogger(StoreFormat.class);

    /** JSON 整文件版本字段名。 */
    public static final String VERSION_KEY = "v";

    /** JSONL 首行元头对象键。 */
    public static final String META_KEY = "_meta";

    private StoreFormat() {}

    // ═══════════════════════════════════════════════════════════════
    // JSON 整文件
    // ═══════════════════════════════════════════════════════════════

    /** 读 JSON 对象版本；无 "v" 字段（旧格式）→ 1。 */
    public static int readVersion(JsonObject obj) {
        if (obj == null) return 1;
        Integer v = obj.getInt(VERSION_KEY);
        return v != null && v > 0 ? v : 1;
    }

    /** 读 JSON 对象版本（Map 形态）；无 "v" 字段 → 1。 */
    public static int readVersion(Map<String, Object> obj) {
        if (obj == null) return 1;
        Object v = obj.get(VERSION_KEY);
        return v instanceof Integer i && i > 0 ? i : 1;
    }

    /** 向 JsonObject 写入版本字段。 */
    public static void putVersion(JsonObject obj, int v) {
        if (obj != null) obj.put(VERSION_KEY, v);
    }

    /** 向 Map 写入版本字段。 */
    public static void putVersion(Map<String, Object> m, int v) {
        if (m != null) m.put(VERSION_KEY, v);
    }

    // ═══════════════════════════════════════════════════════════════
    // JSONL 头行
    // ═══════════════════════════════════════════════════════════════

    /** 构造 JSONL 头行：{@code {"_meta":{"v":N,"kind":"<kind>"}}}。 */
    public static String metaLine(String kind, int version) {
        return "{\"" + META_KEY + "\":{\"" + VERSION_KEY + "\":" + version
            + ",\"kind\":\"" + kind + "\"}}";
    }

    /** 该行是否为 JSONL 元头行。 */
    public static boolean isMetaLine(String line) {
        if (line == null) return false;
        String s = line.strip();
        return s.startsWith("{\"" + META_KEY + "\":") || s.startsWith("{\"" + META_KEY + "\" :");
    }

    /**
     * 文件不存在时写入头行（CREATE_NEW 防并发双写）。
     * 旧文件（无头行）保持原样——读侧按 v1 兼容处理。
     */
    public static void writeMetaIfAbsent(Path file, String kind, int version) {
        if (Files.exists(file)) return;
        try {
            Files.writeString(file, metaLine(kind, version) + "\n",
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (java.nio.file.FileAlreadyExistsException e) {
            // 并发创建（另一进程/线程先到）— 已含头行，忽略
        } catch (IOException e) {
            LOG.debug("StoreFormat: meta write skipped for {}: {}", file.getFileName(), e.getMessage());
        }
    }

    /** 读文件头行版本；无文件或非头行开头（旧格式）→ empty。 */
    public static Optional<Integer> metaVersion(Path file) {
        if (!Files.exists(file)) return Optional.empty();
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                if (!isMetaLine(line)) return Optional.empty();
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) return Optional.empty();
                JsonObject meta = obj.getObject(META_KEY);
                if (meta == null) return Optional.empty();
                Integer v = meta.getInt(VERSION_KEY);
                return v != null && v > 0 ? Optional.of(v) : Optional.empty();
            }
        } catch (IOException e) {
            LOG.debug("StoreFormat: meta read failed for {}: {}", file.getFileName(), e.getMessage());
        }
        return Optional.empty();
    }

    /** 过滤掉 JSONL 头行（保留数据行）。 */
    public static List<String> stripMeta(List<String> lines) {
        if (lines == null || lines.isEmpty()) return lines;
        int head = isMetaLine(lines.get(0)) ? 1 : 0;
        return head == 0 ? lines : new ArrayList<>(lines.subList(head, lines.size()));
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据库 — app_meta 键值表（现行 SQLite；H2 时代结构相同）
    // ═══════════════════════════════════════════════════════════════

    private static final String DDL_META = """
        CREATE TABLE IF NOT EXISTS app_meta (
            k VARCHAR(64) PRIMARY KEY,
            v VARCHAR(255)
        )""";

    /**
     * 只建 {@code app_meta} 表，不写任何版本键 —— 供迁移工具等"需要表结构但
     * 不应引入自造键"的场景使用（DDL 与生产同源，避免两处漂移）。
     */
    public static void ensureMetaTable(Database db) {
        db.execute(DDL_META);
    }

    /**
     * 确保某键的版本与期望一致（尽力而为，任何异常不阻断启动）：
     * <ul>
     *   <li>表不存在 → 创建；键不存在 → 写入当前版本</li>
     *   <li>键已存在且版本不一致 → WARN（迁移/重建由调用方决策）</li>
     * </ul>
     */
    public static void ensureDbVersion(Database db, String key, int expected) {
        try {
            db.execute(DDL_META);
            Integer existing = db.query("SELECT v FROM app_meta WHERE k = :k")
                .bind("k", key)
                .one(Row.class)
                .map(r -> parseVersion(r.asString("v")))
                .orElse(null);
            if (existing == null) {
                // 方言无关的 upsert：现行 SQLite 渲染 ON CONFLICT … EXCLUDED（H2 时代曾渲染 ON DUPLICATE KEY UPDATE）
                db.query("INSERT INTO app_meta (k, v) VALUES (:k, :v)"
                        + db.dialect().upsertClause(List.of("k"), List.of("v")))
                    .bind("k", key).bind("v", String.valueOf(expected))
                    .execute();
            } else if (existing != expected) {
                LOG.warn("{}: 存储版本 {} != 代码期望版本 {} — 请按迭代要求迁移/重建该存储",
                    key, existing, expected);
            }
        } catch (Exception e) {
            LOG.debug("StoreFormat: db version check skipped for {}: {}", key, e.getMessage());
        }
    }

    /** 读某键版本；缺行 → 1。 */
    public static int dbVersion(Database db, String key) {
        try {
            Integer v = db.query("SELECT v FROM app_meta WHERE k = :k")
                .bind("k", key)
                .one(Row.class)
                .map(r -> parseVersion(r.asString("v")))
                .orElse(null);
            return v != null && v > 0 ? v : 1;
        } catch (Exception e) {
            LOG.debug("StoreFormat: db version read skipped for {}: {}", key, e.getMessage());
            return 1;
        }
    }

    private static Integer parseVersion(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
