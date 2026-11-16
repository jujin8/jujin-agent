package com.jujin.agent.watch;

import com.jujin.agent.storage.AccountContext;

import java.util.List;

/** 事件复核执行口；生产实现走只读 agent 轮，测试可注入假实现。 */
public interface WatchReviewer {

    record ReviewResult(boolean ok, String text, String error, String turnId) {
        public ReviewResult {
            text = text == null ? "" : text;
            error = error == null ? "" : error;
            turnId = turnId == null ? "" : turnId;
        }

        public static ReviewResult failed(String error) {
            return new ReviewResult(false, "", error, "");
        }
    }

    ReviewResult review(AccountContext account, List<WatchEvent> events);
}
