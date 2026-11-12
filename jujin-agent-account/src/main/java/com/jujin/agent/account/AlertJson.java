package com.jujin.agent.account;

import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 预警 JSON 编解码（本地文件与 cloud 文本列共用）。 */
public final class AlertJson {

    public static final int FORMAT_VERSION = 1;

    private AlertJson() {}

    public static String toJson(List<AlertService.Alert> alerts) {
        var list = new ArrayList<Map<String, Object>>();
        for (var a : alerts) {
            list.add(Map.of("code", a.code(), "name", a.name(),
                "target", a.targetPrice().toString(), "direction", a.direction(),
                "triggered", a.triggered()));
        }
        var obj = new LinkedHashMap<String, Object>();
        StoreFormat.putVersion(obj, FORMAT_VERSION);
        obj.put("alerts", list);
        return JsonUtils.stringify(obj);
    }

    /** 解析 v1 对象或旧版裸数组；坏内容按空处理。 */
    public static List<AlertService.Alert> fromJson(String json) {
        var alerts = new ArrayList<AlertService.Alert>();
        if (json == null || json.isBlank()) return alerts;
        try {
            JsonArray arr;
            var obj = JsonUtils.parseObject(json);
            if (obj != null && obj.getArray("alerts") != null) {
                arr = obj.getArray("alerts");
            } else {
                arr = JsonUtils.parseArray(json);
            }
            for (int i = 0; i < arr.size(); i++) {
                JsonObject a = arr.getObject(i);
                alerts.add(new AlertService.Alert(a.getString("code"), a.getString("name"),
                    new BigDecimal(a.getString("target")), a.getString("direction"),
                    Boolean.TRUE.equals(a.get("triggered"))));
            }
        } catch (Exception ignored) {
            // 坏文件按空处理 —— 预警不能因一条坏数据阻塞整个检查
        }
        return alerts;
    }
}
