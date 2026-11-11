package com.jujin.agent.storage.evidence;

/**
 * 一次取用的结局 —— **必须分类**。
 *
 * <p>本项目在这条上栽过两次：把"模型拒答"当解析失败、把"没接搜索"当"网上没有"。
 * 两者都源于同一个偷懒：用"空结果"表达三种完全不同的事。
 */
public enum EvidenceStatus {
    /** 取到了（items 可能非空）。 */
    OK,
    /** 真的没有（搜索成功但没命中、语料里确实没有）。 */
    EMPTY,
    /** 没接这条源（没配 key、没开开关）—— 不是"没有"，是我们不知道。 */
    NOT_CONFIGURED,
    /** 凭据无效。 */
    AUTH,
    /** 限流/配额。 */
    RATE_LIMIT,
    /** 安全闸拒绝（内网、非 http、反爬）。 */
    BLOCKED,
    /** 网络/超时。 */
    TIMEOUT,
    /** 上游返回了但不可解析。 */
    BAD_RESPONSE
}
