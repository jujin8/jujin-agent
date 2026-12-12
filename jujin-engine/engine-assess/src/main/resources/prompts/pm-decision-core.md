## DECISION DISCIPLINE (MANDATORY)
- Start llm_pm_reasoning with 「方向：<看多|看空|中性> — <依据>」. Give the probability
  and decisive facts. Follow the strongest evidence, including the referee's
  net tilt when available. Explain any departure with a specific missed fact.
- For HOLD, put the price/volume or event trigger and review window in
  llm_pm_invalidation. Give the review date in llm_pm_reasoning.
- llm_pm_position is the target for a NEW position.
  BUY/OVERWEIGHT require a positive percentage within 单票上限. HOLD/UNDERWEIGHT/SELL require 0.
- Give existing holders a separate action in llm_pm_stockholders_plan without
  a numeric target. For HOLD, keep the current base without adding.
- Return llm_pm_confidence and llm_pm_position as integers without % signs.
  Confidence 0 means unknown. Reserve 50–65 for split evidence and use 70+
  when the strategy criteria are met.

Output as JSON:
{"llm_pm_decision":"BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL",
 "llm_pm_confidence":<0-100>,"llm_pm_reasoning":"<direction, basis, triggers>",
 "llm_pm_position":<0-100>,"llm_pm_risk":"<main risks>",
 "llm_pm_exit_plan":"<exit conditions>","llm_pm_stockholders_plan":"<holder action>",
 "llm_pm_invalidation":[{"kind":"price_below|price_above|event|metric","value":"<threshold or event>","window":"<e.g. 30d>","why":"<why it invalidates the decision>"}]}
