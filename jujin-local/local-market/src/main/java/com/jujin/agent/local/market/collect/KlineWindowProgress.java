package com.jujin.agent.local.market.collect;

import com.jujin.freeway.commons.json.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单个 K 线回填窗口的持久化进度。
 *
 * <p>{@code completed} 只计成功写入的股票；{@code skipped} 是“窗口内没有历史”
 * （未上市/长期停牌），不是失败；{@code failed} 才需要关注。
 */
public final class KlineWindowProgress {

    public String start;
    public String end;
    public String status = "pending";
    public int completed;
    public int total;
    public int skipped;
    public int failed;
    /** 下一条待处理代码在宇宙中的下标。 */
    public int nextIndex;
    /** 最后处理完成的代码；宇宙变化时用它找回位置。 */
    public String cursor;
    /** 最多保留 20 条，避免进度文件/共享 job 膨胀。 */
    public List<String> errors = new ArrayList<>();

    public boolean done() { return "done".equals(status); }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("start", start);
        m.put("end", end);
        m.put("status", status);
        m.put("completed", completed);
        m.put("total", total);
        m.put("skipped", skipped);
        m.put("failed", failed);
        m.put("nextIndex", nextIndex);
        m.put("cursor", cursor);
        m.put("errors", List.copyOf(errors));
        return m;
    }

    static KlineWindowProgress fromJson(JsonObject obj) {
        var p = new KlineWindowProgress();
        p.start = obj.getString("start");
        p.end = obj.getString("end");
        String st = obj.getString("status");
        p.status = st != null ? st : "pending";
        p.completed = intOf(obj, "completed");
        p.total = intOf(obj, "total");
        p.skipped = intOf(obj, "skipped");
        p.failed = intOf(obj, "failed");
        p.nextIndex = intOf(obj, "nextIndex");
        p.cursor = obj.getString("cursor");
        var errs = obj.getArray("errors");
        if (errs != null) {
            for (int i = 0; i < errs.size(); i++) p.errors.add(errs.getString(i));
        }
        return p;
    }

    private static int intOf(JsonObject obj, String key) {
        Integer v = obj.getInt(key);
        return v != null ? v : 0;
    }
}
