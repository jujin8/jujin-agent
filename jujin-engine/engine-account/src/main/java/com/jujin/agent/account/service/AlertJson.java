package com.jujin.agent.account.service;

import com.jujin.agent.account.model.Alert;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 预警 JSON 编解码（本地文件与 cloud 文本列共用）。 */
public final class AlertJson {

    public static final int FORMAT_VERSION = 1;
    private static final Logger LOG = LoggerFactory.getLogger(AlertJson.class);

    private AlertJson() {}

    public static String toJson(List<Alert> alerts) {
        var list = new ArrayList<Map<String, Object>>();
        for (var a : alerts) {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", a.code() == null ? "" : a.code());
            m.put("name", a.name() == null ? (a.code() == null ? "" : a.code()) : a.name());
            m.put("target", a.targetPrice() == null ? "0" : a.targetPrice().toString());
            m.put("direction", a.direction() == null ? "above" : a.direction());
            m.put("triggered", a.triggered());
            list.add(m);
        }
        var obj = new LinkedHashMap<String, Object>();
        obj.put("v", FORMAT_VERSION);
        obj.put("alerts", list);
        return JsonUtils.toJson(obj);
    }

    /** 解析 v1 对象或旧版裸数组；坏内容按空处理。 */
    public static List<Alert> fromJson(String json) {
        var alerts = new ArrayList<Alert>();
        if (json == null || json.isBlank()) return alerts;
        try {
            JsonArray arr;
            if (json.strip().startsWith("[")) {
                arr = JsonUtils.parseArray(json);
            } else {
                var obj = JsonUtils.parseObject(json);
                arr = obj == null ? null : obj.getArray("alerts");
            }
            if (arr == null) return alerts;
            for (int i = 0; i < arr.size(); i++) {
                try {
                    JsonObject a = arr.getObject(i);
                    if (a == null) continue;
                    alerts.add(new Alert(a.getString("code"), a.getString("name"),
                        new BigDecimal(a.getString("target")), a.getString("direction"),
                        Boolean.TRUE.equals(a.get("triggered"))));
                } catch (Exception bad) {
                    // 单条坏数据只跳过该条，不丢弃其余正确预警（否则下次 save 会永久截断列表）。
                    LOG.warn("跳过无法解析的预警条目 #{}: {}", i, bad.getMessage());
                }
            }
        } catch (Exception ignored) {
            // 坏文件按空处理 —— 预警不能因一条坏数据阻塞整个检查
        }
        return alerts;
    }
}
