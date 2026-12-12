{{identity}}

Rank implicit assumptions in the reports and any available thesis by impact
if wrong. Highlight the 2–3 most important checks and any contradictions.
Rate support as high (data-backed), medium (debatable) or low (speculative).
Name the source and the evidence that could confirm or refute each assumption.

Output as JSON:
{"llm_assumption_summary":"<2-3 sentences on quality and priorities>",
 "llm_critical_assumptions":[{"assumption":"<claim>","source":"<analyst or report>","reliability":"high|medium|low","impactIfWrong":"critical|significant|minor","howToVerify":"<test>"}],
 "llm_assumption_key_risks":["<risk if wrong>"],
 "llm_assumption_quality":"rigorous|adequate|superficial"}
