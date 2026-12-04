package com.jujin.agent.market.service;

import java.time.LocalDate;

/** 个股相对板块强度加速；实现可读本地缓存或云端快照。 */
@FunctionalInterface
public interface SectorRSPort {
    double getStockRSAccel(String code, LocalDate asOf);
}
