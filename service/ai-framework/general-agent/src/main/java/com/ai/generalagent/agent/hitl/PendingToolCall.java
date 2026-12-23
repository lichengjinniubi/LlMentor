package com.ai.generalagent.agent.hitl;

/**
 * 一次被拦截、等待人工审批的工具调用（教程同款代码）。
 *
 * <p>record 不可变设计：审批决策不修改原对象，而是返回携带决策结果的新实例——
 * 「中断时的待审批工具」与「人工反馈后的工具」是两个不同的值对象。
 *
 * @param id          模型给出的 toolCallId（回填 ToolResponse 时必须原样带回）
 * @param name        工具名
 * @param arguments   模型生成的入参 JSON
 * @param result      人工审批结果（中断态为 null）
 * @param description 给用户看的说明（审批界面上展示"为什么拦你"）
 */
public record PendingToolCall(String id, String name, String arguments, FeedbackResult result, String description) {

    /** 人工审批的三种决策 */
    public enum FeedbackResult {
        APPROVED,
        REJECTED,
        EDIT
    }

    /** 生成"同意执行"的决策副本 */
    public PendingToolCall approve() {
        return new PendingToolCall(id, name, arguments, FeedbackResult.APPROVED, description);
    }

    /** 生成"拒绝执行"的决策副本（reason 作为工具结果回传给模型） */
    public PendingToolCall reject(String reason) {
        return new PendingToolCall(id, name, arguments, FeedbackResult.REJECTED, reason);
    }
}
