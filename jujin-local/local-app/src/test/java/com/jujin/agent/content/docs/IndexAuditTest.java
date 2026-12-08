package com.jujin.agent.content.docs;

import com.jujin.agent.local.storage.object.FileObjectStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 账户库索引与对象正文的一致性检查：只报告，不自动修复。 */
class IndexAuditTest {

    @Test
    void documentAuditDetectsMissingAndOrphanBodies(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var docs = new DocumentStore(objects, new com.jujin.agent.local.storage.db.AccountDatabases(home));
        var ref = docs.materialize("alice", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "正文", false, null);
        assertTrue(docs.audit("alice").clean(), docs.audit("alice").issues().toString());

        String bodyKey = "alice/documents/" + ref.sha256() + ".txt";
        objects.delete("accounts", bodyKey);
        assertIssue(docs.audit("alice"), "MISSING_BODY");

        objects.put("accounts", "alice/documents/orphan.txt",
            "孤儿".getBytes(StandardCharsets.UTF_8), "text/plain");
        assertIssue(docs.audit("alice"), "ORPHAN_BODY");
    }

    @Test
    void reportAuditDetectsMissingAndOrphanBodies(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var docs = new DocumentStore(objects, new com.jujin.agent.local.storage.db.AccountDatabases(home));
        var reports = new ReportStore(objects, new com.jujin.agent.local.storage.db.AccountDatabases(home),
            docs);
        var d = reports.draft("alice", "报告", "正文", List.of());
        var saved = reports.save("alice", d.reportId(), false);
        assertTrue(reports.audit("alice").clean(), reports.audit("alice").issues().toString());

        objects.delete("accounts", saved.mdKey());
        assertIssue(reports.audit("alice"), "MISSING_REPORT_BODY");

        objects.put("accounts", "alice/reports/agent-orphan.md",
            "孤儿".getBytes(StandardCharsets.UTF_8), "text/markdown");
        assertIssue(reports.audit("alice"), "ORPHAN_REPORT_BODY");
    }

    private static void assertIssue(IndexAudit audit, String code) {
        assertFalse(audit.clean(), "应发现问题: " + audit.issues());
        assertTrue(audit.issues().stream().anyMatch(i -> i.code().equals(code)),
            "缺少 " + code + ": " + audit.issues());
    }
}
