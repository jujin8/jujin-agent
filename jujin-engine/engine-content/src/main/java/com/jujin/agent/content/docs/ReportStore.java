package com.jujin.agent.content.docs;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.agent.content.docs.DocumentStore.Kind;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 报告草稿 + 存档 —— **生成与落盘是两件事，中间夹着一次用户决定**。
 *
 * <p><b>草稿按账户只在内存</b>：{@code write_report} 产出的正文暂存在这里
 * （按内容哈希作 {@code reportId}），每个账户最多保留 {@link #MAX_DRAFTS} 份，
 * 最旧的被挤掉。会话结束仍未存档的报告**自然丢弃** —— 这正是"不落盘"该有的样子。
 *
 * <p><b>为什么需要草稿而不是让模型重传</b>：用户可能在几轮之后才说"存一下"。
 * 如果存档要求模型把几万字报告重新放进参数，这条设计在工程上就不成立（token 与出错率都不可接受）。
 * 一个 id 就够。
 *
 * <p><b>引用校验</b>：报告声明的 {@code sources[]} 会对照 {@link DocumentStore} 的锚点检查。
 * 引用了不存在的来源只**告警不阻断**（报告仍有价值），但会把不存在的 id 回给模型 ——
 * 让"结论哪来的"这件事可纠正。
 *
 * <p><b>账户维度</b>：草稿、对象键（{@code <id>/reports/...}）和 id 查找都带
 * accountId；A 账户的 reportId 在 B 账户下不存在，不能靠猜 id 取到别人的报告。
 * 正文落 {@link ObjectStoragePort}，本地/云端同一套路径语义。
 */
public final class ReportStore {

    private static final Logger LOG = LoggerFactory.getLogger(ReportStore.class);

    private static final String BUCKET = "accounts";
    private static final String REPORTS = "reports";

    /** 每个账户在内存中最多保留的草稿数。 */
    public static final int MAX_DRAFTS = 20;

    /** 生成好的报告草稿（**未落盘**）。 */
    public record Draft(String reportId, String title, String markdown,
                        List<String> sources, Instant createdAt) {}

    /** 存档结果（md/html 的对象键）。 */
    public record Saved(String reportId, String mdKey, String htmlKey, boolean indexed,
                        List<String> unknownSources) {}

    private final ObjectStoragePort objects;
    private final AccountDatabasePort databases;
    private final Path home;
    private final DocumentStore docs;
    /** 账户 → LRU 草稿；每个账户独立上限。 */
    private final Map<String, LinkedHashMap<String, Draft>> drafts = new LinkedHashMap<>();

    @Inject
    public ReportStore(ObjectStoragePort objects, AccountDatabasePort databases,
                       @Inject("homeDir") Path home, DocumentStore docs) {
        this.objects = objects;
        this.databases = databases;
        this.home = home;
        this.docs = docs;
        migrateLegacyOnce();
    }

    /** 生成草稿（不落盘）。 */
    public synchronized Draft draft(String accountId, String title, String markdown, List<String> sources) {
        requireAccount(accountId);
        String md = markdown == null ? "" : markdown;
        String id = "report:" + DocumentStore.sha256((title == null ? "" : title) + "\n" + md);
        var d = new Draft(id, title, md, sources == null ? List.of() : List.copyOf(sources), Instant.now());
        draftsOf(accountId).put(id, d);
        return d;
    }

    /** 取草稿。 */
    public synchronized Optional<Draft> find(String accountId, String reportId) {
        requireAccount(accountId);
        return Optional.ofNullable(draftsOf(accountId).get(reportId));
    }

    /** 某账户当前内存里的草稿数（观测/测试用）。 */
    public synchronized int draftCount(String accountId) {
        requireAccount(accountId);
        return draftsOf(accountId).size();
    }

    /**
     * 存档 —— **这一步是用户的决定**，不是 agent 的自作主张。
     *
     * @param accountId 账户（决定草稿命名空间与对象键前缀）
     * @param reportId  草稿 id
     * @param index     是否登记进本地检索（索引是落盘的派生）
     */
    public Saved save(String accountId, String reportId, boolean index) throws IOException {
        requireAccount(accountId);
        Draft d;
        synchronized (this) {
            d = draftsOf(accountId).get(reportId);
        }
        if (d == null) {
            throw new IOException("报告草稿不存在或已过期（" + reportId
                + "）—— 请重新生成一次再存");
        }
        var unknown = new ArrayList<String>();
        if (docs != null) {
            for (String s : d.sources()) {
                if (docs.find(accountId, s).isEmpty()) unknown.add(s);
            }
        }

        String slug = slugify(d.title());
        String mdKey = prefix(accountId) + "agent-" + LocalDate.now() + "-" + slug + ".md";
        String htmlKey = prefix(accountId) + "agent-" + LocalDate.now() + "-" + slug + ".html";

        objects.put(BUCKET, mdKey, mdContent(d).getBytes(StandardCharsets.UTF_8),
            "text/markdown; charset=utf-8");
        // HTML 是 Markdown 的派生视图：不再落第二份对象，读取时按需渲染。

        boolean indexed = false;
        if (index && docs != null) {
            docs.materialize(accountId, Kind.ARTIFACT, fileName(mdKey), d.title(),
                d.markdown(), false, LocalDate.now().toString());
            indexed = true;
        }
        upsertIndex(accountId, d, mdKey, htmlKey, indexed);
        LOG.info("报告已存档: {} ({} chars, indexed={})", mdKey, d.markdown().length(), indexed);
        return new Saved(reportId, mdKey, htmlKey, indexed, List.copyOf(unknown));
    }

    /** 从存档 Markdown 的 YAML 头取 sources[]（兼容手写/旧报告）。 */
    public static List<String> sourcesOfMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) return List.of();
        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        if (lines.length == 0 || !"---".equals(lines[0].strip())) return List.of();
        var out = new ArrayList<String>();
        boolean inSources = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if ("---".equals(line.strip())) break;
            if ("sources:".equals(line.strip())) {
                inSources = true;
                continue;
            }
            if (inSources) {
                if (line.startsWith("  - ")) {
                    String id = line.substring(4).strip();
                    if (id.length() >= 2 && ((id.startsWith("\"") && id.endsWith("\""))
                            || (id.startsWith("'") && id.endsWith("'")))) {
                        id = id.substring(1, id.length() - 1);
                    }
                    if (!id.isBlank()) out.add(id);
                } else if (!line.startsWith(" ")) {
                    break;
                }
            }
        }
        return List.copyOf(out);
    }

    /** 来源 id → 可展示卡片；找不到的 id 明确标成未命中，不伪造标题。 */
    public java.util.List<MarkdownHtml.SourceCard> sourceCardsFor(String accountId,
                                                                  List<String> sources) {
        if (sources == null || sources.isEmpty()) return List.of();
        var cards = new ArrayList<MarkdownHtml.SourceCard>(sources.size());
        for (String id : sources) {
            Optional<DocumentStore.SourceRef> ref = docs == null
                ? Optional.empty() : docs.find(accountId, id);
            if (ref.isEmpty()) {
                cards.add(new MarkdownHtml.SourceCard(id, id, "", "", "",
                    "未在本地索引找到该来源"));
                continue;
            }
            var r = ref.get();
            String url = MarkdownHtml.isHttp(r.uri()) ? r.uri() : "";
            String summary = docs.textOf(accountId, r.sha256())
                .map(t -> t.replaceAll("\\s+", " ").strip())
                .map(t -> t.length() <= 300 ? t : t.substring(0, 300) + "…")
                .orElse("");
            cards.add(new MarkdownHtml.SourceCard(id, r.title(), url, siteOf(r.uri()),
                r.publishedAt(), summary));
        }
        return List.copyOf(cards);
    }

    private static String siteOf(String url) {
        if (!MarkdownHtml.isHttp(url)) return "";
        try {
            var host = java.net.URI.create(url).getHost();
            if (host == null) return "";
            host = host.toLowerCase(java.util.Locale.ROOT);
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** 某账户已存档的报告对象键（按 created_at 倒序）。 */
    public List<String> savedReports(String accountId) {
        requireAccount(accountId);
        ensureIndexMigrated(accountId);
        try {
            List<Row> rows = databases.forAccount(accountId).query(
                    "SELECT md_key, html_key FROM report_index WHERE account_id = ? "
                        + "ORDER BY created_at DESC", accountId).list(Row.class);
            var out = new ArrayList<String>();
            for (Row r : rows) {
                if (r.asString("md_key") != null) out.add(r.asString("md_key"));
                if (r.asString("html_key") != null) out.add(r.asString("html_key"));
            }
            return out;
        } catch (RuntimeException e) {
            LOG.warn("报告索引读取失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 校验某账户报告索引与对象正文是否一致。只读检查，不自动删/补。
     */
    public IndexAudit audit(String accountId) {
        requireAccount(accountId);
        ensureIndexMigrated(accountId);
        var issues = new ArrayList<IndexAudit.Issue>();
        var indexed = new HashSet<String>();
        int rows = 0;
        try {
            for (Row r : databases.forAccount(accountId).query(
                    "SELECT report_id, md_key, html_key FROM report_index WHERE account_id = ?",
                    accountId).list(Row.class)) {
                rows++;
                String md = r.asString("md_key");
                String html = r.asString("html_key");
                if (md == null || md.isBlank()) {
                    issues.add(new IndexAudit.Issue("MISSING_MD_KEY",
                        r.asString("report_id"), "索引没有 Markdown 对象键"));
                } else {
                    indexed.add(md);
                    checkBody(objects, md, issues);
                }
                if (html == null || html.isBlank()) {
                    issues.add(new IndexAudit.Issue("MISSING_HTML_KEY",
                        r.asString("report_id"), "索引没有 HTML 对象键"));
                } else {
                    indexed.add(html);
                    // 新报告只落 Markdown，HTML 由 bodyOf 按需渲染；只有旧对象存在时才检查正文。
                    if (exists(html)) {
                        checkBody(objects, html, issues);
                    } else if (md == null || md.isBlank() || !exists(md)) {
                        issues.add(new IndexAudit.Issue("MISSING_REPORT_BODY", html,
                            "HTML 是派生视图，但找不到对应 Markdown"));
                    }
                }
            }
        } catch (RuntimeException e) {
            issues.add(new IndexAudit.Issue("INDEX_ERROR", accountId, e.getMessage()));
        }

        int objectCount = 0;
        try {
            for (var info : objects.list(BUCKET, prefix(accountId))) {
                if (!fileName(info.key()).startsWith("agent-")) continue;
                objectCount++;
                if (!indexed.contains(info.key())) {
                    issues.add(new IndexAudit.Issue("ORPHAN_REPORT_BODY", info.key(),
                        "报告正文没有被索引行引用"));
                }
            }
        } catch (IOException e) {
            issues.add(new IndexAudit.Issue("STORAGE_ERROR", prefix(accountId), e.getMessage()));
        }
        return new IndexAudit(accountId, rows, objectCount, List.copyOf(issues));
    }

    private static void checkBody(ObjectStoragePort objects, String key,
                                  List<IndexAudit.Issue> issues) {
        try {
            if (objects.get(BUCKET, key).isEmpty()) {
                issues.add(new IndexAudit.Issue("MISSING_REPORT_BODY", key,
                    "报告索引指向的对象不存在"));
            }
        } catch (IOException e) {
            issues.add(new IndexAudit.Issue("STORAGE_ERROR", key, e.getMessage()));
        }
    }

    /**
     * 修复报告索引：补登记孤儿报告正文；可选删除缺正文的悬空索引行。
     * 默认只计划，apply=true 才写入。
     */
    public List<IndexRepair.Action> repair(String accountId, boolean apply, boolean pruneDangling) {
        ensureIndexMigrated(accountId);
        var actions = new ArrayList<IndexRepair.Action>();
        var indexed = new HashSet<String>();
        var db = databases.forAccount(accountId);
        try {
            for (Row r : db.query("SELECT report_id, md_key, html_key FROM report_index "
                    + "WHERE account_id = ?", accountId).list(Row.class)) {
                String id = r.asString("report_id");
                String md = r.asString("md_key");
                String html = r.asString("html_key");
                boolean mdMissing = md != null && !md.isBlank() && !exists(md);
                boolean htmlMissing = html != null && !html.isBlank() && !exists(html)
                    && (md == null || md.isBlank() || !exists(md));
                boolean missing = mdMissing || htmlMissing;
                if (missing && pruneDangling) {
                    actions.add(new IndexRepair.Action("PRUNE_DANGLING_REPORT", id,
                        "报告正文缺失，删除悬空索引行"));
                    if (apply) {
                        db.execute("DELETE FROM report_index WHERE account_id = ? AND report_id = ?",
                            accountId, id);
                    }
                } else {
                    if (md != null && !md.isBlank()) indexed.add(md);
                    if (html != null && !html.isBlank()) indexed.add(html);
                }
            }

            var byBase = new LinkedHashMap<String, String[]>();
            for (var info : objects.list(BUCKET, prefix(accountId))) {
                String name = fileName(info.key());
                if (!name.startsWith("agent-")) continue;
                String base = name.endsWith(".md") ? name.substring(0, name.length() - 3)
                    : name.endsWith(".html") ? name.substring(0, name.length() - 5) : null;
                if (base == null) continue;
                var pair = byBase.computeIfAbsent(base, b -> new String[2]);
                if (name.endsWith(".md")) pair[0] = info.key();
                else pair[1] = info.key();
            }
            for (var e : byBase.entrySet()) {
                String md = e.getValue()[0] == null ? "" : e.getValue()[0];
                String html = e.getValue()[1] == null ? "" : e.getValue()[1];
                if (indexed.contains(md) || indexed.contains(html)) continue;
                actions.add(new IndexRepair.Action("ADD_ORPHAN_REPORT_INDEX",
                    e.getKey(), "孤儿报告正文补登记为 legacy 索引"));
                if (apply) insertLegacyReport(db, accountId, e.getKey(), md, html);
            }
        } catch (Exception e) {
            LOG.warn("报告索引修复失败: {}", e.getMessage());
        }
        return List.copyOf(actions);
    }

    private boolean exists(String key) {
        try {
            return objects.get(BUCKET, key).isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    private static void insertLegacyReport(com.jujin.freeway.db.Database db, String accountId,
                                           String base, String md, String html) {
        db.execute("INSERT INTO report_index(account_id, report_id, title, md_key, html_key, "
                + "indexed, created_at) VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (account_id, report_id) DO NOTHING",
            accountId, "legacy:" + base, "", md, html, false, System.currentTimeMillis());
    }

    /** 对象键 → 展示用文件名。 */
    public static String fileName(String key) {
        if (key == null) return "";
        int slash = key.lastIndexOf('/');
        return slash < 0 ? key : key.substring(slash + 1);
    }

    /** 报告索引条目（导出/前端列表用）。 */
    public record ReportEntry(String reportId, String title, String mdKey, String htmlKey,
                              boolean indexed, Instant createdAt) {}

    /** 当前账户的报告索引条目（按创建时间倒序）。 */
    public List<ReportEntry> entries(String accountId) {
        requireAccount(accountId);
        ensureIndexMigrated(accountId);
        return databases.forAccount(accountId).query(
                "SELECT report_id, title, md_key, html_key, indexed, created_at "
                    + "FROM report_index WHERE account_id = ? ORDER BY created_at DESC",
                accountId).list(Row.class).stream()
            .map(r -> new ReportEntry(r.asString("report_id"), r.asString("title"),
                r.asString("md_key"), r.asString("html_key"),
                Boolean.TRUE.equals(r.asBoolean("indexed")),
                Instant.ofEpochMilli(r.asLong("created_at"))))
            .toList();
    }

    /** 按对象键读取正文；HTML key 在对象不存在时由 Markdown 按需渲染。 */
    public Optional<byte[]> bodyOf(String accountId, String key) {
        requireAccount(accountId);
        try {
            var raw = objects.get(BUCKET, key);
            if (raw.isPresent() || key == null || !key.endsWith(".html")) return raw;
            String mdKey = key.substring(0, key.length() - ".html".length()) + ".md";
            var md = objects.get(BUCKET, mdKey);
            if (md.isEmpty()) return Optional.empty();
            String text = new String(md.get(), StandardCharsets.UTF_8);
            String html = MarkdownHtml.renderWithCards(titleOf(text, mdKey),
                markdownBody(text), sourceCardsFor(accountId, sourcesOfMarkdown(text)));
            return Optional.of(html.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String titleOf(String markdown, String mdKey) {
        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        if (lines.length > 0 && "---".equals(lines[0].strip())) {
            for (int i = 1; i < lines.length && !"---".equals(lines[i].strip()); i++) {
                String line = lines[i];
                if (line.startsWith("title:")) {
                    String title = line.substring("title:".length()).strip();
                    if (!title.isBlank()) return title;
                }
            }
        }
        String name = fileName(mdKey);
        return name.endsWith(".md") ? name.substring(0, name.length() - 3) : name;
    }

    private static String markdownBody(String markdown) {
        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        if (lines.length == 0 || !"---".equals(lines[0].strip())) return markdown;
        int end = -1;
        for (int i = 1; i < lines.length; i++) {
            if ("---".equals(lines[i].strip())) {
                end = i;
                break;
            }
        }
        if (end < 0) return markdown;
        return String.join("\n", java.util.Arrays.copyOfRange(lines, end + 1, lines.length));
    }

    private String prefix(String accountId) {
        return requireAccount(accountId) + "/" + REPORTS + "/";
    }

    private LinkedHashMap<String, Draft> draftsOf(String accountId) {
        return drafts.computeIfAbsent(accountId, id -> new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Draft> eldest) {
                return size() > MAX_DRAFTS;
            }
        });
    }

    private void upsertIndex(String accountId, Draft d, String mdKey, String htmlKey, boolean indexed)
            throws IOException {
        try {
            var db = databases.forAccount(accountId);
            String sql = "INSERT INTO report_index(account_id, report_id, title, md_key, html_key, "
                + "indexed, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
                + db.dialect().upsertClause(java.util.List.of("account_id", "report_id"),
                    java.util.List.of("title", "md_key", "html_key", "indexed", "created_at"));
            db.execute(sql, accountId, d.reportId(), d.title(), mdKey, htmlKey, indexed,
                Instant.now().toEpochMilli());
        } catch (RuntimeException e) {
            throw new IOException("报告索引写入失败（正文已落对象存储）", e);
        }
    }

    /** 旧对象目录里的报告（无索引）首次访问时补登记；不覆盖已有索引。 */
    private void ensureIndexMigrated(String accountId) {
        try {
            var db = databases.forAccount(accountId);
            long count = db.query("SELECT COUNT(*) FROM report_index WHERE account_id = ?", accountId)
                .one(Long.class).orElse(0L);
            if (count > 0) return;
            var byBase = new LinkedHashMap<String, String[]>();
            for (var info : objects.list(BUCKET, prefix(accountId))) {
                String name = fileName(info.key());
                if (!name.startsWith("agent-")) continue;
                String base = name.endsWith(".md") ? name.substring(0, name.length() - 3)
                    : name.endsWith(".html") ? name.substring(0, name.length() - 5) : null;
                if (base == null) continue;
                var pair = byBase.computeIfAbsent(base, b -> new String[2]);
                if (name.endsWith(".md")) pair[0] = info.key();
                else pair[1] = info.key();
            }
            for (var e : byBase.entrySet()) {
                String md = e.getValue()[0] == null ? "" : e.getValue()[0];
                String html = e.getValue()[1] == null ? "" : e.getValue()[1];
                if (md.isBlank() && html.isBlank()) continue;
                String id = "legacy:" + e.getKey();
                String sql = "INSERT INTO report_index(account_id, report_id, title, md_key, html_key, "
                    + "indexed, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
                    + db.dialect().upsertClause(java.util.List.of("account_id", "report_id"),
                        java.util.List.of("title", "md_key", "html_key", "indexed", "created_at"));
                db.execute(sql, accountId, id, "", md, html, false, System.currentTimeMillis());
            }
        } catch (Exception e) {
            LOG.warn("旧报告索引补登记失败: {}", e.getMessage());
        }
    }

    /** 旧全局 {@code outputs/reports} 归入 local（只做一次；目标有数据就不覆盖）。 */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.OUTPUTS_REPORTS);
        if (!Files.isDirectory(legacy)) return;
        String targetPrefix = "local/" + REPORTS + "/";
        try {
            if (!objects.list(BUCKET, targetPrefix).isEmpty()) return;
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    if (!Files.isRegularFile(f)) continue;
                    objects.put(BUCKET, targetPrefix + f.getFileName(),
                        Files.readAllBytes(f), "application/octet-stream");
                    Files.delete(f);
                }
            }
        } catch (IOException e) {
            LOG.warn("旧报告迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }

    private static String requireAccount(String accountId) {
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException("报告必须指定合法账户: " + accountId);
        }
        return accountId;
    }

    // ── helpers ─────────────────────────────────────────────

    /** Markdown 文件带 YAML 头：来源清单可被人工/工具直接读。 */
    private static String mdContent(Draft d) {
        var sb = new StringBuilder();
        sb.append("---\n");
        sb.append("title: ").append(d.title() == null ? "分析报告" : d.title()).append('\n');
        sb.append("generatedAt: ").append(d.createdAt()).append('\n');
        if (!d.sources().isEmpty()) {
            sb.append("sources:\n");
            for (String s : d.sources()) sb.append("  - ").append(s).append('\n');
        }
        sb.append("---\n\n");
        sb.append(d.markdown());
        return sb.toString();
    }

    /** 文件名 slug：只留安全字符，中文保留（现代文件系统没问题）。 */
    static String slugify(String title) {
        if (title == null || title.isBlank()) return "report";
        String s = title.strip().replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        if (s.length() > 40) s = s.substring(0, 40);
        s = s.replaceAll("^-+|-+$", "");
        return s.isBlank() ? "report" : s;
    }
}
