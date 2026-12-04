package com.jujin.agent.assess.store;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 诊断历史/索引存储端口 —— 本地 JSONL / cloud Postgres 实现同一查询语义。 */
public interface DiagnosisStorePort {

    void save(String accountId, DiagnosisResult result, Market market,
              String investStyle, String fingerprint);

    void save(String accountId, DiagnosisResult result, Market market, String investStyle);

    void save(String accountId, DiagnosisResult result, Market market);

    Optional<Map<String, Object>> loadLatest(String accountId, String code, Market market,
                                             String investStyle);

    Optional<Map<String, Object>> loadLatest(String accountId, StockIdentity stock, String investStyle);

    Optional<Map<String, Object>> findCached(String accountId, String code, Market market,
                                             String investStyle, String fingerprint);

    boolean existsToday(String accountId, String code, Market market, String investStyle);

    List<Map<String, Object>> loadRecent(String accountId, String code, Market market,
                                         String investStyle, int limit);

    List<Map<String, Object>> loadRecent(String accountId, String code, Market market, int limit);

    List<Map<String, Object>> query(String accountId, String code, int limit);

    List<Map<String, Object>> queryRange(String accountId, LocalDate from, LocalDate to, int limit);
}
