package com.jujin.bff.port;

/** 登录限流端口；多副本共享同一计数，避免每个 BFF 各算一份。 */
public interface BffLoginRateLimiterPort {
    public boolean allow(String usernameKey);

    /** 删除早于窗口的旧计数；返回删除行数。 */
    public int purgeBefore(long window);
}
