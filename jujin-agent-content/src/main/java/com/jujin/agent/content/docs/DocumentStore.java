package com.jujin.agent.content.docs;

import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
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
 * <p><b>落哪一层</b>：{@code accounts/<id>/documents/}（Layer 4，可重建）—— 不是
 * {@code store/}。抽取结果随时可由源重建，放"不可丢"层只会让备份变大。
 *
 * <p><b>账户维度</b>：抽取正文与索引都按 accountId 分区；`doc_search` 只能搜到
 * 本账户抓取/投喂/存档的内容。旧全局 {@code outputs/extract} 首次启动时归入
 * {@code local}。
 *
 * <p><b>去重靠内容哈希</b>：同一页抓两次 → 同一个 {@code <sha256>.txt}，天然幂等；
 * 索引里按 {@code ref.id} 也幂等（同 id 覆盖），所以索引不会因重抓而膨胀。
 */
public final class DocumentStore {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentStore.class);

    /** 索引文件名（JSONL，追加式；同 id 覆盖由读取侧处理）。 */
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

    private final Path home;

    @Inject
    public DocumentStore(@Inject("homeDir") Path baseDir) {
        this.home = baseDir;
        migrateLegacyOnce();
    }

    /**
     * 物化一段正文到指定账户。
     *
     * @return 来源锚点（含内容哈希与正文路径可推导的 id）
     */
    public SourceRef materialize(String accountId, Kind kind, String uri, String title, String text,
                                 boolean truncated, String publishedAt) {
        Path dir = dir(accountId);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warn("抽取目录创建失败 {}: {}", dir, e.getMessage());
        }
        String content = text == null ? "" : text;
        String sha = sha256(content);
        Path file = dir.resolve(sha + ".txt");
        try {
            if (!Files.exists(file)) {
                AtomicFile.writeString(file, content);
            }
        } catch (IOException e) {
            LOG.warn("抽取物化写盘失败（不阻断本次调用）: {}", e.getMessage());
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
        Path file = dir(accountId).resolve(sha256 + ".txt");
        if (!Files.exists(file)) return Optional.empty();
        try {
            return Optional.of(Files.readString(file));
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

    /** 正文文件所在路径（供 read_document / 诊断引用）。 */
    public Path textPath(String accountId, String sha256) {
        return dir(accountId).resolve(sha256 + ".txt");
    }

    private Path dir(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("文档物化必须指定账户（不能落到共享命名空间）");
        }
        return home.resolve(StoragePaths.accountDocuments(accountId));
    }

    // ── 索引读写 ────────────────────────────────────────────

    private void appendIndex(String accountId, SourceRef ref) {
        try {
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("id", ref.id());
            m.put("kind", ref.kind().name());
            m.put("uri", ref.uri());
            m.put("title", ref.title());
            m.put("sha256", ref.sha256());
            m.put("chars", ref.chars());
            m.put("truncated", ref.truncated());
            m.put("publishedAt", ref.publishedAt());
            m.put("fetchedAt", ref.fetchedAt().toString());
            // 追加写（不做原子覆盖）：JSONL 的价值就是"只追加"，
            // 撕裂行由 readIndex 的逐行容错兜住（派生数据不值得为一行崩整表）
            Files.writeString(dir(accountId).resolve(INDEX_FILE),
                JsonUtils.stringify(m) + "\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("索引追加失败（不影响物化）: {}", e.getMessage());
        }
    }

    private List<SourceRef> readIndex(String accountId) {
        Path f = dir(accountId).resolve(INDEX_FILE);
        if (!Files.exists(f)) return List.of();
        var byId = new java.util.LinkedHashMap<String, SourceRef>();
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    var o = JsonUtils.parseObject(line);
                    var ref = new SourceRef(
                        o.getString("id"),
                        Kind.valueOf(o.getString("kind")),
                        o.getString("uri"),
                        o.getString("title"),
                        o.getString("sha256"),
                        o.getInt("chars") == null ? 0 : o.getInt("chars"),
                        Boolean.TRUE.equals(o.getBoolean("truncated")),
                        o.getString("publishedAt"),
                        Instant.parse(o.getString("fetchedAt")));
                    byId.put(ref.id(), ref);   // 同 id 后者覆盖
                } catch (RuntimeException ignored) {
                    // 单行坏了跳过多 —— 索引是派生数据，不值得为一行崩掉整表
                }
            }
        } catch (IOException e) {
            LOG.warn("索引读取失败: {}", e.getMessage());
            return List.of();
        }
        return new ArrayList<>(byId.values());
    }

    /** 旧全局 {@code outputs/extract} 归入 local（只做一次；目标有数据就不覆盖）。 */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.OUTPUTS_EXTRACT);
        if (!Files.isDirectory(legacy)) return;
        Path target = dir(com.jujin.agent.storage.AccountContext.LOCAL_ID);
        try {
            boolean hasData = false;
            if (Files.isDirectory(target)) {
                try (var existing = Files.list(target)) {
                    hasData = existing.findAny().isPresent();
                }
            }
            if (hasData) return;
            Files.createDirectories(target);
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Path dest = target.resolve(f.getFileName());
                    if (!Files.exists(dest)) Files.move(f, dest);
                }
            }
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("旧抽取语料迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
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
