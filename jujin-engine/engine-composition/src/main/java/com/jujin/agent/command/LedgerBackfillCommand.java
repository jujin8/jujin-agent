package com.jujin.agent.command;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.AbilityContext;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * “回填到期决策”命令 —— 第一个 Web/TUI/Agent 三端共用样板。
 *
 * <p>它只负责调用已有的 {@link LedgerBackfill}，不重算回填口径；
 * 幂等性由账本按 {@code diagnosis_id} 覆盖保证。
 */
public final class LedgerBackfillCommand implements CommandHandler {

    public static final String ID = "ledger_backfill";

    public static final CommandDescriptor DESCRIPTOR = new CommandDescriptor(
        ID,
        "回填到期决策",
        "扫描已到期决策，按真实日线回填收益/超额/最大不利偏移；幂等，可重复运行。",
        "用户要求结算决策、查看准确率前需要补齐历史结果时",
        Map.of("type", "object", "properties", Map.of(
            "today", Map.of("type", "string",
                "description", "可选的 YYYY-MM-DD；默认今天，仅用于验证“假设今天是某天”")
        )),
        Sensitivity.WRITE,
        CostTier.FREE,
        true
    );

    private final LedgerBackfill backfill;

    public LedgerBackfillCommand(LedgerBackfill backfill) {
        this.backfill = backfill;
    }

    @Override
    public CommandResult execute(AbilityContext context, Map<String, Object> args) {
        LocalDate today = MarketTime.today();
        Object raw = args.get("today");
        if (raw != null && !String.valueOf(raw).isBlank()) {
            try {
                today = LocalDate.parse(String.valueOf(raw).strip());
            } catch (RuntimeException e) {
                return CommandResult.failed("today 必须是 YYYY-MM-DD：" + raw);
            }
        }
        var s = backfill.run(context.accountId(), today);
        var data = new LinkedHashMap<String, Object>();
        data.put("account", context.accountId());
        data.put("today", today.toString());
        data.put("scanned", s.scanned());
        data.put("filled", s.filled());
        data.put("skippedNotMature", s.skippedNotMature());
        data.put("skippedNoData", s.skippedNoData());
        String message = "回填完成：扫描 " + s.scanned() + " 条，回填 " + s.filled()
            + " 条，未到期 " + s.skippedNotMature() + " 条，无数据 "
            + s.skippedNoData() + " 条。";
        return CommandResult.ok(data, message);
    }
}
