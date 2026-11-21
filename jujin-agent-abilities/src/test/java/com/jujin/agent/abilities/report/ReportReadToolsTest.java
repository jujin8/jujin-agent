package com.jujin.agent.abilities.report;

import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.object.FileObjectStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 报告读取：列出/读正文/截断/账户隔离/正文缺失。
 *
 * <p>关键边界：读取按**账户**隔离（索引与正文都过 `ReportStore` 的 account 校验），
 * 且 `read_report` 只读不落盘。
 */
class ReportReadToolsTest {

    private static ReportStore store(Path home) {
        return new ReportStore(home, new DocumentStore(home));
    }

    private static ToolRegistry registry(ReportStore store, String accountId) {
        return new ToolRegistry().registerAll(new ReportAbility(store, null)
            .toolsFor(new AbilityContext(accountId, accountId, "CN", AbilityContext.EventSink.NOOP)));
    }

    private static String saved(ReportStore store, String accountId, String title, String body,
                                boolean index) throws Exception {
        var d = store.draft(accountId, title, body, List.of());
        store.save(accountId, d.reportId(), index);
        return d.reportId();
    }

    @Test
    void emptyListIsExplicit(@TempDir Path home) {
        var r = registry(store(home), "local").invoke("list_reports", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("还没有已存档的报告"), r.text());
    }

    @Test
    void listShowsIdTitleIndexedAndCreatedAt(@TempDir Path home) throws Exception {
        var store = store(home);
        String first = saved(store, "local", "茅台分析", "# 结论\n\n持有。", false);
        String second = saved(store, "local", "硅料跟踪", "硅料见底。", true);

        var r = registry(store, "local").invoke("list_reports", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("共 2 条"), r.text());
        assertTrue(r.text().contains(first), r.text());
        assertTrue(r.text().contains(second), r.text());
        assertTrue(r.text().contains("茅台分析"), r.text());
        assertTrue(r.text().contains("未进检索"), r.text());
        assertTrue(r.text().contains("已进检索"), r.text());
    }

    @Test
    void listRespectsLimitAndClamp(@TempDir Path home) throws Exception {
        var store = store(home);
        saved(store, "local", "报告一", "正文一", false);
        saved(store, "local", "报告二", "正文二", false);
        saved(store, "local", "报告三", "正文三", false);

        var limited = registry(store, "local").invoke("list_reports", Map.of("limit", 2));
        assertTrue(limited.text().contains("显示最近 2 条"), limited.text());

        var clamped = registry(store, "local").invoke("list_reports", Map.of("limit", 99));
        assertTrue(clamped.text().contains("超过 50"), clamped.text());

        var bad = registry(store, "local").invoke("list_reports", Map.of("limit", 0));
        assertEquals(ToolStatus.FAILED, bad.status(), bad.text());
    }

    @Test
    void readReturnsMarkdownBody(@TempDir Path home) throws Exception {
        var store = store(home);
        String id = saved(store, "local", "茅台分析", "# 结论\n\n估值合理，维持持有。", false);

        var r = registry(store, "local").invoke("read_report", Map.of("reportId", id));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("茅台分析"), r.text());
        assertTrue(r.text().contains(id), r.text());
        assertTrue(r.text().contains("估值合理，维持持有"), r.text());
        assertTrue(r.text().contains("字符数："), r.text());
        assertFalse(r.text().contains("已截断"), r.text());
    }

    @Test
    void readTruncatesAndNotes(@TempDir Path home) throws Exception {
        var store = store(home);
        String body = "开头" + "中".repeat(500) + "结尾";
        String id = saved(store, "local", "长报告", body, false);

        var r = registry(store, "local").invoke("read_report",
            Map.of("reportId", id, "max_chars", 200));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已截断"), r.text());
        assertTrue(r.text().contains("仅显示前 200"), r.text());
        assertTrue(r.text().contains("开头"), r.text());
        assertFalse(r.text().contains("结尾"), "截断后不应包含结尾: " + r.text());
    }

    @Test
    void readClampsMaxChars(@TempDir Path home) throws Exception {
        var store = store(home);
        String id = saved(store, "local", "报告", "正文", false);

        var r = registry(store, "local").invoke("read_report",
            Map.of("reportId", id, "max_chars", 999_999));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("超过 30000"), r.text());
    }

    @Test
    void readUnknownReportFailsExplicitly(@TempDir Path home) {
        var r = registry(store(home), "local").invoke("read_report",
            Map.of("reportId", "report:fake"));

        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("没有报告"), r.text());
        assertTrue(r.text().contains("list_reports"), r.text());
    }

    @Test
    void missingBodyFailsExplicitly(@TempDir Path home) throws Exception {
        var store = store(home);
        String id = saved(store, "local", "会被删正文", "正文", false);
        var entry = store.entries("local").get(0);
        new FileObjectStorage(home).delete("accounts", entry.mdKey());

        var r = registry(store, "local").invoke("read_report", Map.of("reportId", id));

        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("正文缺失"), r.text());
        assertTrue(r.text().contains(entry.mdKey()), r.text());
    }

    /** 账户隔离：A 的报告 B 既列不到也读不到。 */
    @Test
    void reportsAreAccountScoped(@TempDir Path home) throws Exception {
        var store = store(home);
        String id = saved(store, "local", "本地报告", "本地正文", false);

        var familyList = registry(store, "family").invoke("list_reports", Map.of());
        assertEquals(ToolStatus.OK, familyList.status(), familyList.text());
        assertTrue(familyList.text().contains("还没有已存档的报告"), familyList.text());

        var familyRead = registry(store, "family").invoke("read_report", Map.of("reportId", id));
        assertEquals(ToolStatus.FAILED, familyRead.status(), "另一账户不得读到 local 的报告");
        assertTrue(familyRead.text().contains("没有报告"), familyRead.text());

        // 回到 local 仍可读
        assertEquals(ToolStatus.OK,
            registry(store, "local").invoke("read_report", Map.of("reportId", id)).status());
    }

    @Test
    void readToolsAreReadOnlyAndRegistered(@TempDir Path home) {
        var reg = registry(store(home), "local");
        assertTrue(reg.has("list_reports"));
        assertTrue(reg.has("read_report"));
        assertFalse(reg.sideEffectingNames().contains("list_reports"));
        assertFalse(reg.sideEffectingNames().contains("read_report"));
    }
}
