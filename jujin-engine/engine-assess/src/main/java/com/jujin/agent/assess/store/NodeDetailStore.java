package com.jujin.agent.assess.store;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;
import java.util.Map;

/**
 * 诊断节点明细缓存端口 —— 保存一次诊断中所有节点的输出，供前端重放。
 *
 * <p><b>accountId 必填</b>：节点明细包含账户私有诊断内容，不能按
 * 股票/日期跨账户复用；本地实现落在 {@code accounts/<id>/diagnosis/node-cache/}，
 * cloud 实现落在共享 Postgres 但以 account_id 分区。
 */
public interface NodeDetailStore {

    /** 节点明细：label/progress 用于前端展示，sentiment/summary 为节点内容。 */
    record Detail(String label, int progress, String sentiment, String summary) {}

    void save(String accountId, String code, Market market, String style, String mode,
              LocalDate date, Map<String, Detail> nodes);

    Map<String, Detail> load(String accountId, String code, Market market, String style,
                             String mode, LocalDate date);

    boolean exists(String accountId, String code, Market market, String style,
                   String mode, LocalDate date);
}
