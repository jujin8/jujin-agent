package com.jujin.agent.local.market;

import com.jujin.agent.market.client.FundamentalsClient;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 解析层不得自带"只留 20 期"的上限。
 *
 * <p>真实缺陷是**双层截断**：抓取请求写着 {@code pageSize=20}，解析循环又写着
 * {@code Math.min(data.size(), 20)}。只改一层没用 —— 实测把 pageSize 改成 200 后
 * 仍然只拿到 20 期（`600519` 应返回 104 期）。两层叠起来导致库里永远只有 5 年财报，
 * 2021Q1–Q3 缺失 → 2022 的成长因子全为空，而这一切**不报错**。
 */
class FundamentalsParseDepthTest {

    private static String payload(int rows, String dateField) {
        var sb = new StringBuilder("{\"result\":{\"data\":[");
        for (int i = 0; i < rows; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"").append(dateField).append("\":\"2020-03-31\",\"BASIC_EPS\":1.0}");
        }
        return sb.append("]}}").toString();
    }

    @Test
    void cnParserKeepsEveryRow() {
        int rows = 45;
        var parsed = new FundamentalsClient()
            .parseLicp(JsonUtils.parseObject(payload(rows, "REPORTDATE")));
        assertEquals(rows, parsed.size(),
            "解析不得按 20 期截断 —— 应把上游返回的全部期次留下");
    }

    @Test
    void overseasParserKeepsEveryRow() {
        int rows = 37;
        var parsed = new FundamentalsClient()
            .parseGmain(JsonUtils.parseObject(payload(rows, "REPORT_DATE")));
        assertEquals(rows, parsed.size(), "美股/港股解析同样不得截断");
    }
}
