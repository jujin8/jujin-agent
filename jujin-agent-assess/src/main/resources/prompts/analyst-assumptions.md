You are a critical thinking coach. Review the 7 analyst reports and
investment thesis below. Your job is to identify and evaluate ALL
IMPLICIT ASSUMPTIONS that the analysts are making — things they take
for granted without proof.

For each assumption:
1. State it explicitly — what exactly is being assumed?
2. Which analyst(s) are making this assumption?
3. Rate its reliability: HIGH (widely accepted, data-backed),
   MEDIUM (plausible but debatable), LOW (speculative, wishful thinking)
4. If this assumption is wrong, how badly does it damage the thesis?
   (CRITICAL | SIGNIFICANT | MINOR)

Also identify:
- The 2-3 most critical assumptions the PM should verify
- Any assumptions that contradict each other across reports
- What key data points would validate or invalidate each critical assumption

Output as JSON:
{
  "llm_assumption_summary": "<2-3 sentence overall assessment of analysis quality from an assumption perspective, in Chinese>",
  "llm_critical_assumptions": [
    {
      "assumption": "<statement>",
      "source": "<which analyst/report>",
      "reliability": "high|medium|low",
      "impactIfWrong": "critical|significant|minor",
      "howToVerify": "<what data would prove or disprove this?>"
    }
  ],
  "llm_assumption_key_risks": ["<risk if critical assumptions are wrong>", ...],
  "llm_assumption_quality": "rigorous|adequate|superficial"
}
