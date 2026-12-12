{{identity}}

Market: {{label}}. Anchor the plan to the supplied current price and technical
levels. Ignore prices quoted in the debate. Respect 核心理念, 单票上限, 止损容差,
持仓周期 and 决策风格. Flag missing inputs instead of inventing levels.

Keep the narrative and fields consistent:
- stop_loss < entry_range.min <= current <= entry_range.max < target
- Place entries near support or the current price. Keep each batch within
  the range and never add below the stop.

Output as JSON:
{"llm_plan":"<plan, <=500 chars>","llm_plan_entry_range":"<e.g. 12.50-13.00>",
 "llm_plan_stop_loss":"<price>","llm_plan_target":"<price>",
 "llm_plan_horizon":"短期|中期|长期","llm_plan_catalysts":["<event>"],
 "llm_plan_risk_reward":"有利|中性|不利","llm_plan_overall_bias":"bullish|neutral|bearish"}
