package com.jujin.agent.content.docs;

import java.util.List;

/**
 * 账户内容索引的一致性报告。
 *
 * <p>只报告，不自动修复：缺失正文可能还能从对象存储恢复，孤儿正文也可能是索引写失败
 * 留下的唯一副本；自动删/补会比"不一致"更危险。修复由显式的运维/重建动作完成。
 */
public record IndexAudit(String accountId, int indexed, int objects, List<Issue> issues) {

    public record Issue(String code, String key, String detail) {}

    public boolean clean() {
        return issues.isEmpty();
    }
}
