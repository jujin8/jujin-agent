package com.jujin.agent.storage.port;

import com.jujin.agent.storage.Market;

import java.util.List;

/** 复权因子变化点写入端口。 */
public interface AdjFactorWritePort {

    /** 全量替换某股的变化点（幂等；空列表表示删除该股因子）。 */
    void save(String code, Market market, List<FactorPoint> points);

    /** 逐点比较（日期 + 0.1% 因子相对差）。 */
    static boolean samePoints(List<FactorPoint> a, List<FactorPoint> b) {
        if (a == null || b == null) return a == b;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).date().equals(b.get(i).date())) return false;
            double x = a.get(i).factor(), y = b.get(i).factor();
            if (Math.abs(x / y - 1.0) > 0.001) return false;
        }
        return true;
    }
}
