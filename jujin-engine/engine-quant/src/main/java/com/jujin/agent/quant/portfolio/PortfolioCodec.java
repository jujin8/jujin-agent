package com.jujin.agent.quant.portfolio;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组合快照的 JSON codec —— 本地文件与 Postgres 两个仓储的**唯一**字段映射。
 *
 * <p>此前两边各手写一份 cash/trades/holdings 映射；新增字段只改一边、或者
 * {@code costBasis} 有一边读错，都会让“换存储”变成数据漂移。适配器只负责
 * 存取字符串/文件，字段语义留在这里。
 */
public final class PortfolioCodec {

    /** 新组合的初始现金（与 PortfolioService 同源）。 */
    public static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");

    private PortfolioCodec() {}

    /** 解析快照；{@code cash} 缺失按初始现金（cloud 旧数据的兼容口径）。 */
    public static PortfolioSnapshot decode(JsonObject obj, long version) {
        BigDecimal cash = obj.getString("cash") == null
            ? INITIAL_CASH : new BigDecimal(obj.getString("cash"));
        var trades = new ArrayList<Trade>();
        JsonArray arr = obj.getArray("trades");
        if (arr != null) {
            for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new Trade(t.getString("date"), t.getString("code"),
                    t.getString("name"), TradeDecision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), new BigDecimal(t.getString("fee")), t.getString("reason")));
            }
        }
        var holdings = new ArrayList<Holding>();
        JsonArray hArr = obj.getArray("holdings");
        if (hArr != null) {
            for (int i = 0; i < hArr.size(); i++) {
                JsonObject h = hArr.getObject(i);
                holdings.add(new Holding(h.getString("code"), h.getString("name"),
                    h.getInt("shares"), new BigDecimal(h.getString("costBasis"))));
            }
        }
        return new PortfolioSnapshot(cash, trades, holdings, version);
    }

    /** 公共 JSON 字段（cash/trades/holdings）；文件格式再自行加版本号。 */
    public static Map<String, Object> toMap(PortfolioSnapshot snapshot) {
        var m = new LinkedHashMap<String, Object>();
        m.put("cash", snapshot.cash().toString());
        m.put("trades", snapshot.trades().stream().map(t -> Map.of(
            "date", t.date(), "code", t.code(), "name", t.name(),
            "decision", t.decision().name(), "position", t.positionPct(),
            "price", t.price().toString(), "shares", t.shares(),
            "fee", t.fee().toString(), "reason", t.reason() == null ? "" : t.reason())).toList());
        m.put("holdings", snapshot.holdings().stream().map(h -> Map.of(
            "code", h.code(), "name", h.name(), "shares", h.shares(),
            "costBasis", h.costBasis().toString())).toList());
        return m;
    }
}
