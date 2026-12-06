package com.jujin.agent.market.client;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.client.FundamentalsClient;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 基本面抓取的请求参数 —— 页大小与排序决定了"能拿到多少历史"。
 *
 * <p>为什么值得单测：{@code pageSize=20} 且 CN 不带排序时，每只股票只落最近 20 期，
 * 2021 年的季报就掉在窗口外 → 2022 全年的 {@code EPS_GROWTH / REV_GROWTH /
 * GROWTH_ACCEL} 全部为空（成长因子按 NEUTRAL(50) 参与评分）。这个缺陷**不报错**，
 * 只有对账数据才发现，所以用断言钉住。
 */
class FundamentalsClientUrlTest {

    private static String cnUrl() {
        return FundamentalsClient.fundamentalsUrl(
            "RPT_LICO_FN_CPD", "SECURITY_CODE", "600519", Market.CN);
    }

    /** 一只能有的全部历史（上游单页上限实测 ≥200，600519 共 104 期）。 */
    @Test
    void cnFetchesFullHistoryInOnePage() {
        assertTrue(cnUrl().startsWith("https://datacenter.eastmoney.com/api/data/v1/get"),
            "必须用可达的 datacenter 主机: " + cnUrl());
        assertTrue(cnUrl().contains("pageSize=200"),
            "页大小必须是 200：20 期 ≈ 5 年，会让 2022 的成长因子拿不到去年同期 → " + cnUrl());
    }

    /** 不带排序时上游返回顺序不保证，20 期窗口的边界会飘。 */
    @Test
    void cnSortsByReportDateDesc() {
        assertTrue(cnUrl().contains("sortColumns=REPORTDATE&sortTypes=-1"),
            "CN 必须显式按 REPORTDATE 倒序，否则拿到的期次不确定: " + cnUrl());
    }

    /** 美股/港股用的是另一个报表与排序字段（REPORT_DATE），别被同一套参数带偏。 */
    @Test
    void overseasUsesItsOwnSortColumn() {
        var us = FundamentalsClient.fundamentalsUrl(
            "RPT_USF10_FN_GMAININDICATOR", "SECUCODE", "AAPL.O", Market.US);
        assertTrue(us.contains("pageSize=200"), us);
        assertTrue(us.contains("sortColumns=REPORT_DATE&sortTypes=-1"), us);
    }
}
