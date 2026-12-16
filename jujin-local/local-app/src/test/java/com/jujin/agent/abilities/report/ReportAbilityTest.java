package com.jujin.agent.abilities.report;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 报告链路 —— **生成不落盘，存档由用户决定**。
 *
 * <p>关键性质：{@code write_report} 之后磁盘上不应多出任何报告文件；
 * 只有 {@code save_report} 才落盘。这条不成立，"agent 自己往磁盘写东西"就成了默认行为。
 */
class ReportAbilityTest {

    private static ToolRegistry reg(Path homeDir, ReportStore store) {
        var r = new ToolRegistry();
        r.registerAll(new ReportAbility(store, null).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        return r;
    }

    private static ReportStore store(Path homeDir) {
        return LocalContentStores.reports(homeDir, LocalContentStores.documents(homeDir));
    }

    @Test
    void writeReport_doesNotTouchDisk(@TempDir Path homeDir) throws Exception {
        var store = store(homeDir);
        var r = reg(homeDir, store);

        var out = r.invoke("write_report", Map.of(
            "title", "茅台分析", "markdown", "# 结论\n\n估值合理，维持持有。")).text();

        assertTrue(out.contains("未存档"), out);
        assertTrue(out.contains("reportId"), out);
        assertTrue(out.contains("请询问用户"), "必须提示征询: " + out);
        assertEquals(1, store.draftCount("local"));
        assertEquals(0, store.savedReports("local").size(), "生成阶段绝不能落盘");
    }

    @Test
    void saveReport_writesMdAndDerivesHtml(@TempDir Path homeDir) throws Exception {
        var store = store(homeDir);
        var r = reg(homeDir, store);

        var writeOut = r.invoke("write_report", Map.of(
            "title", "茅台分析", "markdown", "# 结论\n\n- 估值合理\n- 维持持有")).text();
        String id = extractId(writeOut);

        var saveOut = r.invoke("save_report", Map.of("reportId", id)).text();

        assertTrue(saveOut.contains("已存档"), saveOut);
        assertTrue(saveOut.contains(".md"), saveOut);
        assertTrue(saveOut.contains(".html"), saveOut);
        assertTrue(saveOut.contains("已进检索：否"), "默认不进检索: " + saveOut);
        assertEquals(2, store.savedReports("local").size(), "md + html");

        var md = store.savedReports("local").stream()
            .filter(p -> p.endsWith(".md")).findFirst().orElseThrow();
        String content = new String(new com.jujin.agent.local.storage.object.FileObjectStorage(homeDir)
            .get("accounts", md).orElseThrow(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(content.startsWith("---"), "Markdown 带 YAML 头（来源可人工读）: " + content);
        assertTrue(content.contains("维持持有"));

        var html = store.savedReports("local").stream()
            .filter(p -> p.endsWith(".html")).findFirst().orElseThrow();
        assertTrue(new com.jujin.agent.local.storage.object.FileObjectStorage(homeDir)
            .get("accounts", html).isEmpty(), "HTML 应是读取时派生，不落第二份对象");
        String htmlContent = new String(store.bodyOf("local", html).orElseThrow(),
            java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(htmlContent.contains("<h1>"), "HTML 应渲染标题");
        assertTrue(htmlContent.contains("<li>"), "HTML 应渲染列表");
        assertTrue(htmlContent.contains("charset=\"utf-8\""), "必须声明编码，否则中文乱码");
    }

    @Test
    void saveReport_withIndex_registersIntoLocalCorpus(@TempDir Path homeDir) throws Exception {
        var docs = LocalContentStores.documents(homeDir);
        var store = LocalContentStores.reports(homeDir, docs);
        var r = reg(homeDir, store);

        String id = extractId(r.invoke("write_report", Map.of(
            "title", "硅料分析", "markdown", "硅料价格有望见底，关注龙头。")).text());
        var out = r.invoke("save_report", Map.of("reportId", id, "index", true)).text();

        assertTrue(out.contains("已进检索：是"), out);

        var search = new com.jujin.agent.content.docs.DocSearchStore(docs);
        var hits = search.search("local", "硅料", 5, null, null,
            java.util.Set.of(DocumentStore.Kind.ARTIFACT));
        assertEquals(1, hits.hits().size(), "存档的报告应能被 doc_search 搜到");
    }

    @Test
    void saveReport_unknownId_isExplicit(@TempDir Path homeDir) {
        var r = reg(homeDir, store(homeDir));
        var result = r.invoke("save_report", Map.of("reportId", "report:fake"));
        assertTrue(result.text().contains("不存在"), result.text());
        assertTrue(result.text().contains("重新生成"), "要给可行动建议: " + result.text());
        assertEquals(ToolStatus.FAILED, result.status());
    }

    /** 引用不存在的来源：告警但不阻断（报告仍有价值，但要能纠正）。 */
    @Test
    void saveReport_unknownSources_warnsButSaves(@TempDir Path homeDir) throws Exception {
        var store = store(homeDir);
        var r = reg(homeDir, store);

        String id = extractId(r.invoke("write_report", Map.of(
            "title", "带引用", "markdown", "正文",
            "sources", List.of("WEB:https://real.example/x"))).text());

        var out = r.invoke("save_report", Map.of("reportId", id)).text();
        assertTrue(out.contains("已存档"), "不得因引用失效而拒绝存档: " + out);
        assertTrue(out.contains("找不到对应来源"), out);
        assertTrue(out.contains("WEB:https://real.example/x"), "要指出是哪一条: " + out);
    }

    /** 同一天同名报告必须各自落独立对象键，不能互相覆盖正文。 */
    @Test
    void sameTitleReportsDoNotOverwriteEachOther(@TempDir Path homeDir) throws Exception {
        var store = store(homeDir);
        var d1 = store.draft("local", "同名报告", "正文一", List.of());
        var d2 = store.draft("local", "同名报告", "正文二", List.of());
        var s1 = store.save("local", d1.reportId(), false);
        var s2 = store.save("local", d2.reportId(), false);

        assertNotEquals(s1.mdKey(), s2.mdKey(), "不同 reportId 不能复用同一对象键");
        assertTrue(new String(store.bodyOf("local", s1.mdKey()).orElseThrow(),
            java.nio.charset.StandardCharsets.UTF_8).contains("正文一"));
        assertTrue(new String(store.bodyOf("local", s2.mdKey()).orElseThrow(),
            java.nio.charset.StandardCharsets.UTF_8).contains("正文二"));
    }

    /** 草稿只在内存且上限 20：超了挤掉最旧的（不会无限增长）。 */
    @Test
    void draftsAreBounded(@TempDir Path homeDir) {
        var store = store(homeDir);
        var r = reg(homeDir, store);
        for (int i = 0; i < ReportStore.MAX_DRAFTS + 5; i++) {
            r.invoke("write_report", Map.of("title", "报告" + i, "markdown", "内容" + i));
        }
        assertEquals(ReportStore.MAX_DRAFTS, store.draftCount("local"), "内存草稿必须有界");
    }

    @Test
    void schemasAreComplete(@TempDir Path homeDir) {
        var r = reg(homeDir, store(homeDir));
        for (var spec : r.specs()) {
            assertFalse(spec.description().isBlank());
            assertEquals("object", spec.parametersSchema().get("type"));
        }
    }

    private static String extractId(String writeOut) {
        for (String line : writeOut.split("\n")) {
            if (line.startsWith("reportId：")) return line.substring("reportId：".length()).trim();
        }
        throw new AssertionError("输出里没有 reportId: " + writeOut);
    }
    /** 存档 HTML 的来源卡片带标题、站点、发布时间和摘要，而不是裸 id。 */
    @Test
    void savedReportRendersSourceCardsFromDocumentIndex(@TempDir Path homeDir) throws Exception {
        var docs = LocalContentStores.documents(homeDir);
        var ref = docs.materialize("local", DocumentStore.Kind.WEB,
            "https://www.Example.com/a", "来源标题", "网页正文摘要", false, "2026-11-10");
        var store = LocalContentStores.reports(homeDir, docs);
        var r = reg(homeDir, store);

        String id = extractId(r.invoke("write_report", Map.of(
            "title", "带来源的报告", "markdown", "正文", "sources", List.of(ref.id()))).text());
        r.invoke("save_report", Map.of("reportId", id));

        var htmlKey = store.savedReports("local").stream()
            .filter(p -> p.endsWith(".html")).findFirst().orElseThrow();
        String html = new String(store.bodyOf("local", htmlKey).orElseThrow(),
            java.nio.charset.StandardCharsets.UTF_8);

        assertTrue(html.contains("source-card"), html);
        assertTrue(html.contains("来源标题"), html);
        assertTrue(html.contains("example.com"), html);
        assertTrue(html.contains("2026-11-10"), html);
        assertTrue(html.contains("网页正文摘要"), html);
    }

    /** 草稿/存档都按账户隔离，不能靠 reportId 猜别人的报告。 */
    @Test
    void reportsAreAccountScoped(@TempDir Path homeDir) throws Exception {
        var store = store(homeDir);
        var alice = store.draft("alice", "同名报告", "正文", List.of());
        var bob = store.draft("bob", "另一份报告", "另一份正文", List.of());
        store.save("alice", alice.reportId(), false);

        assertEquals(2, store.savedReports("alice").size());
        assertTrue(store.savedReports("bob").isEmpty());
        assertTrue(store.find("bob", alice.reportId()).isEmpty());
        assertTrue(store.savedReports("alice").get(0)
            .startsWith("alice/reports/"),
            "报告键应按账户分区，实际：" + store.savedReports("alice").get(0));
        assertNotEquals(alice.reportId(), bob.reportId());
    }

    /** 存档进检索也必须按账户隔离。 */
    @Test
    void indexedReportIsAccountScoped(@TempDir Path homeDir) throws Exception {
        var docs = LocalContentStores.documents(homeDir);
        var store = LocalContentStores.reports(homeDir, docs);
        var d = store.draft("alice", "硅料分析", "硅料价格有望见底", List.of());
        store.save("alice", d.reportId(), true);

        var search = new com.jujin.agent.content.docs.DocSearchStore(docs);
        assertEquals(1, search.search("alice", "硅料", 5, null, null,
            java.util.Set.of(DocumentStore.Kind.ARTIFACT)).hits().size());
        assertTrue(search.search("bob", "硅料", 5, null, null,
            java.util.Set.of(DocumentStore.Kind.ARTIFACT)).hits().isEmpty());
    }
}
