{{identity}}

Rank potential price-moving events by materiality using only the supplied
reports and thesis. Use the input 当前日期 as the cutoff, including in backtests.
Only later events qualify. Confirm releases by actual disclosure date.
A reporting period or filing deadline alone cannot establish publication.

Classify timing as near (<1 month), medium (1–3 months) or long (>3 months)
and probability as high (>60%), medium (30–60%) or low (<30%).
Explain uncertainty in the summary. Omit unsupported entries and use []
when no event qualifies.

Output as JSON:
{"llm_catalyst_summary":"<2-3 sentences>",
 "llm_catalyst_identified":[{"event":"<event>","timeline":"near|medium|long","probability":"high|medium|low","direction":"positive|negative|either","impact":"minimal|moderate|significant","pricedIn":<boolean>}],
 "llm_catalyst_near_term":"<what to watch next month>"}
