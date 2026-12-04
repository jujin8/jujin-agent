package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 财报历史读取端口。
 *
 * <p>{@code publishLagDays} 是**披露滞后**：用 asOf 往前推可用的财报，而不是按报告期
 * 直接取 —— 否则会出现"4 月就能看到年报"的前视偏差。这个参数属于业务语义，
 * 所以放在端口上游由调用方决定，而不是藏在存储实现里。
 */
public interface FundamentalPort {

    /** 截至 asOf（按披露滞后）的财报行（新→旧）。 */
    List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters);

    default Optional<LocalDate> earliestDate(String code) { return Optional.empty(); }
}
