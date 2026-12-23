package com.ai.generalagent.agent.hitl;

import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.Message;

/**
 * Agent 被 HITL 中断的结果（教程同款代码）：一次「暂停」的完整现场快照。
 *
 * <p>resume 恢复执行所需的全部信息都在这三个字段里：
 * <ul>
 *   <li>pendingToolCalls——等待人工审批的工具调用列表；</li>
 *   <li>checkpointMessages——中断时刻的消息检查点（含已有对话与工具结果），
 *       resume 时从这里重建消息列表，保证上下文无缝续接；</li>
 *   <li>context——AdvisorContext 快照（含 HITLState 审批状态），
 *       resume 时原样回填，保证"会话内审批过一次"的语义跨中断保留。</li>
 * </ul>
 *
 * <p>与官方 InterruptionMetadata 的对应关系：本类是教程手写的简化版中断元数据，
 * 职责等价（携带待审批工具 + 恢复现场），只是没有持久化能力（进程内存活）。
 */
public record AgentInterrupted(List<PendingToolCall> pendingToolCalls,
                               List<Message> checkpointMessages,
                               Map<String, Object> context) implements AgentResult {
}
