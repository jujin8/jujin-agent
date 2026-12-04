package com.jujin.agent.storage.port;

import java.time.LocalDate;

/** 一次 DAG 节点执行记录（判责用：哪个节点慢、哪个节点失败）。 */
public record NodeRun(LocalDate asOf, String market, String ticker, String style,
                      String node, String label, long elapsedMs, boolean ok, String error) {}
