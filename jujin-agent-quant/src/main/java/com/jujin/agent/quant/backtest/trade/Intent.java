package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.StockScore;
import com.jujin.agent.quant.backtest.Position;

import java.util.ArrayList;
import java.util.List;

/** 买入意图（含入场模式 — SCALING 首仓等确认期后补满）。 */
record BuyCandidate(StockScore score, String tag, EntryMode mode) {}

/** 卖出意图。 */
record SellCandidate(Position position, ExitReason reason, String detail) {}

/** 加仓意图（对已持仓股票追加买入）。 */
record AddCandidate(Position position, double deltaRatio, String tag) {}

/**
 * 策略每日决策 — 买卖/加仓意图 + 目标仓位。RiskManager 据此执行。
 */
public class Intent {
    public final List<BuyCandidate> buys = new ArrayList<>();
    public final List<SellCandidate> sells = new ArrayList<>();
    public final List<AddCandidate> adds = new ArrayList<>();
    public int targetCount = 1;

    /** 全额建仓意图。 */
    public Intent buy(StockScore s, String tag) {
        return buy(s, tag, EntryMode.FULL);
    }

    /** 按入场模式建仓意图（SCALING=分批首仓，确认期后补满）。 */
    public Intent buy(StockScore s, String tag, EntryMode mode) {
        buys.add(new BuyCandidate(s, tag, mode));
        return this;
    }

    public Intent sell(com.jujin.agent.quant.backtest.Position p, ExitReason r, String d) {
        sells.add(new SellCandidate(p, r, d));
        return this;
    }

    /** 加仓意图（越跌越买 / 确认期满仓）。deltaRatio = 加仓额 / 当前市值。
     *  <p>负数 = 减仓意图（择时降险用），绝对值 = 减仓比例。 */
    public Intent add(com.jujin.agent.quant.backtest.Position p, double deltaRatio, String tag) {
        adds.add(new AddCandidate(p, deltaRatio, tag));
        return this;
    }

    public Intent target(int n) { this.targetCount = n; return this; }
}
