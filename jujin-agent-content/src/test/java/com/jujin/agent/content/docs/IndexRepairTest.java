package com.jujin.agent.content.docs;

import com.jujin.agent.storage.object.FileObjectStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 修复必须是显式 apply；dry-run 不落变更，安全修复不删除未知正文。 */
class IndexRepairTest {

    @Test
    void dryRunDoesNotChangeAnything(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var accounts = new com.jujin.agent.storage.db.AccountDatabases(home);
        var docs = new DocumentStore(objects, accounts, home);
        var reports = new ReportStore(objects, accounts, home, docs);
        var repair = new IndexRepair(docs, reports, accounts);

        var ref = docs.materialize("local", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "正文", false, null);
        objects.delete("accounts", "local/documents/" + ref.sha256() + ".txt");
        var plan = repair.plan("local");

        assertFalse(plan.changed(), "默认只做安全修复，不计划删除正文缺失的索引");
        assertFalse(plan.applied());
        assertEquals(1, docs.indexSize("local"), "dry-run 不得删索引");
        assertFalse(docs.audit("local").clean());
    }

    @Test
    void pruneDanglingDocumentIndexOnlyWhenExplicit(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var accounts = new com.jujin.agent.storage.db.AccountDatabases(home);
        var docs = new DocumentStore(objects, accounts, home);
        var reports = new ReportStore(objects, accounts, home, docs);
        var repair = new IndexRepair(docs, reports, accounts);

        var ref = docs.materialize("local", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "正文", false, null);
        objects.delete("accounts", "local/documents/" + ref.sha256() + ".txt");
        var result = repair.repair("local", true, true);

        assertTrue(result.applied());
        assertTrue(result.actions().stream().anyMatch(a -> a.code().equals("PRUNE_DANGLING_DOCUMENT")));
        assertTrue(docs.audit("local").clean());
        assertEquals(1, repair.historyPage("local", 10, 0, null).entries().size(), "apply 执行必须留下持久记录");
        assertEquals(result.runId(), repair.historyPage("local", 10, 0, null).entries().get(0).runId());
    }

    @Test
    void orphanReportBodyIsIndexedAdditively(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var accounts = new com.jujin.agent.storage.db.AccountDatabases(home);
        var docs = new DocumentStore(objects, accounts, home);
        var reports = new ReportStore(objects, accounts, home, docs);
        var repair = new IndexRepair(docs, reports, accounts);

        var d = reports.draft("local", "已有报告", "正文", List.of());
        reports.save("local", d.reportId(), false);
        objects.put("accounts", "local/reports/agent-2026-01-01-orphan.md",
            "孤儿正文".getBytes(StandardCharsets.UTF_8), "text/markdown");
        objects.put("accounts", "local/reports/agent-2026-01-01-orphan.html",
            "<html>孤儿</html>".getBytes(StandardCharsets.UTF_8), "text/html");

        var result = repair.repair("local", true, false);
        assertTrue(result.actions().stream().anyMatch(a -> a.code().equals("ADD_ORPHAN_REPORT_INDEX")));
        assertTrue(reports.audit("local").clean(), reports.audit("local").issues().toString());
    }
    @Test
    void historyPagesAndFiltersByAction(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var accounts = new com.jujin.agent.storage.db.AccountDatabases(home);
        var docs = new DocumentStore(objects, accounts, home);
        var reports = new ReportStore(objects, accounts, home, docs);
        var repair = new IndexRepair(docs, reports, accounts);

        for (int i = 0; i < 2; i++) {
            var ref = docs.materialize("local", DocumentStore.Kind.UPLOAD,
                "研报" + i + ".md", "研报", "正文" + i, false, null);
            objects.delete("accounts", "local/documents/" + ref.sha256() + ".txt");
            repair.repair("local", true, true);
        }

        var first = repair.historyPage("local", 1, 0, null);
        assertEquals(2, first.total());
        assertEquals(1, first.entries().size());
        var second = repair.historyPage("local", 1, 1, "PRUNE_DANGLING_DOCUMENT");
        assertEquals(2, second.total());
        assertEquals(1, second.entries().size());
        assertEquals("PRUNE_DANGLING_DOCUMENT", second.entries().get(0).code());
        assertEquals(List.of("PRUNE_DANGLING_DOCUMENT"), repair.actionCodes("local"));
    }

}
