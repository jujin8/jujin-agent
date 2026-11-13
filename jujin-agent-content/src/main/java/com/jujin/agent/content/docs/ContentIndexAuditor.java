package com.jujin.agent.content.docs;

import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;

/**
 * 账户内容索引审计器 —— 汇总文档/报告两个 store 的只读一致性检查。
 *
 * <p>只检查，不修复。定时任务负责调用它并把 issue 推给告警通道。
 */
public final class ContentIndexAuditor {

    /** 一次全账户审计的汇总。 */
    public record Summary(int accounts, int issueAccounts, int issueCount, List<IndexAudit> audits) {
        public boolean clean() { return issueCount == 0; }
    }

    private final DocumentStore documents;
    private final ReportStore reports;

    @Inject
    public ContentIndexAuditor(DocumentStore documents, ReportStore reports) {
        this.documents = documents;
        this.reports = reports;
    }

    /** 单账户的文档 + 报告审计。 */
    public List<IndexAudit> audit(String accountId) {
        return List.of(documents.audit(accountId), reports.audit(accountId));
    }

    /** 全账户审计；单个账户失败由各 store 的 audit 转成 issue，不打断其余账户。 */
    public Summary auditAll(Iterable<String> accountIds) {
        int accounts = 0;
        int issueAccounts = 0;
        int issueCount = 0;
        var all = new ArrayList<IndexAudit>();
        for (String accountId : accountIds) {
            accounts++;
            var audits = audit(accountId);
            int n = audits.stream().mapToInt(a -> a.issues().size()).sum();
            if (n > 0) {
                issueAccounts++;
                issueCount += n;
            }
            all.addAll(audits);
        }
        return new Summary(accounts, issueAccounts, issueCount, List.copyOf(all));
    }
}
