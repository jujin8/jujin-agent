package com.jujin.bff;

/** 登录限流端口；多副本共享同一计数，避免每个 BFF 各算一份。 */
interface BffLoginRateLimiterPort {
    boolean allow(String usernameKey);

    /** 删除早于窗口的旧计数；返回删除行数。 */
    int purgeBefore(long window);
}
