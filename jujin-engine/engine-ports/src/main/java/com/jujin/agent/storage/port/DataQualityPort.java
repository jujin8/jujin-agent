package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.DataQualityReport;

/**
 * L0 数据不变量校验端口 —— 上层（agent 工具/定时任务）只认"跑一遍、拿报告"，
 * 不关心规则在哪张表、用什么 SQL。
 *
 * <p>实现是 {@code storage.db.DataL0Check}；把类型换成端口，是为了让
 * `abilities` 不 import `storage.db`（端口化债务零容忍）。
 */
public interface DataQualityPort {

    /** 全量跑一遍；表不存在按 0 处理，不因此报违规。 */
    DataQualityReport quality();
}
