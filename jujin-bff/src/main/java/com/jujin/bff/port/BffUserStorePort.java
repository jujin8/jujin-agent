package com.jujin.bff.port;

import com.jujin.bff.model.BffUser;

import java.io.IOException;

/** 用户目录端口；file 用于单实例，PostgreSQL 用于多副本/统一用户数据。 */
public interface BffUserStorePort {
    public BffUser authenticate(String username, String password);

    public BffUser findByUserId(String userId);

    public void add(String username, String userId, String accountId, String password)
            throws IOException;

    public int size();
}
