package com.jujin.agent.runtime.evidence;

import com.jujin.agent.storage.evidence.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网关只做两件事：**前视防护**与**未配置判定**。两件都必须在这里一次做对。
 *
 * <p>前视防护漏一次的代价不是报错，而是回测成绩悄悄变好 —— 所以它必须有测试。
 */
class EvidenceGatewayTest {

    private static Evidence ev(LocalDate dated, String uri) {
        return new Evidence("local:docs", "t", uri, "正文", dated, Instant.now(),
            null, null, false, null);
    }

    /** 晚于 asOf 的证据必须被丢掉；其余保留；note 说明丢了几条。 */
    @Test
    void dropsEvidenceDatedAfterAsOf() {
        var r = new EvidenceResult(List.of(
            ev(LocalDate.of(2026, 11, 1), "a"),
            ev(LocalDate.of(2026, 11, 20), "b"),   // 未来
            ev(null, "c")),                        // 无日期：保留（不知道 ≠ 晚于）
            EvidenceStatus.OK, null);

        var out = EvidenceGateway.dropFuture(r, LocalDate.of(2026, 11, 11));

        assertEquals(2, out.items().size());
        assertEquals(List.of("a", "c"), out.items().stream().map(Evidence::uri).toList());
        assertEquals(EvidenceStatus.OK, out.status());
        assertTrue(out.note().contains("前视防护") && out.note().contains("1"), out.note());
    }

    /** 全被丢掉：降级成 EMPTY 并说明"不是没有，是被过滤了"。 */
    @Test
    void allFutureBecomesEmptyWithReason() {
        var r = new EvidenceResult(List.of(ev(LocalDate.of(2026, 12, 1), "a")), EvidenceStatus.OK, null);
        var out = EvidenceGateway.dropFuture(r, LocalDate.of(2026, 11, 11));
        assertEquals(EvidenceStatus.EMPTY, out.status());
        assertTrue(out.items().isEmpty());
    }

    /** 实时模式（asOf=null）不动任何东西。 */
    @Test
    void liveModeKeepsEverything() {
        var r = new EvidenceResult(List.of(ev(LocalDate.of(2030, 1, 1), "a")), EvidenceStatus.OK, null);
        assertSame(r, EvidenceGateway.dropFuture(r, null));
    }

    /** 没有这个源：未配置 + 列出可用的。 */
    @Test
    void unknownSourceIsNotConfigured() {
        var gw = new EvidenceGateway(List.of());
        var r = gw.retrieve("nope", EvidenceQuery.keywords("x", 3), EvidenceScope.live(null, "t"));
        assertEquals(EvidenceStatus.NOT_CONFIGURED, r.status());
        assertTrue(r.note().contains("nope"));
    }

    /** source 自己说没就绪：同样是未配置，且用它给的原因。 */
    @Test
    void notReadySourceIsNotConfigured() {
        var src = new EvidenceSource() {
            @Override public String id() { return "web:search"; }
            @Override public SourceKind kind() { return SourceKind.WEB; }
            @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.NETWORK;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.no("没配 key"); }
            @Override public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope s) {
                throw new AssertionError("未就绪不该被调用");
            }
        };
        var r = new EvidenceGateway(List.of(src)).retrieve("web:search",
            EvidenceQuery.keywords("x", 3), EvidenceScope.live(null, "t"));
        assertEquals(EvidenceStatus.NOT_CONFIGURED, r.status());
        assertEquals("没配 key", r.note());
    }

    /** source 抛异常：网关兜住并分类，不让调用方炸。 */
    @Test
    void sourceExceptionBecomesBadResponse() {
        var src = new EvidenceSource() {
            @Override public String id() { return "x"; }
            @Override public SourceKind kind() { return SourceKind.LOCAL; }
            @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.yes(); }
            @Override public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope s) {
                throw new IllegalStateException("boom");
            }
        };
        var r = new EvidenceGateway(List.of(src)).retrieve("x",
            EvidenceQuery.keywords("q", 1), EvidenceScope.live(null, "t"));
        assertEquals(EvidenceStatus.BAD_RESPONSE, r.status());
        assertTrue(r.note().contains("boom"));
    }
    /** 账本：编号**跨调用连续**（这是 run 级账本存在的理由）。 */
    @Test
    void ledgerNumbersAcrossCalls() {
        var src = new EvidenceSource() {
            int n;
            @Override public String id() { return "web:search"; }
            @Override public SourceKind kind() { return SourceKind.WEB; }
            @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.NETWORK;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.yes(); }
            @Override public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope s) {
                n++;
                return EvidenceResult.ok(List.of(ev(LocalDate.of(2026, 11, 1), "u" + n)));
            }
        };
        var gw = new EvidenceGateway(List.of(src));
        var ledger = new EvidenceLedger();
        var scope = EvidenceScope.live(null, "test");

        var a = gw.retrieve("web:search", EvidenceQuery.keywords("x", 1), scope, ledger);
        var b = gw.retrieve("web:search", EvidenceQuery.keywords("y", 1), scope, ledger);

        assertEquals("E1", a.items().get(0).id());
        assertEquals("E2", b.items().get(0).id(), "第二次调用不能从 E1 重新数");
        assertEquals(2, ledger.size());
        assertTrue(ledger.summary().contains("[E1]") && ledger.summary().contains("[E2]"),
            ledger.summary());
    }

    /** 同一 URI 在一次工具批里重复出现：不能发两个 E#，否则 [E2] 会指向同一来源。 */
    @Test
    void duplicateUriGetsSameEvidenceId() {
        var ledger = new EvidenceLedger();
        var first = ledger.assign(ev(LocalDate.of(2026, 11, 1), "https://a.example/x"));
        var second = ledger.assign(ev(LocalDate.of(2026, 11, 2), " https://a.example/x "));

        assertEquals("E1", first.id());
        assertEquals("E1", second.id());
        assertEquals(1, ledger.size());
    }

    /** 同一个证据重复 assign 不能换号（幂等）。 */
    @Test
    void ledgerIsIdempotent() {
        var ledger = new EvidenceLedger();
        var e = ledger.assign(ev(LocalDate.of(2026, 11, 1), "a"));
        assertEquals("E1", e.id());
        assertEquals("E1", ledger.assign(e).id());
        assertEquals(1, ledger.size());
    }


    /** 就绪态按账户判：全局没 key 但当前账户有，网关就必须放行。 */
    @Test
    void scopedReadinessLetsAnAccountKeyThrough() {
        var src = new EvidenceSource() {
            @Override public String id() { return "web:search"; }
            @Override public SourceKind kind() { return SourceKind.WEB; }
            @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.NETWORK;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.no("全局没配 key"); }
            @Override public Readiness readiness(EvidenceScope scope) {
                return scope != null && "alpha".equals(scope.accountId())
                    ? Readiness.yes() : readiness();
            }
            @Override public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope s) {
                return EvidenceResult.ok(List.of(ev(null, "hit")));
            }
        };
        var gw = new EvidenceGateway(List.of(src));

        assertEquals(EvidenceStatus.NOT_CONFIGURED, gw.retrieve("web:search",
            EvidenceQuery.keywords("x", 1), EvidenceScope.live(null, "t")).status());
        assertEquals(EvidenceStatus.OK, gw.retrieve("web:search",
            EvidenceQuery.keywords("x", 1), EvidenceScope.forAccount("alpha", null, "t")).status());
    }
}
