package com.jujin.agent.content.docs;

import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.content.docs.DocumentStore.Kind;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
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
 * <p><b>草稿只在内存</b>：{@code write_report} 产出的正文暂存在这里（按内容哈希作 {@code reportId}），
 * 最多保留 {@link #MAX_DRAFTS} 份，最旧的被挤掉。会话结束仍未存档的报告**自然丢弃** ——
 * 这正是"不落盘"该有的样子（不留残余文件、不需要清理任务）。
 *
 * <p><b>为什么需要草稿而不是让模型重传</b>：用户可能在几轮之后才说"存一下"。
 * 如果存档要求模型把几万字报告重新放进参数，这条设计在工程上就不成立（token 与出错率都不可接受）。
 * 一个 id 就够。
 *
 * <p><b>引用校验</b>：报告声明的 {@code sources[]} 会对照 {@link DocumentStore} 的锚点检查。
 * 引用了不存在的来源只**告警不阻断**（报告仍有价值），但会把不存在的 id 回给模型 ——
 * 让"结论哪来的"这件事可纠正。
 */
public final class ReportStore {

    private static final Logger LOG = LoggerFactory.getLogger(ReportStore.class);

    /** 内存中最多保留的草稿数。 */
    public static final int MAX_DRAFTS = 20;

    /** 生成好的报告草稿（**未落盘**）。 */
    public record Draft(String reportId, String title, String markdown,
                        List<String> sources, Instant createdAt) {}

    /** 存档结果。 */
    public record Saved(String reportId, Path mdPath, Path htmlPath, boolean indexed,
                        List<String> unknownSources) {}

    private final Path dir;
    private final DocumentStore docs;
    /** LRU：超过上限挤掉最旧的。 */
    private final Map<String, Draft> drafts = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Draft> eldest) {
            return size() > MAX_DRAFTS;
        }
    };

    @Inject
    public ReportStore(@Inject("homeDir") Path baseDir, DocumentStore docs) {
        this.dir = baseDir.resolve(StoragePaths.OUTPUTS_REPORTS);
        this.docs = docs;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.error("无法创建报告目录 {}", dir, e);
        }
    }

    /** 生成草稿（不落盘）。 */
    public synchronized Draft draft(String title, String markdown, List<String> sources) {
        String md = markdown == null ? "" : markdown;
        String id = "report:" + DocumentStore.sha256((title == null ? "" : title) + "\n" + md);
        var d = new Draft(id, title, md, sources == null ? List.of() : List.copyOf(sources), Instant.now());
        drafts.put(id, d);
        return d;
    }

    /** 取草稿。 */
    public synchronized Optional<Draft> find(String reportId) {
        return Optional.ofNullable(drafts.get(reportId));
    }

    /** 当前内存里的草稿数（观测/测试用）。 */
    public synchronized int draftCount() {
        return drafts.size();
    }

    /**
     * 存档 —— **这一步是用户的决定**，不是 agent 的自作主张。
     *
     * @param reportId 草稿 id
     * @param index    是否登记进本地检索（索引是落盘的派生）
     */
    public Saved save(String reportId, boolean index) throws IOException {
        Draft d;
        synchronized (this) {
            d = drafts.get(reportId);
        }
        if (d == null) {
            throw new IOException("报告草稿不存在或已过期（" + reportId
                + "）—— 请重新生成一次再存");
        }
        var unknown = new ArrayList<String>();
        if (docs != null) {
            for (String s : d.sources()) {
                if (docs.find(s).isEmpty()) unknown.add(s);
            }
        }

        String slug = slugify(d.title());
        Path md = dir.resolve("agent-" + LocalDate.now() + "-" + slug + ".md");
        Path html = dir.resolve("agent-" + LocalDate.now() + "-" + slug + ".html");

        AtomicFile.writeString(md, mdContent(d));
        AtomicFile.writeString(html, MarkdownHtml.render(d.title(), d.markdown(), d.sources()));

        boolean indexed = false;
        if (index && docs != null) {
            docs.materialize(Kind.ARTIFACT, md.getFileName().toString(), d.title(),
                d.markdown(), false, LocalDate.now().toString());
            indexed = true;
        }
        LOG.info("报告已存档: {} ({} chars, indexed={})", md.getFileName(), d.markdown().length(), indexed);
        return new Saved(reportId, md, html, indexed, List.copyOf(unknown));
    }

    /** 已存档的报告文件（按修改时间倒序）。 */
    public List<Path> savedReports() {
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("agent-"))
                .sorted((a, b) -> {
                    try {
                        return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                    } catch (IOException e) {
                        return 0;
                    }
                })
                .toList();
        } catch (IOException e) {
            return List.of();
        }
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
