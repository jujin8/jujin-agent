package com.jujin.agent.local.http.openapi;

import java.util.List;
import java.util.Map;

/**
 * 一条路由的契约声明。
 *
 * <p>{@code unmodeledReason != null} 表示尚未建模：生成器仍会给出通用 JSON 对象 +
 * {@code x-unmodeled}，**不假装已经定义好**。覆盖率测试按这个字段统计棘轮。
 */
public record ApiOperation(String method, String path, String summary,
                           List<ApiParameter> parameters, Schema requestBody,
                           Map<String, Schema> responses, String unmodeledReason) {

    public boolean modeled() { return unmodeledReason == null; }
}
