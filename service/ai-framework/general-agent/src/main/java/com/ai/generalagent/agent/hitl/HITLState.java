package com.ai.generalagent.agent.hitl;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HITL 会话内审批状态（教程《实战四：手搓 Human in the Loop》同款代码）。
 *
 * <p>两个维度的去重集合，解决 HITL 的两个经典重复问题：
 * <ul>
 *   <li><b>consumedToolCallIds</b>——按 toolCallId 记录「已处理过审批决策的工具调用」，
 *       防止 resume 时同一中断被重复消费；</li>
 *   <li><b>approvedToolNames</b>——按工具名记录「本次会话内已通过人工审批」，
 *       同名工具后续调用自动放行（一次会话只需审批一次）。</li>
 * </ul>
 *
 * <p>生命周期与一次 HITL 会话（call → 中断 → resume → ...）绑定：
 * 在 call 时创建、放进 AdvisorContext，经 AgentInterrupted.context 携带到 resume。
 */
public class HITLState {

    private final Set<String> consumedToolCallIds = ConcurrentHashMap.newKeySet();
    private final Set<String> approvedToolNames = ConcurrentHashMap.newKeySet();

    public HITLState() {
    }

    /** 判断该次工具调用（按 toolCallId）是否已被处理过审批决策 */
    public boolean isConsumed(String toolCallId) {
        return consumedToolCallIds.contains(toolCallId);
    }

    /** 标记该次工具调用已处理 */
    public void markConsumed(String toolCallId) {
        consumedToolCallIds.add(toolCallId);
    }

    /**
     * 判断该工具名称是否已被人工审批过（一次会话内只需审批一次）
     */
    public boolean isToolNameApproved(String toolName) {
        return approvedToolNames.contains(toolName);
    }

    /**
     * 标记该工具名称已通过人工审批
     */
    public void markToolNameApproved(String toolName) {
        approvedToolNames.add(toolName);
    }
}
