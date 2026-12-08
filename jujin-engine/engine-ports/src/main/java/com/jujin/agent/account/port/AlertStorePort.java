package com.jujin.agent.account.port;

import com.jujin.agent.account.model.Alert;
import java.util.List;

/** 价格预警的账户私有存储端口；本地 JSON / cloud Postgres 同一语义。 */
public interface AlertStorePort {

    List<Alert> load(String accountId);

    void save(String accountId, List<Alert> alerts);

    /** 有预警数据的账户（定时检查要遍历它们）。 */
    List<String> accounts();
}
