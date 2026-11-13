package com.jujin.agent.content.docs;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.object.FileObjectStorage;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.agent.content.docs.DocumentStore.Kind;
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
    private final Path home;
    private final DocumentStore docs;
    /** 账户 → LRU 草稿；每个账户独立上限。 */
    private final Map<String, LinkedHashMap<String, Draft>> drafts = new LinkedHashMap<>();

    @Inject
    public ReportStore(ObjectStoragePort objects, @Inject("homeDir") Path home, DocumentStore docs) {
        this.objects = objects;
        this.home = home;
        this.docs = docs;
        migrateLegacyOnce();
    }

    /** 测试/旧调用便捷构造：文件系统对象存储。 */
    public ReportStore(Path home, DocumentStore docs) {
        this(new FileObjectStorage(home), home, docs);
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
        objects.put(BUCKET, htmlKey,
            MarkdownHtml.render(d.title(), d.markdown(), d.sources())
                .getBytes(StandardCharsets.UTF_8),
            "text/html; charset=utf-8");

        boolean indexed = false;
        if (index && docs != null) {
            docs.materialize(accountId, Kind.ARTIFACT, fileName(mdKey), d.title(),
                d.markdown(), false, LocalDate.now().toString());
            indexed = true;
        }
        LOG.info("报告已存档: {} ({} chars, indexed={})", mdKey, d.markdown().length(), indexed);
        return new Saved(reportId, mdKey, htmlKey, indexed, List.copyOf(unknown));
    }

    /** 某账户已存档的报告对象键（按修改时间倒序）。 */
    public List<String> savedReports(String accountId) {
        requireAccount(accountId);
        try {
            var sorted = new ArrayList<>(objects.list(BUCKET, prefix(accountId)));
            sorted.sort((a, b) -> b.modifiedAt().compareTo(a.modifiedAt()));
            return sorted.stream()
                .map(ObjectStoragePort.ObjectInfo::key)
                .filter(k -> fileName(k).startsWith("agent-"))
                .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** 对象键 → 展示用文件名。 */
    public static String fileName(String key) {
        if (key == null) return "";
        int slash = key.lastIndexOf('/');
        return slash < 0 ? key : key.substring(slash + 1);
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
