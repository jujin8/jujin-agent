package com.jujin.agent.market.client;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FundamentalsClientTest {

    @Test
    void parseLicpDerivesNetMarginAndKeepsAllRows() {
        var root = JsonUtils.parseObject("""
            {"result":{"data":[
              {"REPORTDATE":"2026-09-30","NOTICE_DATE":"2026-10-30",
               "TOTAL_OPERATE_INCOME":1000000000,"YSTZ":12.5,
               "PARENT_NETPROFIT":200000000,"SJLTZ":8.1,
               "XSMLL":45.0,"WEIGHTAVG_ROE":15.2,"BASIC_EPS":1.23,
               "BPS":8.8,"MGJYXJJE":1.1},
              {"REPORTDATE":"2025-12-31"}
            ]}}
            """);
        var rows = new FundamentalsClient().parseLicp(root);
        assertEquals(2, rows.size());
        assertEquals(20.0, rows.getFirst().netMargin(), 1e-9);
        assertEquals(45.0, rows.getFirst().grossMargin());
        assertEquals(1.23, rows.getFirst().eps());
        assertNull(rows.getLast().netMargin());
    }

    @Test
    void parseGmainMapsUsFieldsAndFormatHandlesEmpty() {
        var root = JsonUtils.parseObject("""
            {"result":{"data":[
              {"REPORT_DATE":"2026-09-30","NOTICE_DATE":"2026-10-30","REPORT_TYPE":"Q3",
               "OPERATE_INCOME":1.0e9,"OPERATE_INCOME_YOY":0.1,
               "PARENT_HOLDER_NETPROFIT":2.0e8,"PARENT_HOLDER_NETPROFIT_YOY":0.2,
               "GROSS_PROFIT_RATIO":0.45,"NET_PROFIT_RATIO":0.2,
               "ROE_AVG":0.15,"ROA":0.08,"BASIC_EPS":1.2,"BPS":8.0,
               "DEBT_ASSET_RATIO":0.3,"CURRENT_RATIO":2.0}
            ]}}
            """);
        var rows = new FundamentalsClient().parseGmain(root);
        assertEquals(1, rows.size());
        assertEquals("Q3", rows.getFirst().reportType());
        assertEquals(0.45, rows.getFirst().grossMargin());
        assertEquals(2.0, rows.getFirst().currentRatio());
        assertTrue(FundamentalsClient.format(rows).contains("关键财务指标"));
        assertEquals("暂无财务指标数据。", FundamentalsClient.format(java.util.List.of()));
    }

    @Test
    void nullAndEmptyResultAreSafe() {
        assertTrue(new FundamentalsClient().parseLicp(null).isEmpty());
        assertTrue(new FundamentalsClient().parseGmain(JsonUtils.parseObject("{}")).isEmpty());
    }
}
