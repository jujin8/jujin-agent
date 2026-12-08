package com.jujin.agent.content.docs;

import com.jujin.agent.local.storage.object.FileObjectStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 定时任务用的全账户审计汇总：clean 不告警，issue 计数准确。 */
class ContentIndexAuditorTest {

    @Test
    void aggregatesIssuesAcrossAccounts(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var docs = new DocumentStore(objects, new com.jujin.agent.local.storage.db.AccountDatabases(home));
        var reports = new ReportStore(objects, new com.jujin.agent.local.storage.db.AccountDatabases(home), docs);
        var auditor = new ContentIndexAuditor(docs, reports);

        var ref = docs.materialize("alice", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "正文", false, null);
        var d = reports.draft("bob", "报告", "正文", List.of());
        reports.save("bob", d.reportId(), false);

        var clean = auditor.auditAll(List.of("alice", "bob"));
        assertTrue(clean.clean(), clean.audits().toString());
        assertEquals(2, clean.accounts());

        objects.delete("accounts", "alice/documents/" + ref.sha256() + ".txt");
        var dirty = auditor.auditAll(List.of("alice", "bob"));
        assertFalse(dirty.clean());
        assertEquals(1, dirty.issueAccounts());
        assertEquals(1, dirty.issueCount());
        assertEquals("MISSING_BODY", dirty.audits().stream()
            .flatMap(a -> a.issues().stream()).findFirst().orElseThrow().code());
    }
}
