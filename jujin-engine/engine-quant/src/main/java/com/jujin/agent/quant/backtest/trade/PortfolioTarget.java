package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;

/**
 * 组合目标 — 组合构建层（PortfolioConstruction）的输出，执行层（OrderExecution）的输入。
 *
 * <p>对齐 LEAN Algorithm Framework 的 PortfolioTarget 语义：
 * 信号层只表达意图，组合层把意图 + 风控 + 槽位换算成"对某标的的目标操作"，
 * 执行层负责翻译成订单（含手数/价格/费用边界）。目标本身不含价格 — 价格在执行层注入。
 */
public record PortfolioTarget(
    String      code,
    String      name,
    TargetAction action,
    EntryMode   mode,        // ENTER: 建仓模式
    double      ratio,       // ADD/REDUCE: 相对当前市值的比例
    ExitReason  reason,      // EXIT: 出场原因
    String      detail,      // EXIT: 明细
    String      tag          // 日志/归因标签
) {
    public static PortfolioTarget enter(String code, String name, EntryMode mode, String tag) {
        return new PortfolioTarget(code, name, TargetAction.ENTER, mode, 0, null, null, tag);
    }

    public static PortfolioTarget exit(String code, String name, ExitReason reason, String detail) {
        return new PortfolioTarget(code, name, TargetAction.EXIT, EntryMode.FULL, 0, reason, detail, "");
    }

    public static PortfolioTarget adjust(String code, String name, TargetAction action, double ratio, String tag) {
        return new PortfolioTarget(code, name, action, EntryMode.FULL, ratio, null, null, tag);
    }

    public enum TargetAction { ENTER, EXIT, ADD, REDUCE }
}
