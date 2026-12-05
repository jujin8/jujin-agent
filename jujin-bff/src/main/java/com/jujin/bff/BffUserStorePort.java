package com.jujin.bff;

import java.io.IOException;

/** 用户目录端口；file 用于单实例，PostgreSQL 用于多副本/统一用户数据。 */
interface BffUserStorePort {
    BffUser authenticate(String username, String password);

    BffUser findByUserId(String userId);

    void add(String username, String userId, String accountId, String password)
            throws IOException;

    int size();
}
