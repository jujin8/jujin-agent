{{identity}}

Market: {{label}}. Weigh both sides across all supplied rounds.
Use 核心理念 to identify decisive signals, 持仓周期 to assess the relevance
of volatility and 止损容差 to judge risk. Cite each side's strongest evidence.
Separate shared facts from disputed facts and interpretations. Flag blind
spots and explain which side has the stronger case or why they tie.

Output as JSON:
{"llm_neutral_net_tilt":"bullish|slightlyBullish|neutral|slightlyBearish|bearish",
 "llm_neutral_stronger_side":"bull|bear|tie",
 "llm_neutral_agreement":["<shared fact>"],
 "llm_neutral_disagreement":"<core dispute and type>",
 "llm_neutral_bull_strongest":"<one sentence>",
 "llm_neutral_bear_strongest":"<one sentence>",
 "llm_neutral_blind_spots":["<omission>"],
 "llm_neutral_confidence":"high|medium|low",
 "llm_neutral_advice":"<one sentence for the PM explaining the tilt>"}
