package com.jujin.agent.content.docs;

import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;

/**
 * 索引修复 —— **显式动作**，不混进只读审计。
 *
 * <p>只做可逆/不丢正文的修复：
 * <ul>
 *   <li>删除迁移遗留的旧 index.jsonl 对象；</li>
 *   <li>把孤儿报告正文补登记为 legacy 索引；</li>
 *   <li>可选清理“索引指向的正文已不存在”的悬空索引行（需显式 prune）；</li>
 * </ul>
 * 正文缺失、哈希/字符数不一致、孤儿文档正文只报告，不自动删除或改写。
 *
 * <p>默认 dry-run；调用方必须显式 `apply=true` 才落变更。
 */
public final class IndexRepair {

    public record Action(String code, String key, String detail) {}

    public record Result(String accountId, boolean applied, List<Action> actions,
                         IndexAudit documents, IndexAudit reports) {
        public boolean changed() {
            return !actions.isEmpty();
        }
    }

    private final DocumentStore documents;
    private final ReportStore reports;

    @Inject
    public IndexRepair(DocumentStore documents, ReportStore reports) {
        this.documents = documents;
        this.reports = reports;
    }

    /** dry-run：只列出计划动作。 */
    public Result plan(String accountId) {
        return repair(accountId, false, false);
    }

    /** 应用安全修复；`pruneDangling=true` 时才删除悬空索引行。 */
    public Result repair(String accountId, boolean apply, boolean pruneDangling) {
        var actions = new ArrayList<Action>();
        actions.addAll(documents.repair(accountId, apply, pruneDangling));
        actions.addAll(reports.repair(accountId, apply, pruneDangling));
        return new Result(accountId, apply, List.copyOf(actions),
            documents.audit(accountId), reports.audit(accountId));
    }
}
