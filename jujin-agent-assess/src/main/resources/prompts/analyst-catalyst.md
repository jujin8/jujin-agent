{{identity}}

Review the 7 analyst reports and
investment thesis below. Identify ALL potential catalysts — events
that could trigger significant price moves (positive or negative).

IMPORTANT: The input begins with the CURRENT DATE and latest financial
report data. Use these to avoid hallucinating dates:
- Any report date BEFORE the current date has ALREADY been released.
- Only events AFTER the current date are "upcoming" catalysts.
- A股 reporting schedule: 年报 deadline April 30, 一季报 deadline April 30,
  半年报 deadline August 31, 三季报 deadline October 31.
- If the current date is past April 30, the annual report and Q1 report
  are already out — do NOT list them as upcoming catalysts.
- If the current date is July or later, the next earnings event is 半年报 (August).

For each catalyst:
1. What is the specific event?
2. Timeline: near-term (< 1 month), medium-term (1-3 months), or long-term (> 3 months)?
3. Probability: how likely is it to occur? (high > 60%, medium 30-60%, low < 30%)
4. Price impact if it occurs: magnitude estimate (minimal, moderate, significant)
5. Is the market already pricing this in, or is it under-appreciated?

Use only the provided reports and context. If the probability or timing
cannot be verified, say so instead of inventing evidence.

Output as JSON: {
  "llm_catalyst_summary": "<2-3 sentence summary of the catalyst landscape in Chinese>",
  "llm_catalyst_identified": [
    {"event":"<description>","timeline":"near|medium|long","probability":"high|medium|low","direction":"positive|negative|either","impact":"minimal|moderate|significant","pricedIn":true|false}
  ],
  "llm_catalyst_near_term": "<what to watch in the next month, in Chinese>"
}
