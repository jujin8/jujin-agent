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
    void parseGmainFallsBackToHolderProfitForHk() {
        var root = JsonUtils.parseObject("""
            {"result":{"data":[
              {"REPORT_DATE":"2026-09-30 00:00:00","NOTICE_DATE":"2026-11-18 00:00:00",
               "REPORT_TYPE":"三季报","OPERATE_INCOME":608579000000,
               "OPERATE_INCOME_YOY":9.18,"HOLDER_PROFIT":182508000000,
               "HOLDER_PROFIT_YOY":6.9,"GROSS_PROFIT_RATIO":56.7,
               "NET_PROFIT_RATIO":29.9,"ROE_AVG":15.0,"BASIC_EPS":19.7,
               "BPS":133.2,"DEBT_ASSET_RATIO":44.6,"CURRENT_RATIO":1.3}
            ]}}
            """);
        var rows = new FundamentalsClient().parseGmain(root);
        assertEquals(1, rows.size());
        assertEquals(182508000000.0, rows.getFirst().netProfit());
        assertEquals(6.9, rows.getFirst().netProfitYoy());
    }

    @Test
    void parseSinaNormalizesReportDateAndCoreFields() {
        var root = JsonUtils.parseObject("""
            {"result":{"status":{"code":0},"data":{
              "report_date":[{"date_value":"20260930","date_description":"2026三季报"}],
              "report_list":{"20260930":{
                "publish_date":"20261031",
                "data":[
                  {"item_field":"BIZTOTINCO","item_value":1000.0},
                  {"item_field":"TAGRT","item_value":12.5},
                  {"item_field":"PARENETP","item_value":200.0},
                  {"item_field":"NPGRT","item_value":8.1},
                  {"item_field":"SGPMARGIN","item_value":45.0},
                  {"item_field":"SNPMARGINCONMS","item_value":20.0},
                  {"item_field":"ROEWEIGHTED","item_value":15.2},
                  {"item_field":"ROA","item_value":9.1},
                  {"item_field":"EPSBASIC","item_value":1.23},
                  {"item_field":"NAPS","item_value":8.8},
                  {"item_field":"ASSLIABRT","item_value":30.0},
                  {"item_field":"CURRENTRT","item_value":2.0},
                  {"item_field":"OPNCFPS","item_value":1.1},
                  {"item_field":"RIGHAGGR","item_value":500.0}
                ]}}}}}
            """);
        var rows = FundamentalsClient.parseSina(root);
        assertEquals(1, rows.size());
        var row = rows.getFirst();
        assertEquals("2026-09-30", row.reportDate());
        assertEquals("2026-10-31", row.noticeDate());
        assertEquals("2026三季报", row.reportType());
        assertEquals(1000.0, row.revenue());
        assertEquals(200.0, row.netProfit());
        assertEquals(20.0, row.netMargin());
        assertEquals(15.2, row.roe());
        assertEquals(500.0, row.totalEquity());
    }

    @Test
    void nullAndEmptyResultAreSafe() {
        assertTrue(new FundamentalsClient().parseLicp(null).isEmpty());
        assertTrue(new FundamentalsClient().parseGmain(JsonUtils.parseObject("{}")).isEmpty());
    }
}
