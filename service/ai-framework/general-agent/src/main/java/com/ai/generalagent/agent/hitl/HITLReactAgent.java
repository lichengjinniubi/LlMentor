package com.ai.generalagent.agent.hitl;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import com.ai.generalagent.agent.SimpleReactAgent;

/**
 * 支持 Human-in-the-Loop 的手搓 ReactAgent（教程《实战四：手搓 Human in the Loop》
 * 核心代码落地）。
 *
 * <p><b>与 SimpleReactAgent 的关系</b>：ReAct 主循环（call/run 的 while 轮次结构）
 * 与教程实战一同款，但把「工具调用审批」拆成了两个协作组件——
 * <ul>
 *   <li>{@link HITLAdvisor}（CallAdvisor）：拦截模型的 tool_calls，按
 *       「不在拦截名单放行 / 会话内已审批放行 / 其余挂起待审批」三规则分流；</li>
 *   <li>本类的 {@link #run}：识别 HITL_REQUIRED 标记后不执行被拦截工具，
 *       携带消息检查点返回 {@link AgentInterrupted}；</li>
 *   <li>{@link #resume}：携带人工反馈（approve/reject）从中断现场恢复执行。</li>
 * </ul>
 *
 * <p><b>关键前提</b>：ChatClient 必须 internalToolExecutionEnabled(false)——
 * 工具执行控制权交给手写循环，HITL 的「先拦截后执行」才有可能成立。
 *
 * <p>会话内审批语义由 {@link HITLState} 保证：同一工具名一次会话只需审批一次；
 * 消费去重（consumedToolCallIds）保证同一次中断不会被重复处理。
 */
@Slf4j
public class HITLReactAgent {

    /** Agent 名称（观测与日志用） */
    private final String name;
    /** 底层大模型 */
    private final ChatModel chatModel;
    /** 组装好的 ChatClient（默认 Advisor 含 HITLAdvisor，内部工具执行已关闭） */
    private ChatClient chatClient;
    /** 可用工具列表 */
    private final List<ToolCallback> tools;
    /** 最大 ReAct 轮次：达到上限强制收尾（防止拒绝后的重试-中断循环无限进行） */
    private final int maxRounds;
    /** 默认 Advisor 列表（构造期传入，组装进 ChatClient） */
    private final List<Advisor> advisors;

    private HITLReactAgent(String name, ChatModel chatModel, List<Advisor> advisors,
                           List<ToolCallback> tools, int maxRounds) {
        this.name = name;
        this.chatModel = chatModel;
        this.advisors = advisors;
        this.tools = tools;
        this.maxRounds = maxRounds;
        initChatClient();
    }

    /**
     * 组装 ChatClient：注册工具集 + 关闭内部工具自动执行（行动控制权交给手写循环）+
     * 注册默认 Advisor（含 HITLAdvisor）。
     *
     * <p>工具必须双重注册（options.toolCallbacks + defaultToolCallbacks）：
     * 工具 schema 只有挂到请求上才会下发模型——漏挂时模型看不到任何工具，
     * 会把工具调用写成普通文本（伪 ToolCall 字符串），HITL 拦截自然无从谈起。
     */
    private void initChatClient() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(tools)
                .internalToolExecutionEnabled(false)
                .build();
        this.chatClient = ChatClient.builder(chatModel)
                .defaultOptions(options)
                .defaultToolCallbacks(tools)
                .defaultAdvisors(advisors.toArray(new Advisor[0]))
                .build();
    }

    /**
     * 发起一次 HITL Agent 调用：返回 {@link AgentFinished}（完成）或
     * {@link AgentInterrupted}（被拦截，等待人工审批）。
     */
    public AgentResult call(String question) {
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(SimpleReactAgent.REACT_AGENT_SYSTEM_PROMPT));
        messages.add(new UserMessage(question));

        Map<String, Object> context = new ConcurrentHashMap<>();
        context.put(HITLAdvisor.HITL_STATE_KEY, new HITLState());

        return run(messages, context);
    }

    /**
     * ReAct 主循环（教程同款）：while 轮次推进，三种出口——
     * ① 命中 HITL 拦截 → 返回 AgentInterrupted（携带检查点）；② 模型不再发起工具调用
     * → AgentFinished；③ 达 maxRounds → 强制收尾 AgentFinished。
     */
    @SuppressWarnings("unchecked")
    private AgentResult run(List<Message> messages, Map<String, Object> context) {
        int round = 0;
        while (true) {
            round++;
            if (maxRounds > 0 && round > maxRounds) {
                return new AgentFinished(chatClient.prompt()
                        .messages(messages)
                        .advisors(a -> context.forEach(a::param))
                        .call()
                        .content());
            }
            log.info("[{}] ===== HITL-React round {} =====", name, round);

            ChatClientResponse response = chatClient.prompt()
                    .messages(messages)
                    .advisors(a -> context.forEach(a::param))
                    .call()
                    .chatClientResponse();

            // 增加判断HITL_REQUIRED，说明需要人工介入，返回中断元数据
            if (Boolean.TRUE.equals(response.context().get(HITLAdvisor.HITL_REQUIRED))) {
                // 先执行不需要 HITL 的工具调用，避免它们等待人工审批
                List<AssistantMessage.ToolCall> nonInterceptTools =
                        (List<AssistantMessage.ToolCall>) response.context().get(HITLAdvisor.HITL_NON_INTERCEPT_TOOLS);
                if (nonInterceptTools != null && !nonInterceptTools.isEmpty()) {
                    // AssistantMessage 必须包含全部 tool_calls（含被拦截的），
                    // 保证 OpenAI 协议下 assistant(tool_calls) → tool 响应序列完整
                    messages.add(AssistantMessage.builder()
                            .toolCalls(response.chatResponse().getResult().getOutput().getToolCalls())
                            .build());

                    // 执行非拦截工具，把结果加入 messages
                    for (AssistantMessage.ToolCall tc : nonInterceptTools) {
                        ToolCallback tool = findTool(tc.name());
                        String result = tool.call(tc.arguments());
                        log.info("[{}] 立即执行放行工具: {} → {}", name, tc.name(), result);
                        messages.add(ToolResponseMessage.builder().responses(
                                List.of(new ToolResponseMessage.ToolResponse(tc.id(), tc.name(), result))).build());
                    }
                }

                List<PendingToolCall> pending =
                        (List<PendingToolCall>) response.context().get(HITLAdvisor.HITL_PENDING_TOOLS);
                log.info("[{}] ===== HITL 中断：{} 个工具等待人工审批 =====", name, pending.size());
                return new AgentInterrupted(
                        pending,
                        List.copyOf(messages),
                        context
                );
            }

            if (!response.chatResponse().hasToolCalls()) {
                return new AgentFinished(response.chatResponse().getResult().getOutput().getText());
            }

            AssistantMessage assistant = AssistantMessage.builder()
                    .toolCalls(response.chatResponse()
                            .getResult()
                            .getOutput()
                            .getToolCalls()).build();
            messages.add(assistant);

            for (AssistantMessage.ToolCall tc : assistant.getToolCalls()) {
                ToolCallback tool = findTool(tc.name());
                String result = tool.call(tc.arguments());
                log.info("[{}] 执行工具: {}({}) → {}", name, tc.name(), tc.arguments(), result);
                messages.add(ToolResponseMessage.builder().responses(
                        List.of(new ToolResponseMessage.ToolResponse(tc.id(), tc.name(), result))).build());
            }
        }
    }

    /**
     * 从中断现场恢复执行（教程同款）：回填检查点消息与审批状态 →
     * 处理人工反馈（消费去重 + 同名审批放行标记）→ 补全工具响应消息 → 继续主循环。
     */
    @SuppressWarnings("unchecked")
    public AgentResult resume(AgentInterrupted interrupted, List<PendingToolCall> feedbacks) {
        List<Message> messages = new ArrayList<>(interrupted.checkpointMessages());
        Map<String, Object> context = interrupted.context();

        HITLState hitlState = (HITLState) context.get(HITLAdvisor.HITL_STATE_KEY);

        // 检查是否有非拦截工具已执行（通过判断最后一个消息是否是 ToolResponseMessage）
        boolean hasNonInterceptExecuted = !messages.isEmpty() &&
                messages.get(messages.size() - 1) instanceof ToolResponseMessage;

        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        for (PendingToolCall fb : feedbacks) {
            // 过滤已处理的工具调用，避免重复 HITL
            if (hitlState.isConsumed(fb.id())) {
                continue;
            }
            // 标记为已处理
            hitlState.markConsumed(fb.id());

            // 如果用户同意执行，标记该工具名称为已审批，后续同名工具调用自动通过
            if (fb.result() == PendingToolCall.FeedbackResult.APPROVED) {
                hitlState.markToolNameApproved(fb.name());
            }

            toolCalls.add(new AssistantMessage.ToolCall(fb.id(), "function", fb.name(), fb.arguments()));
        }
        // 只有在没有非拦截工具执行的情况下，才需要补全 tool_call 消息
        if (!toolCalls.isEmpty() && !hasNonInterceptExecuted) {
            messages.add(AssistantMessage.builder().toolCalls(toolCalls).build());
        }

        for (PendingToolCall fb : feedbacks) {
            // 将消费过的工具调用结果添加到消息中
            if (hitlState.isConsumed(fb.id())) {
                String result;
                if (fb.result() == PendingToolCall.FeedbackResult.REJECTED) {
                    result = "用户不同意执行此工具，工具名称：" + fb.name() + "，工具描述：" + fb.description();
                } else {
                    // 这边同意和编辑简单处理，实际可以让用户重新编辑arguments
                    ToolCallback tool = findTool(fb.name());
                    result = tool.call(fb.arguments());
                }
                log.info("[{}] 审批结果回填: {}({}) → {}", name, fb.name(), fb.result(), result);
                messages.add(ToolResponseMessage.builder().responses(
                        List.of(new ToolResponseMessage.ToolResponse(fb.id(), fb.name(), result))).build());
            }
        }

        // 继续执行主循环
        return run(messages, context);
    }

    /** 按工具名查找已注册的 ToolCallback */
    private ToolCallback findTool(String toolName) {
        return tools.stream()
                .filter(t -> t.getToolDefinition().name().equals(toolName))
                .findFirst()
                .orElse(null);
    }

    public String getName() {
        return name;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builder：与教程 main 中的装配方式对齐（name/chatModel/advisors/tools） */
    public static class Builder {
        private String name = "HITLReactAgent";
        private ChatModel chatModel;
        private List<Advisor> advisors = new ArrayList<>();
        private List<ToolCallback> tools = new ArrayList<>();
        private int maxRounds = 10;

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        /** 注册默认 Advisor（HITLAdvisor 必须在此列表中，否则拦截不生效） */
        public Builder advisors(List<Advisor> advisors) {
            this.advisors = advisors;
            return this;
        }

        public Builder tools(List<ToolCallback> tools) {
            this.tools = tools;
            return this;
        }

        public Builder maxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
            return this;
        }

        public HITLReactAgent build() {
            if (chatModel == null) {
                throw new IllegalArgumentException("chatModel 不能为空");
            }
            if (tools == null || tools.isEmpty()) {
                throw new IllegalArgumentException("tools 不能为空");
            }
            return new HITLReactAgent(name, chatModel, advisors, tools, maxRounds);
        }
    }
}
