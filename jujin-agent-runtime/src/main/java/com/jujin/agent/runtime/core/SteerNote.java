package com.jujin.agent.runtime.core;

/**
 * 用户在一轮跑着的时候补充的一句话。
 *
 * <p>为什么带 id：投递、生效、转队列是**三次发生在不同地方**的状态变化，
 * 客户端要靠同一个 id 把气泡从"发送中"改成"已送达"或"已转为排队"。
 * 没有 id 的话，界面只能靠文案猜是哪一条。
 *
 * @param id   投递时分配的稳定标识（客户端回显与撤销都按它）
 * @param text 原文（不含任何注入前缀 —— 前缀是注入时才加的，别写进记录）
 */
public record SteerNote(String id, String text) { }
