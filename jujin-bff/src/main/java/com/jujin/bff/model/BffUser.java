package com.jujin.bff.model;

/** BFF 用户身份；passwordHash 只存在用户存储内部，不返回给客户端。 */
public record BffUser(String userId, String accountId, String username, String passwordHash) {}
