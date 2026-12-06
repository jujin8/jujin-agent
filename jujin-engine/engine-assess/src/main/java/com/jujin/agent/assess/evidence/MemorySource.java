package com.jujin.agent.assess.evidence;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.evidence.*;
import com.jujin.agent.runtime.evidence.*;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;

/**
 * 历史诊断记忆（local）→ 证据 —— "以前是怎么判断这只票的"。
 *
 * <p>检索按**结构化**的条件（账户 + 股票 + 角色），不是关键词：记忆本身就是按这三个维度
 * 组织的（`accounts/<id>/diagnosis/memory/`），拿关键词去扫等于把结构丢掉再猜。
 *
 * <p>账户边界在这里是硬约束：记忆只属于产生它的账户，`scope.accountId` 为空直接拒 ——
 * 静默回落到某个默认账户，"串味"会以另一种形式回来（S5 已经为此做过目录级迁移）。
 */
public final class MemorySource implements EvidenceSource {

    /** 取记忆的那一步：生产走 DiagnosisMemories，测试可替换。 */
    @FunctionalInterface
    interface MemoryLookup {
        String contextFor(String accountId, String code, String role);
    }

    private final MemoryLookup lookup;

    @Inject
    public MemorySource(DiagnosisMemories memories) {
        this.lookup = (accountId, code, role) ->
            memories.forAccount(accountId).getAnalystContextForPrompt(code, role);
    }

    /** 测试用。 */
    MemorySource(MemoryLookup lookup) {
        this.lookup = lookup;
    }

    @Override public String id() { return "memory:diagnosis"; }
    @Override public SourceKind kind() { return SourceKind.LOCAL; }
    @Override public RetrievalMode mode() { return RetrievalMode.STRUCTURED; }
    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
    @Override public CostTier cost() { return CostTier.FREE; }
    @Override public Readiness readiness() { return Readiness.yes(); }

    @Override
    public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope scope) {
        String code = q == null ? null : q.structured().get("code");
        if (code == null || code.isBlank()) return EvidenceResult.empty("缺少 code");
        String accountId = scope == null ? null : scope.accountId();
        if (accountId == null || accountId.isBlank()) {
            return EvidenceResult.empty("没有账户上下文，无法取历史记忆（记忆按账户隔离）");
        }
        String role = q.structured().getOrDefault("role", "manager");
        String text;
        try {
            text = lookup.contextFor(accountId, code, role);
        } catch (RuntimeException e) {
            return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE,
                "读取历史记忆失败：" + e.getMessage());
        }
        if (text == null || text.isBlank()) {
            return EvidenceResult.empty("该账户下没有 " + code + " 的历史诊断记忆");
        }
        var e = new Evidence(id(), code + " 历史诊断记忆（" + role + "）",
            "memory:" + accountId + ":" + code + ":" + role,
            truncate(text, 2000), null, Instant.now(), null, "memory", false, null);
        return EvidenceResult.ok(List.of(e));
    }

    private static String truncate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
