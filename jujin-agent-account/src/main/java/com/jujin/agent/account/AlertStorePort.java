package com.jujin.agent.account;

import java.util.List;

/** 价格预警的账户私有存储端口；本地 JSON / cloud Postgres 同一语义。 */
public interface AlertStorePort {

    List<AlertService.Alert> load(String accountId);

    void save(String accountId, List<AlertService.Alert> alerts);

    /** 有预警数据的账户（定时检查要遍历它们）。 */
    List<String> accounts();
}
