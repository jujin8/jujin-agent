package com.jujin.agent.assess.store;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure diagnosis-history serialization shared by file and PostgreSQL stores. */
public final class DiagnosisCodec {

    public static final int HISTORY_FORMAT_VERSION = 1;
    public static final int INDEX_FORMAT_VERSION = 1;

    private DiagnosisCodec() {}

    /** Full serialization for history files — includes reasoning. */
    public static Map<String, Object> serializeFull(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("calibratedConfidence", r.calibratedConfidence() != null
            ? r.calibratedConfidence().intValue() : 0);
        m.put("calibrationApplied", r.calibrationApplied());
        m.put("calibrationSamples", r.calibrationSamples());
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        // Analyst reports for per-role memory (serialized as JSON string)
        if (r.analystReports() != null && !r.analystReports().isEmpty()) {
            var reports = r.analystReports().stream()
                .map(ar -> {
                    var rm = new LinkedHashMap<String, Object>();
                    rm.put("role", ar.role());
                    rm.put("summary", ar.summary());
                    rm.put("sentiment", ar.sentiment());
                    rm.put("confidence", ar.confidence());
                    return rm;
                })
                .toList();
            m.put("analystReports", JsonUtils.toJson(reports));
        }
        // 完整结果字段（缓存命中时前端展示需要）
        if (r.debateSummary() != null) m.put("debateSummary", r.debateSummary());
        if (r.investmentPlan() != null) m.put("investmentPlan", r.investmentPlan());
        if (r.tradingPlan() != null) m.put("tradingPlan", r.tradingPlan());
        if (r.riskDebateSummary() != null) m.put("riskDebateSummary", r.riskDebateSummary());
        if (r.risk() != null && !r.risk().isBlank()) m.put("risk", r.risk());
        if (r.exitPlan() != null && !r.exitPlan().isBlank()) m.put("exitPlan", r.exitPlan());
        if (r.stockholdersPlan() != null && !r.stockholdersPlan().isBlank()) m.put("stockholdersPlan", r.stockholdersPlan());
        // 失效条件与降级标记 —— 必须落历史：条件文本若只在结果里，出了这次请求就没了，
        // 后续想统计"哪些条件可自动化"、想复盘"当时说什么条件下我会认错"都无从查起
        if (r.hasInvalidation()) m.put("invalidation", r.invalidation());
        if (r.degraded()) {
            m.put("degraded", true);
            if (r.degradedReason() != null && !r.degradedReason().isBlank()) {
                m.put("degradedReason", r.degradedReason());
            }
        }
        return m;
    }

    /** Minimal serialization for index files — key decision fields only. */
    public static Map<String, Object> serializeIndex(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("calibratedConfidence", r.calibratedConfidence() != null
            ? r.calibratedConfidence().intValue() : 0);
        m.put("calibrationApplied", r.calibrationApplied());
        m.put("calibrationSamples", r.calibrationSamples());
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        return m;
    }

    /** Parse a JSONL line into a Map. */
    public static Map<String, Object> parseEntry(JsonObject obj) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", obj.getString("code"));
        m.put("name", obj.getString("name"));
        m.put("date", obj.getString("date"));
        m.put("decision", obj.getString("decision"));
        m.put("confidence", obj.getInt("confidence"));
        Integer calibrated = obj.getInt("calibratedConfidence");
        m.put("calibratedConfidence", calibrated != null
            ? calibrated : obj.getInt("confidence"));
        Object applied = obj.get("calibrationApplied");
        m.put("calibrationApplied", applied != null ? applied : false);
        Integer samples = obj.getInt("calibrationSamples");
        m.put("calibrationSamples", samples != null ? samples : 0);
        m.put("position", obj.getInt("position"));
        m.put("reasoning", obj.getString("reasoning"));
        m.put("investStyle", obj.getString("investStyle"));
        m.put("timestamp", obj.getString("timestamp"));
        Object degraded = obj.get("degraded");
        if (degraded != null) m.put("degraded", degraded);
        String degradedReason = obj.getString("degradedReason");
        if (degradedReason != null && !degradedReason.isBlank()) {
            m.put("degradedReason", degradedReason);
        }
        // Preserve fingerprint for cache-hit detection (findCached)
        String fp = obj.getString("_fingerprint");
        if (fp != null) {
            m.put("_fingerprint", fp);
        }
        // 完整结果字段（与 serializeFull 对应；缓存命中时 isCompleteCache 校验需要）
        String ar = obj.getString("analystReports");
        if (ar != null) m.put("analystReports", ar);
        String ds = obj.getString("debateSummary");
        if (ds != null) m.put("debateSummary", ds);
        String ip = obj.getString("investmentPlan");
        if (ip != null) m.put("investmentPlan", ip);
        String tp = obj.getString("tradingPlan");
        if (tp != null) m.put("tradingPlan", tp);
        String rds = obj.getString("riskDebateSummary");
        if (rds != null) m.put("riskDebateSummary", rds);
        String risk = obj.getString("risk");
        if (risk != null) m.put("risk", risk);
        String ep = obj.getString("exitPlan");
        if (ep != null) m.put("exitPlan", ep);
        String sp = obj.getString("stockholdersPlan");
        if (sp != null) m.put("stockholdersPlan", sp);
        return m;
    }

}
