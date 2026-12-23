package com.ai.generalagent.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.tool.ToolCallback;

/**
 * ReflectionAgent：在 SimpleReactAgent 之上叠加「自我评估与修正」能力的智能体外壳。
 *
 * <p><b>设计方式（委托而非继承）</b>：本类本身不处理任何工具调用、ReAct 循环或流式逻辑，
 * 全部委托给内部的 SimpleReactAgent；它只负责三件事：
 * <ol>
 *   <li><b>组装</b>：构建 {@link ReflectionAdvisor} 并追加进 Advisor 列表——
 *       反思评估因此对 ChatClient 的每一次模型调用自动生效；</li>
 *   <li><b>配置</b>：给 SimpleReactAgent 传 maxReflectionRounds，使其走
 *       {@code callInternalWithReflection} 反思增强链路（原有链路一行未动）；</li>
 *   <li><b>入口收敛</b>：对外只暴露 call()，内部统一切到反思链路，
 *       调用方无需感知"反思是 Advisor 实现的还是循环实现的"。</li>
 * </ol>
 *
 * <p><b>完整链路</b>：
 * <pre>
 * ReflectionAgent.call(question)
 *      │ 委托
 *      ▼
 * SimpleReactAgent.callWithReflection(...)        ── ReAct while 循环（反思增强版）
 *      │ 每轮 chatClient.prompt().messages(...).call()
 *      ▼
 * ChatClient 责任链 ─→ ReflectionAdvisor.adviseCall ─→ ChatModel
 *      │                    │ 模型响应返回后：
 *      │                    ├─ 工具轮 → 放行
 *      │                    ├─ 答案轮 → 反思评估（又一次 ChatModel 直调）
 *      │                    │    ├─ passed   → 原样放行 → 循环读到无标记 → 正常收口
 *      │                    │    └─ failed   → 写入 reflection.required/feedback
 *      ▼                                 └→ 循环读到标记 → 注入反馈 → continue 重新推理
 * 最终答案（可能经过 maxReflectionRounds 轮迭代修正）
 * </pre>
 *
 * <p><b>与 SimpleReactAgent 的关系对照</b>：
 * <table border="1">
 *   <tr><th></th><th>SimpleReactAgent（原有）</th><th>ReflectionAgent（本类）</th></tr>
 *   <tr><td>核心循环</td><td>callInternal（无反思）</td><td>委托 → callInternalWithReflection</td></tr>
 *   <tr><td>出口判定</td><td>无 tool_call 即最终答案</td><td>无 tool_call 还要过反思评估</td></tr>
 *   <tr><td>Advisor</td><td>外部可选注入</td><td>自动追加 ReflectionAdvisor</td></tr>
 *   <tr><td>响应代价</td><td>N 轮模型调用</td><td>N 轮 + 每答案轮一次评估调用</td></tr>
 * </table>
 *
 * <p><b>适用场景取舍</b>：反思会显著增加响应时间（每个候选答案多一次评估调用、
 * 不达标时还要重答），适合「质量优先、可异步」的任务（报告生成、代码评审、
 * 深度研究）；交互式对话、流式体验优先的场景直接用 SimpleReactAgent 的流式链路。
 */
public class ReflectionAgent {

    /**
     * 被委托的 ReAct Agent：构建时就已带上了 ReflectionAdvisor 与 maxReflectionRounds，
     * 这里不再持有任何反思相关状态——反思的运行时状态都在每次 call 的局部作用域里
     * （SimpleReactAgent 的 reflectionRound 计数器），Agent 实例本身可安全复用。
     */
    private final SimpleReactAgent delegate;

    /**
     * 私有构造：只能通过 {@link Builder} 构建（与 SimpleReactAgent 同一约定）。
     */
    private ReflectionAgent(SimpleReactAgent delegate) {
        this.delegate = delegate;
    }

    /**
     * 无记忆调用（反思增强）：一次性问答，不绑定会话。
     *
     * @param question 用户问题
     * @return 最终答案（可能经过若干轮反思迭代修正后的版本）
     */
    public String call(String question) {
        return delegate.callWithReflection(question);
    }

    /**
     * 带会话 ID 调用（反思增强）：同一 conversationId 的历史问答会被记忆模块保留。
     *
     * @param conversationId 会话标识（如 "123"，同一 ID 即同一会话）
     * @param question       用户问题
     * @return 最终答案
     */
    public String call(String conversationId, String question) {
        return delegate.callWithReflection(conversationId, question);
    }

    /**
     * Builder 入口：{@code ReflectionAgent.builder().chatModel(...).build()}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder 模式构建 ReflectionAgent（与 SimpleReactAgent.Builder 同款约定）。
     *
     * <p>build() 时发生的三件关键装配：
     * <ol>
     *   <li>new ReflectionAdvisor(chatModel) —— 创建反思评估器（与主对话共用模型）；</li>
     *   <li>finalAdvisors = 用户 Advisor + ReflectionAdvisor —— 反思评估对 ChatClient
     *       责任链上的每次模型调用自动生效，无需手工埋点；</li>
     *   <li>SimpleReactAgent.builder().maxReflectionRounds(n) —— 打开反思增强链路开关
     *       （>0 时走 callInternalWithReflection，原有链路不受影响）。</li>
     * </ol>
     */
    public static class Builder {
        /** 智能体名称（标识与日志用） */
        private String name = "reflection-react-agent";
        /** 大模型（必填）：主对话与反思评估共用 */
        private ChatModel chatModel;
        /** 工具集（必填）：交给 SimpleReactAgent 在 ReAct 循环中调度 */
        private List<ToolCallback> tools = new ArrayList<>();
        /** 用户额外注入的 Advisor（可选）：与 ReflectionAdvisor 一起注册进 ChatClient */
        private List<Advisor> advisors = new ArrayList<>();
        /** 用户业务系统提示词（可选）：拼接在框架提示词之后 */
        private String systemPrompt = "";
        /**
         * 最大反思轮次：默认 1 = 至少评估一次（首次不达标直接强制输出，不重试）；
         * 教程演示场景传 2（首次不达标 → 带反馈重新规划一轮 → 仍不达标 → 强制输出）。
         */
        private int maxReflectionRounds = 1;
        /**
         * ReAct 推理轮次上限：默认 15（与模块 yml 的 general-agent.max-rounds 默认值一致，
         * 反思链路的迭代空间更大，不设上限容易在「反思不达标循环重试」场景下失控）。
         */
        private int maxRounds = 15;
        /** 会话记忆（可选）：不传时默认创建一个 20 条窗口的内存版 ChatMemory */
        private ChatMemory chatMemory;

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        /** 可变参数风格注册工具 */
        public Builder tools(ToolCallback... tools) {
            this.tools = Arrays.asList(tools);
            return this;
        }

        /** 列表风格注册工具 */
        public Builder tools(List<ToolCallback> tools) {
            this.tools = tools;
            return this;
        }

        public Builder advisors(Advisor... advisors) {
            this.advisors.addAll(Arrays.asList(advisors));
            return this;
        }

        public Builder advisors(List<Advisor> advisors) {
            this.advisors.addAll(advisors);
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        /** 最大反思轮次：1=只评估不重试；2=最多带反馈重答一轮；以此类推 */
        public Builder maxReflectionRounds(int rounds) {
            this.maxReflectionRounds = rounds;
            return this;
        }

        /** ReAct 推理轮次上限（含工具轮与反思重答轮的总闸） */
        public Builder maxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
            return this;
        }

        /** 会话记忆：传 null 时 build() 会创建默认的 MessageWindowChatMemory(20) */
        public Builder chatMemory(ChatMemory chatMemory) {
            this.chatMemory = chatMemory;
            return this;
        }

        public ReflectionAgent build() {
            // 必填校验：没有模型无法推理；没有工具则 ReAct 无从「行动」，
            // 反思重规划的核心诉求（重新调工具）也就无从谈起
            if (chatModel == null) {
                throw new IllegalArgumentException("chatModel 不能为空");
            }
            if (tools == null || tools.isEmpty()) {
                throw new IllegalArgumentException("tools 不能为空");
            }

            // ===== 装配一：反思评估器（与主对话共用同一个 ChatModel） =====
            ReflectionAdvisor reflectionAdvisor = new ReflectionAdvisor(chatModel);

            // ===== 装配二：Advisor 列表 = 用户 Advisor + 反思 Advisor =====
            // 反思 Advisor 必须在最后追加：保证用户的 Advisor 先生效（如记忆检索注入），
            // 反思评估拿到的是最终形态的响应
            List<Advisor> finalAdvisors = new ArrayList<>(advisors);
            finalAdvisors.add(reflectionAdvisor);

            // ===== 装配三：默认记忆（未显式传入时） =====
            // 教程原版在此处无条件 new 一个记忆；本实现允许外部注入（如与
            // SimpleReactAgent 共用同一个记忆 Bean，两个 Agent 的会话可互通），
            // 未注入时才退回默认窗口记忆
            ChatMemory memory = chatMemory != null
                    ? chatMemory
                    : MessageWindowChatMemory.builder().maxMessages(20).build();

            // ===== 装配四：构建带反思配置的 SimpleReactAgent 并封装 =====
            SimpleReactAgent reactAgent = SimpleReactAgent.builder()
                    .name(name)
                    .chatModel(chatModel)
                    .tools(tools)
                    .advisors(finalAdvisors)
                    .systemPrompt(systemPrompt)
                    .maxRounds(maxRounds)
                    // ★ 反思开关：>0 时 callWithReflection 走反思增强链路
                    .maxReflectionRounds(maxReflectionRounds)
                    .chatMemory(memory)
                    .build();

            return new ReflectionAgent(reactAgent);
        }
    }
}
