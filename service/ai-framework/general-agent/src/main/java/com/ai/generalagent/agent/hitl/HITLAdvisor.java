package com.ai.generalagent.agent.hitl;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;

/**
 * HITL 核心拦截器（教程同款代码）：在 Advisor 链上审查模型的 tool_calls，
 * 决定哪些放行、哪些拦截为「待人工审批」。
 *
 * <p><b>为什么做成 CallAdvisor 而不是在 Agent 循环里 if-else？</b>
 * 与框架的 ReflectionAdvisor 同一个设计哲学：Advisor 是 ChatClient 调用链上的
 * 可插拔环节，由框架自动回调（控制反转）——审批逻辑与 ReAct 循环彻底解耦，
 * 换一个 Agent 实现（甚至非 ReAct 的普通 ChatClient 调用）也能复用同一套审批。
 *
 * <p><b>拦截决策的三条规则</b>（按顺序短路）：
 * <ol>
 *   <li>不在 interceptToolNames 里 → 放行（进入 nonInterceptTools，立即执行）；</li>
 *   <li>工具名在本次会话已被人工审批过（HITLState）→ 放行；</li>
 *   <li>其余 → 拦截进 pending，等待人工决策。</li>
 * </ol>
 *
 * <p>拦截时并不抛异常，而是把「需要审批」「待审批列表」「可立即执行列表」
 * 三份信息写入 AdvisorContext，由 Agent 主循环（HITLReactAgent#run）识别
 * HITL_REQUIRED 标记后主动返回中断——Advisor 只做判断，流程控制权留给调用方。
 */
@Slf4j
public class HITLAdvisor implements CallAdvisor {

    /** AdvisorContext 标记键：本次响应存在待审批工具 */
    public static final String HITL_REQUIRED = "hitl.required";
    /** AdvisorContext 键：待人工审批的工具调用列表（List&lt;PendingToolCall&gt;） */
    public static final String HITL_PENDING_TOOLS = "hitl.pending.tools";
    /** AdvisorContext 键：跨中断传递的 HITLState 审批状态 */
    public static final String HITL_STATE_KEY = "hitl.state";
    /** AdvisorContext 键：不需要审批、可立即执行的工具调用列表 */
    public static final String HITL_NON_INTERCEPT_TOOLS = "hitl.non.intercept.tools";

    /** 需要人工审批的工具名集合（构造时确定） */
    private final Set<String> interceptToolNames;

    public HITLAdvisor(Set<String> interceptToolNames) {
        this.interceptToolNames = interceptToolNames;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain callAdvisorChain) {
        ChatClientResponse response = callAdvisorChain.nextCall(chatClientRequest);
        if (!response.chatResponse().hasToolCalls()) {
            return response;
        }

        // 从上下文中获取 HITLState，用于判断工具名称是否已被审批
        HITLState hitlState = (HITLState) chatClientRequest.context().get(HITL_STATE_KEY);

        List<PendingToolCall> pending = new ArrayList<>();
        List<AssistantMessage.ToolCall> nonInterceptTools = new ArrayList<>();

        for (AssistantMessage.ToolCall tc : response.chatResponse().getResult().getOutput().getToolCalls()) {
            if (!interceptToolNames.contains(tc.name())) {
                nonInterceptTools.add(tc);
                continue;
            }
            // 如果该工具名称在本次会话中已被人工审批过，则不再拦截，直接放行
            if (hitlState != null && hitlState.isToolNameApproved(tc.name())) {
                nonInterceptTools.add(tc);
                continue;
            }
            pending.add(new PendingToolCall(tc.id(), tc.name(), tc.arguments(), null, "该工具需要用户手动确认"));
        }

        if (pending.isEmpty()) {
            return response;
        }

        response.context().put(HITL_REQUIRED, true);
        response.context().put(HITL_PENDING_TOOLS, pending);
        // 传递非拦截工具，立即执行
        if (!nonInterceptTools.isEmpty()) {
            response.context().put(HITL_NON_INTERCEPT_TOOLS, nonInterceptTools);
        }
        log.info("[HITLAdvisor] 拦截 {} 个待审批工具: {}（放行 {} 个）",
                pending.size(),
                pending.stream().map(PendingToolCall::name).toList(),
                nonInterceptTools.size());
        return response;
    }

    @Override
    public String getName() {
        return "HITLAdvisor";
    }

    @Override
    public int getOrder() {
        return 0;
    }
}
