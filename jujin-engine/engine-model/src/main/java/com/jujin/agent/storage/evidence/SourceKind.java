package com.jujin.agent.storage.evidence;

/**
 * 数据来源的**唯一两类**。
 *
 * <p>RAG 不在这里：它是"取用方式"（{@link RetrievalMode#VECTOR}），可以跑在任一类来源上。
 */
public enum SourceKind {
    /** 公网内容：搜索、页面、公告、新闻。 */
    WEB,
    /** 我们自己存下来的：行情库、已物化页面、报告、记忆。 */
    LOCAL
}
