package com.jujin.agent.ledger;

import com.jujin.agent.ledger.store.PlaybookStore;
import com.jujin.agent.storage.model.PlaybookEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PlaybookStoreSqliteTest {

    private LedgerFakeDatabase accounts;
    private PlaybookStore playbook;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        accounts = new LedgerFakeDatabase(dir.resolve("account.db"));
        playbook = new PlaybookStore(accounts);
    }

    @AfterEach
    void tearDown() {
        accounts.close();
    }

    private static PlaybookEntry entry(String id) {
        return new PlaybookEntry(id, "fundamental", "none", "BULLISH",
            "低估值且趋势向上时胜率更高", "只在估值分位 < 30 且 20 日趋势 > 0 时加仓",
            5, 3, 0.08, "case-1,case-2", "candidate", 1,
            null, null, null, null, null, null);
    }

    @Test
    void candidateVerifyActivateRetireLifecycle() {
        assertTrue(playbook.createCandidate("local", entry("pb-1")));
        assertFalse(playbook.createCandidate("local", entry("pb-1")));
        assertEquals("candidate", playbook.get("local", "pb-1").status());

        playbook.recordVerification("local", "pb-1", true, "通过", 2, 0.66);
        assertEquals("verified", playbook.get("local", "pb-1").status());
        assertTrue(playbook.activate("local", "pb-1"));
        assertEquals("active", playbook.get("local", "pb-1").status());
        assertEquals(2, playbook.get("local", "pb-1").version());
        assertEquals(1, playbook.activeLines("local", "fundamental").size());
        assertTrue(playbook.activeLines("local", "technical").isEmpty());

        assertTrue(playbook.retire("local", "pb-1", "样本失效"));
        assertEquals("retired", playbook.get("local", "pb-1").status());
        assertTrue(playbook.activeLines("local", "fundamental").isEmpty());
    }

    @Test
    void rejectedCandidateCannotActivate() {
        assertTrue(playbook.createCandidate("local", entry("pb-2")));
        playbook.recordVerification("local", "pb-2", false, "未通过", 0, null);
        assertEquals("rejected", playbook.get("local", "pb-2").status());
        assertFalse(playbook.activate("local", "pb-2"));
        assertEquals(1, playbook.list("local", "rejected").size());
    }
}
