package com.ai.generalagent.agent.hitl;

/**
 * Agent 一次调用的最终结果。
 *
 * <p>HITL 结果建模：调用方拿到 AgentResult 后只需处理「完成」（AgentFinished）
 * 与「中断」（AgentInterrupted）两种形态，调用方通过 instanceof 分支处理。
 *
 * <p>注：教程原版使用 sealed + permits 密封接口（编译器保证穷尽性），
 * 因 IDEA 原生构建的注解处理器（Lombok）对 sealed 语法存在版本兼容问题
 * （No enum constant Modifier.SEALED），此处改为普通接口，运行行为完全一致。
 */
public interface AgentResult {
}
