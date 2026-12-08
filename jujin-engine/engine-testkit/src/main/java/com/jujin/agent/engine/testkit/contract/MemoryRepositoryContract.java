package com.jujin.agent.engine.testkit.contract;

import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link AgentMemoryRepository} 的端口契约 —— 文件与 Postgres 共用。
 *
 * <p>decode 的默认值（source/scope/symbol/时效）已经抽到 `EntryCodec`；这里从端口层
 * 再钉一次“存进去什么、换存储后还能原样读回”。
 */
public abstract class MemoryRepositoryContract {

    protected abstract AgentMemoryRepository repository();

    private static AgentMemoryStore.Entry entry(String id, String text) {
        return new AgentMemoryStore.Entry(id, AgentMemoryStore.KIND_PREFERENCE, text,
            "2026-11-18 10:00:00", "2026-11-18 10:00:00", "manual",
            "symbol", "600519", "2026-11-18", "2027-01-01");
    }

    @Test
    void emptyLoadIsEmpty() {
        assertTrue(repository().load("contract-memory-empty-" + System.nanoTime()).isEmpty());
    }

    @Test
    void saveAndLoadRoundTripsAllFields() {
        String account = "contract-memory-" + System.nanoTime();
        repository().save(account, List.of(entry("m-1", "不碰 ST"), entry("m-2", "单票不超过 20%")));

        var loaded = repository().load(account);
        assertEquals(2, loaded.size());
        var first = loaded.stream().filter(e -> e.id().equals("m-1")).findFirst().orElseThrow();
        assertEquals("不碰 ST", first.text());
        assertEquals(AgentMemoryStore.KIND_PREFERENCE, first.kind());
        assertEquals("symbol", first.scope());
        assertEquals("600519", first.symbol());
        assertEquals("2026-11-18", first.observedAt());
        assertEquals("2027-01-01", first.expiresAt());
        assertEquals("manual", first.source());
    }

    @Test
    void accountsAreIsolated() {
        String a = "contract-memory-a-" + System.nanoTime();
        String b = "contract-memory-b-" + System.nanoTime();
        repository().save(a, List.of(entry("m-1", "A 的秘密")));

        assertTrue(repository().load(b).isEmpty(), "B 不能读到 A 的记忆");
        assertEquals(1, repository().load(a).size());
    }
}
