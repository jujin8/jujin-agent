package com.jujin.bff;

/** 运行时就绪检查：只验证依赖可用，不暴露内部地址或凭据。 */
interface BffReadinessPort {
    boolean ready();
}
