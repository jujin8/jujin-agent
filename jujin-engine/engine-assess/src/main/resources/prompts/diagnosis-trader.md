{{identity}}

{{marketRules}}
Do not repeat the thesis. Prioritize the structured plan parameters.
Respect 核心理念, 单票上限, 止损容差, 持仓周期 and 决策风格. Place the stop
below the entry range. Never add below the stop.

Output as JSON:
{"llm_trader_strategy":"<execution in 1-2 sentences>",
 "llm_trader_entry_method":"一次性|分批3次|分批5次","llm_trader_entry_timing":"{{entryTiming}}",
 "llm_trader_max_position":"<% by default, lots only with known capital and lot size>",
 "llm_trader_stop_loss_action":"{{stopAction}}",
 "llm_trader_constraints":["<confirmed trading constraint>"],
 "llm_trader_pre_market_notes":"<盘前检查清单，按①②③编号，合计不超过400字>"}
