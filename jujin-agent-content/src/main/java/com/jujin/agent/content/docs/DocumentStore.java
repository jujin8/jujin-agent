package com.jujin.agent.content.docs;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.db.AccountDatabasePort;
import com.jujin.agent.storage.db.AccountDatabases;
import com.jujin.agent.storage.object.FileObjectStorage;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 抽取物化通道 —— 把"抓来的网页"和"用户投喂的文件"落到同一处，并留下**可复核锚点**。
 *
 * <p><b>为什么必须落盘</b>：`web_fetch` 若只把正文塞进上下文，用完即弃。后果有三：
 * <ol>
 *   <li>报告里写"据某券商测算…"**无法复核**（URL 与抓取时间都没留）</li>
 *   <li>不进检索 → 下次同类问题要**重抓**，还可能抓到不同内容（破坏可复现）</li>
 *   <li>同一页被反复抓（浪费往返）</li>
 * </ol>
 *
 * <p><b>落哪一层</b>：对象存储 bucket {@code accounts}、key {@code <id>/documents/}。
 * 正文可重建，放"不可丢"层只会让备份变大。
 *
 * <p><b>账户维度</b>：正文按 accountId 落对象存储；索引元数据落账户库
 * {@code document_index}（本地 SQLite / cloud Postgres），这样多副本追加不会丢条目。
 * `doc_search` 只能搜到本账户抓取/投喂/存档的内容。旧全局 {@code outputs/extract}
 * 首次启动时归入 {@code local}。
 *
 * <p><b>去重靠内容哈希</b>：同一页抓两次 → 同一个 {@code <sha256>.txt}，天然幂等；
 * 索引里按 {@code ref.id} 也幂等（同 id 覆盖），所以索引不会因重抓而膨胀。
 */
public final class DocumentStore {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentStore.class);

    private static final String BUCKET = "accounts";
    private static final String DOCUMENTS = "documents";
    private static final String INDEX_FILE = "index.jsonl";

    /** 来源类型。 */
    public enum Kind {
        /** 网页抓取。 */
        WEB,
        /** 用户投喂的文件。 */
        UPLOAD,
        /** 系统产物（报告等）。 */
        ARTIFACT
    }

    /**
     * 来源锚点 —— 报告里每条引用都指向一条 {@code SourceRef}。
     *
     * @param id          稳定标识（{@code WEB:url} / {@code UPLOAD:sha256}）
     * @param kind        来源类型
     * @param uri         URL 或文件名（人可读）
     * @param title       标题（网页 title / 文件名）
     * @param sha256      正文内容哈希（去重键）
     * @param chars       正文长度
     * @param truncated   是否被截断（**显式**，否则模型以为读全了）
     * @param publishedAt 原文发布时间（能解析到就填，解析不到留空 —— 不伪造）
     * @param fetchedAt   抓取/投喂时刻
     */
    public record SourceRef(String id, Kind kind, String uri, String title, String sha256,
                            int chars, boolean truncated, String publishedAt, Instant fetchedAt) {}

    private final ObjectStoragePort objects;
    private final AccountDatabasePort databases;
    private final Path home;

    @Inject
    public DocumentStore(ObjectStoragePort objects, AccountDatabasePort databases,
                         @Inject("homeDir") Path home) {
        this.objects = objects;
        this.databases = databases;
        this.home = home;
        migrateLegacyOnce();
        cleanupLegacyIndexObjects();
    }

    /** 测试/旧调用便捷构造：文件系统对象存储 + 本地账户库。 */
    public DocumentStore(Path home) {
        this(new FileObjectStorage(home), new AccountDatabases(home), home);
    }

    /**
     * 物化一段正文到指定账户。
     *
     * @return 来源锚点（含内容哈希与对象键可推导的 id）
     */
    public SourceRef materialize(String accountId, Kind kind, String uri, String title, String text,
                                 boolean truncated, String publishedAt) {
        String content = text == null ? "" : text;
        String sha = sha256(content);
        try {
            objects.put(BUCKET, bodyKey(accountId, sha), content.getBytes(StandardCharsets.UTF_8),
                "text/plain; charset=utf-8");
        } catch (IOException e) {
            // 正文没写成功就不能写索引：否则会留下指向空正文的索引行
            throw new IllegalStateException("抽取物化写对象存储失败: " + e.getMessage(), e);
        }

        String id = kind.name() + ":" + (kind == Kind.WEB ? uri : sha);
        var ref = new SourceRef(id, kind, uri, title, sha, content.length(),
            truncated, publishedAt, Instant.now());
        appendIndex(accountId, ref);
        return ref;
    }

    /** 按哈希取回正文（命中缓存时省一次往返）。 */
    public Optional<String> textOf(String accountId, String sha256) {
        if (sha256 == null || sha256.isBlank()) return Optional.empty();
        try {
            return objects.get(BUCKET, bodyKey(accountId, sha256))
                .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** 某账户索引条目数（观测用）。 */
    public int indexSize(String accountId) {
        return readIndex(accountId).size();
    }

    /** 列出某账户索引（按写入顺序；同 id 只保留最新一条）。 */
    public List<SourceRef> list(String accountId) {
        return readIndex(accountId);
    }

    /** 按 id 查某账户的锚点。 */
    public Optional<SourceRef> find(String accountId, String id) {
        return readIndex(accountId).stream().filter(r -> r.id().equals(id)).findFirst();
    }

    /**
     * 校验某账户的文档索引与对象正文是否一致。只读检查，不删除/补写任何数据。
     *
     * <p>检查项：索引行正文存在、SHA-256 一致、字符数一致；对象正文是否有索引；
     * 是否还残留旧的 {@code documents/index.jsonl} 对象。
     */
    public IndexAudit audit(String accountId) {
        ensureIndexMigrated(accountId);
        var refs = readIndex(accountId);
        var issues = new ArrayList<IndexAudit.Issue>();
        String prefix = requireAccount(accountId) + "/" + DOCUMENTS + "/";
        var indexedSha = new HashSet<String>();
        for (SourceRef ref : refs) {
            indexedSha.add(ref.sha256());
            String key = bodyKey(accountId, ref.sha256());
            try {
                var body = objects.get(BUCKET, key);
                if (body.isEmpty()) {
                    issues.add(new IndexAudit.Issue("MISSING_BODY", key,
                        "索引 " + ref.id() + " 指向的正文不存在"));
                    continue;
                }
                String text = new String(body.get(), StandardCharsets.UTF_8);
                if (!sha256(text).equals(ref.sha256())) {
                    issues.add(new IndexAudit.Issue("HASH_MISMATCH", key,
                        "正文哈希与索引不一致"));
                }
                if (text.length() != ref.chars()) {
                    issues.add(new IndexAudit.Issue("CHARS_MISMATCH", key,
                        "正文字符数 " + text.length() + " != 索引 " + ref.chars()));
                }
            } catch (IOException e) {
                issues.add(new IndexAudit.Issue("STORAGE_ERROR", key, e.getMessage()));
            }
        }

        int bodies = 0;
        try {
            for (var info : objects.list(BUCKET, prefix)) {
                String key = info.key();
                if (key.endsWith("/" + INDEX_FILE)) {
                    issues.add(new IndexAudit.Issue("LEGACY_INDEX_OBJECT", key,
                        "旧索引对象仍存在，应在迁移后清理"));
                    continue;
                }
                if (!key.endsWith(".txt")) continue;
                bodies++;
                String name = key.substring(key.lastIndexOf('/') + 1);
                String sha = name.substring(0, name.length() - 4);
                if (!indexedSha.contains(sha)) {
                    issues.add(new IndexAudit.Issue("ORPHAN_BODY", key,
                        "正文对象没有被任何索引行引用"));
                }
            }
        } catch (IOException e) {
            issues.add(new IndexAudit.Issue("STORAGE_ERROR", prefix, e.getMessage()));
        }
        return new IndexAudit(accountId, refs.size(), bodies, List.copyOf(issues));
    }

    /**
     * 修复该账户可安全修复的索引问题。默认只计划；调用方必须显式 apply。
     *
     * @param pruneDangling true 时才删除“正文不存在”的索引行；正文缺失本身无法修复
     */
    public List<IndexRepair.Action> repair(String accountId, boolean apply, boolean pruneDangling) {
        ensureIndexMigrated(accountId);
        var actions = new ArrayList<IndexRepair.Action>();
        var db = databases.forAccount(accountId);
        for (SourceRef ref : readIndex(accountId)) {
            String key = bodyKey(accountId, ref.sha256());
            try {
                if (objects.get(BUCKET, key).isEmpty()) {
                    if (pruneDangling) {
                        actions.add(new IndexRepair.Action("PRUNE_DANGLING_DOCUMENT",
                            ref.id(), "正文不存在，删除悬空索引行"));
                        if (apply) {
                            db.execute("DELETE FROM document_index WHERE account_id = ? AND doc_id = ?",
                                accountId, ref.id());
                        }
                    }
                    continue;
                }
                String text = new String(objects.get(BUCKET, key).orElseThrow(), StandardCharsets.UTF_8);
                if (!sha256(text).equals(ref.sha256()) || text.length() != ref.chars()) {
                    // 正文存在但内容与元数据不符：不自动改写，留给人工判断
                    continue;
                }
            } catch (IOException e) {
                LOG.warn("索引修复跳过 {}: {}", key, e.getMessage());
            }
        }

        String legacyKey = indexKey(accountId);
        try {
            if (objects.get(BUCKET, legacyKey).isPresent()) {
                actions.add(new IndexRepair.Action("DELETE_LEGACY_INDEX", legacyKey,
                    "旧对象索引已迁入账户库"));
                if (apply) objects.delete(BUCKET, legacyKey);
            }
        } catch (IOException e) {
            LOG.warn("旧索引对象修复失败 {}: {}", legacyKey, e.getMessage());
        }
        return List.copyOf(actions);
    }

    private String bodyKey(String accountId, String sha256) {
        return requireAccount(accountId) + "/" + DOCUMENTS + "/" + sha256 + ".txt";
    }

    private String indexKey(String accountId) {
        return requireAccount(accountId) + "/" + DOCUMENTS + "/" + INDEX_FILE;
    }

    // ── 索引读写 ────────────────────────────────────────────

    private void appendIndex(String accountId, SourceRef ref) {
        ensureIndexMigrated(accountId);
        var db = databases.forAccount(accountId);
        String sql = "INSERT INTO document_index(account_id, doc_id, doc_kind, uri, title, "
            + "sha256, chars, truncated, published_at, fetched_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            + db.dialect().upsertClause(
                java.util.List.of("account_id", "doc_id"),
                java.util.List.of("doc_kind", "uri", "title", "sha256", "chars",
                    "truncated", "published_at", "fetched_at"));
        try {
            db.execute(sql, accountId, ref.id(), ref.kind().name(), ref.uri(), ref.title(),
                ref.sha256(), ref.chars(), ref.truncated(), ref.publishedAt(),
                ref.fetchedAt().toEpochMilli());
        } catch (RuntimeException e) {
            // 索引没写成功就不能对调用方宣称已物化；正文成为孤儿，由 audit 报出
            throw new IllegalStateException("文档索引写入失败: " + e.getMessage(), e);
        }
    }

    private List<SourceRef> readIndex(String accountId) {
        ensureIndexMigrated(accountId);
        try {
            return databases.forAccount(accountId).query(
                    "SELECT doc_id, doc_kind, uri, title, sha256, chars, truncated, "
                        + "published_at, fetched_at FROM document_index "
                        + "WHERE account_id = ? ORDER BY fetched_at", accountId)
                .list(Row.class).stream()
                .map(r -> new SourceRef(
                    r.asString("doc_id"),
                    Kind.valueOf(r.asString("doc_kind")),
                    r.asString("uri"),
                    r.asString("title"),
                    r.asString("sha256"),
                    r.asInt("chars") == null ? 0 : r.asInt("chars"),
                    Boolean.TRUE.equals(r.asBoolean("truncated")),
                    r.asString("published_at"),
                    Instant.ofEpochMilli(r.asLong("fetched_at"))))
                .toList();
        } catch (RuntimeException e) {
            LOG.warn("索引读取失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 旧版本索引在对象存储的 {@code <id>/documents/index.jsonl}；首次访问时搬到
     * 账户库的 {@code document_index}，然后删掉旧对象。
     *
     * <p>使用 `ON CONFLICT DO NOTHING` 迁移：库里已有更新的同 id 行时不被旧索引覆盖。
     */
    private void ensureIndexMigrated(String accountId) {
        var db = databases.forAccount(accountId);
        String legacyKey = requireAccount(accountId) + "/" + DOCUMENTS + "/" + INDEX_FILE;
        try {
            var legacy = objects.get(BUCKET, legacyKey);
            if (legacy.isEmpty()) return;
            for (String line : new String(legacy.get(), StandardCharsets.UTF_8).split("\\R")) {
                if (line.isBlank()) continue;
                try {
                    var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                    var ref = new SourceRef(
                        o.getString("id"), Kind.valueOf(o.getString("kind")),
                        o.getString("uri"), o.getString("title"), o.getString("sha256"),
                        o.getInt("chars") == null ? 0 : o.getInt("chars"),
                        Boolean.TRUE.equals(o.getBoolean("truncated")),
                        o.getString("publishedAt"), Instant.parse(o.getString("fetchedAt")));
                    insertLegacyRow(db, accountId, ref);
                } catch (RuntimeException ignored) {
                    // 坏行跳过；索引是派生数据
                }
            }
            objects.delete(BUCKET, legacyKey);
        } catch (IOException e) {
            LOG.warn("旧索引迁移失败: {}", e.getMessage());
        }
    }

    /** 迁移旧 JSONL 行时只补缺，不覆盖账户库里已有的新数据。 */
    private void insertLegacyRow(com.jujin.freeway.db.Database db, String accountId, SourceRef ref) {
        db.execute("INSERT INTO document_index(account_id, doc_id, doc_kind, uri, title, "
                + "sha256, chars, truncated, published_at, fetched_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (account_id, doc_id) DO NOTHING",
            accountId, ref.id(), ref.kind().name(), ref.uri(), ref.title(),
            ref.sha256(), ref.chars(), ref.truncated(), ref.publishedAt(),
            ref.fetchedAt().toEpochMilli());
    }

    /**
     * 启动时扫描所有账户的旧 {@code documents/index.jsonl} 对象。
     * 迁移完成后立即删除；这是派生索引，不能留在对象存储里成为第二真值。
     */
    private void cleanupLegacyIndexObjects() {
        try {
            for (var info : objects.list(BUCKET, "")) {
                String key = info.key();
                if (!key.endsWith("/" + DOCUMENTS + "/" + INDEX_FILE)) continue;
                int slash = key.indexOf('/');
                if (slash <= 0) continue;
                String accountId = key.substring(0, slash);
                if (!StoragePaths.isValidAccountId(accountId)) continue;
                ensureIndexMigrated(accountId);
            }
        } catch (IOException e) {
            LOG.warn("旧索引对象清理失败: {}", e.getMessage());
        }
    }

    /** 旧全局 {@code outputs/extract} 归入 local（只做一次；目标有数据就不覆盖）。 */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.OUTPUTS_EXTRACT);
        if (!Files.isDirectory(legacy)) return;
        String prefix = "local/" + DOCUMENTS + "/";
        try {
            if (!objects.list(BUCKET, prefix).isEmpty()) return;
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    if (!Files.isRegularFile(f)) continue;
                    objects.put(BUCKET, prefix + f.getFileName(),
                        Files.readAllBytes(f), "application/octet-stream");
                    Files.delete(f);
                }
            }
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("旧抽取语料迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }

    private static String requireAccount(String accountId) {
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException("文档物化必须指定合法账户: " + accountId);
        }
        return accountId;
    }

    static String sha256(String text) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
