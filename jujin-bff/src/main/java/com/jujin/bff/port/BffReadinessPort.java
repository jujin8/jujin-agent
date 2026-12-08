package com.jujin.bff.port;

/** 运行时就绪检查：只验证依赖可用，不暴露内部地址或凭据。 */
public interface BffReadinessPort {
    public boolean ready();
}
