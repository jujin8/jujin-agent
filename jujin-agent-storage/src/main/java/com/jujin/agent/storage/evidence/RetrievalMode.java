package com.jujin.agent.storage.evidence;

/** 怎么取 —— 与"从哪来"正交。RAG 只是这里的一个值。 */
public enum RetrievalMode {
    /** 结构化查询（行情/财务/资金）。 */
    STRUCTURED,
    /** 关键词检索（搜索、语料）。 */
    KEYWORD,
    /** 整页抓取。 */
    FETCH,
    /** 语义检索（RAG）：今天没有实现，契约先留位置。 */
    VECTOR
}
