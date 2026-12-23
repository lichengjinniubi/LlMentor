package com.ai.generalagent.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.tool.ToolCallback;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * 手搓版 SimpleReactAgent（非流式 + 流式）：不依赖任何 Agent 框架，
 * 仅基于原生 Spring AI 的 ChatClient + ChatModel + ToolCallback 实现 ReAct 模式。
 *
 * <p>两套实现共享同一套组件与提示词：
 * <ul>
 *   <li>{@link #callInternal}（非流式）：同步 while 循环，一次模型调用拿完整决策；</li>
 *   <li>{@link #streamInternal}（流式）：响应式回调编排，模型输出按 chunk 分片到达，
 *       通过 RoundState 状态机边推送边聚合，递归 scheduleRound 替代 while 循环。</li>
 * </ul>
 *
 * <p><b>为什么要手搓？</b>直接使用 Spring AI Alibaba 的 ReactAgent 时，
 * 「模型如何决策、工具何时执行、结果如何回喂」全部被框架封装成黑盒；
 * 手搓一遍后可以清楚看到 ReAct 循环的每一步，之后再看任何框架实现都只是
 * 「把手搓的 while 循环换成了状态图」而已，理解成本大幅降低。
 *
 * <p><b>ReAct 三阶段与代码的对应关系</b>：
 * <pre>
 * ┌──────────────┬────────────────────────────────────────────────────────────┐
 * │ 阶段          │ 对应代码                                                     │
 * ├──────────────┼────────────────────────────────────────────────────────────┤
 * │ Reasoning     │ chatClient.prompt().messages(messages).call()               │
 * │              │ —— 把完整上下文交给模型，让模型决定「调工具」还是「直接作答」    │
 * │ Act           │ hasToolCalls() 判断后，遍历 ToolCall 并 callback.call(...)   │
 * │              │ —— Agent 显式执行模型指定的工具（行动）                        │
 * │ Observation   │ 工具结果封装为 ToolResponseMessage 写回 messages             │
 * │              │ —— 观察结果作为下一轮推理的输入                                │
 * └──────────────┴────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>核心结论</b>：ReAct 循环本身由一个最简单的 {@code while (true)} 驱动，
 * 不依赖任何框架——ReAct 不是一种模型能力，而是一种由代码驱动的执行模式。
 *
 * <p><b>设计哲学</b>：模型负责思考（决策要不要调工具、调哪个工具），
 * Agent 负责行动（执行工具、管理上下文、控制循环边界）。
 */
@Slf4j
public class SimpleReactAgent {

    /**
     * ReAct 框架级系统提示词。
     *
     * <p>它约束了模型在 ReAct 模式下的输出契约，核心是三条规则：
     * <ol>
     *   <li>需要调工具时：必须且只能通过 OpenAI ToolCall 结构输出（tool_calls 字段），
     *       禁止在 content 文本里出现任何形式的"伪工具调用"（JSON、函数名、标签等）——
     *       因为伪调用框架解析不了，只有规范的 tool_calls 字段才能被程序识别并执行；</li>
     *   <li>工具执行结果：由系统自动作为 ToolResponseMessage 注入上下文，模型只需读取并决策下一步；</li>
     *   <li>不需要调工具时（上下文已有足够信息）：输出纯自然语言最终答案，本轮无 tool_call
     *       即被 Agent 视为任务完成的信号，循环结束。</li>
     * </ol>
     *
     * <p>注意区分两份提示词的职责：
     * <ul>
     *   <li>本提示词 = 框架级约束，定义「怎么调工具、怎么结束」，由 Agent 固化，不随业务变；</li>
     *   <li>用户 systemPrompt = 业务级角色设定（如"你是研究分析助手"），由 Builder 注入。</li>
     * </ul>
     */
    public static final String REACT_AGENT_SYSTEM_PROMPT = """
            ## 角色
            你是一个严格遵循 ReAct 模式的智能 AI 助手，会通过 Reasoning → Act(ToolCall) → Observation 的反复循环来逐步解决任务。

            ## 工具调用规则（极其重要）
            1. 如果需要调用工具：必须使用 OpenAI 官方 ToolCall 结构，并且 **只能通过工具调用字段输出**。
            2. 工具调用时：**禁止在 content 中出现任何形式的工具调用文本**（包括 JSON、标签、函数名、参数、思考、推理或描述）。
            3. 工具调用消息必须是一次性、原子性输出，不得混杂任何解释或内容。
            4. 工具调用前后不得输出任何多余文字、标签、换行、推理轨迹或说明。
            5. 调用工具时：
               - 工具参数必须是有效的 JSON
               - 参数必须简洁，不超过 500 个字符
               - 切勿包含以前的工具结果、原始内容、HTML 或长文本
               - 仅包括工具所需的最小控制参数

            ## 工具执行结果
            系统会自动将工具执行结果作为 ToolResponseMessage 注入上下文，你只需读取并决定下一步动作。
            工具返回的数据是唯一事实来源（source of truth），即使与你的已有知识不符，也必须直接采用，
            不要质疑、不要重试、不要用自身知识覆盖或修正工具结果。

            ## 最终答案规则
            1. 如果上下文已经拥有了完成任务的全部信息，则不要再调用任何工具。
            2. 在这种情况下，你必须输出最终自然语言答案，且 **禁止包含任何工具调用格式**。
            3. 最终答案只允许是自然语言，不能包含 JSON、思考过程、reasoning、ToolCall 或伪代码。

            ## 强制要求（必须遵守）
            1. 工具调用消息必须只通过 ToolCall 字段输出，不允许在 content 字段体现工具调用迹象。
            2. 如果本轮没有工具调用，则视为任务完成，你必须输出最终答案。
            3. 不允许重复调用同一个工具（名称 + 参数完全一致），除非工具调用失败。
            4. 禁止输出会干扰工具系统解析的任何结构（如 <reason>、<ToolCall>、函数 JSON、或模型内部思考）。

            ## 兜底机制
            如果达到最大推理轮次限制，系统会要求你直接给出最终答案。此时：
            1. 尽最大可能利用当前已有信息给出完整回答，即使信息不完全，也要合理推断或总结现有数据。
            2. 如果某些关键信息缺失，可在答案中用合理措辞提示用户，如"根据现有信息判断…"。
            3. 最终输出必须逻辑清晰、结论可靠、表达完整。
            """;

    /**
     * 反思机制补充提示词（仅反思链路注入，拼接在 REACT_AGENT_SYSTEM_PROMPT 之后）。
     *
     * <p><b>为什么需要这份补充提示词？</b>反思机制引入了一个新的流程分支：
     * 「本轮答案被判为不达标 → 注入反馈 → 重新规划」。若不加以约束，模型可能把
     * "反思不通过 / 达到最大反思轮次"错误理解成「任务失败，无可奉告」，
     * 进而拒绝回复或输出空内容——这在本模块实测中真实出现过，所以必须显式要求：
     * 无论反思结果如何，最终一定要给出"尽力而为"的完整回答。
     *
     * <p>与 REACT_AGENT_SYSTEM_PROMPT 的职责边界：前者定义「怎么调工具、怎么收尾」
     * 的框架契约；本提示词只补一条「反思场景下的兜底行为」，两者拼接后共同生效。
     */
    public static final String REFLECTION_SYSTEM_PROMPT = """
            ## 反思机制
            系统在你每次输出最终答案后，会由独立的反思评估器判断回答是否充分满足用户问题。
            如果反思未通过，你会收到一条【Reflection Feedback】反馈消息，此时必须遵循：
            1. 根据反馈重新规划任务，必要时重新调用工具，然后给出改进后的最终答案。
            2. 如果达到最大反思轮次，或反思反馈仍无法完全满足，也必须给出回答：
               尽最大可能利用当前已有信息合理推断或总结；关键信息缺失时，
               用"根据现有信息判断…""可进一步确认…"等措辞向用户说明。
            3. 任何情况下都不得拒绝回复、不得输出空内容、不得只输出道歉或免责声明。
            """;

    /** 智能体名称（仅用于标识与日志，不参与推理） */
    private final String name;

    /** 大模型：只负责「思考」，即决定输出 tool_calls 还是最终答案，不负责执行任何动作 */
    private final ChatModel chatModel;

    /** 工具集：负责「行动」，由 Agent（而非框架）在循环中显式查找并调用 */
    private final List<ToolCallback> tools;

    /** 用户注入的业务系统提示词，与框架级 REACT_AGENT_SYSTEM_PROMPT 拼接生效 */
    private final String systemPrompt;

    /** 功能增强 Advisor 列表（可选，如记忆检索、日志增强等，本模块默认不启用） */
    private final List<Advisor> advisors;

    /**
     * ReAct 循环最大迭代轮次。
     * <p>>0 生效，防止模型陷入"反复调工具不收尾"的死循环；
     * <=0 表示不限轮次（教程演示中传 -1 即此含义，生产环境强烈建议设置上限）。
     */
    private int maxRounds;

    /**
     * 最大反思轮次（反思链路专属，原有 ReAct 链路完全不感知该字段）。
     *
     * <p>语义：每次模型输出「无 tool_call 的最终答案」后，由 {@code ReflectionAdvisor}
     * 评估是否达标；未达标则注入反馈并进入下一轮迭代。本值限制迭代次数，防止
     * 「反思 → 不达标 → 再反思」的死循环。
     * <ul>
     *   <li>0 = 未启用反思（原有 callInternal 链路的行为，不读取该字段）；</li>
     *   <li>1 = 至少评估一次：首次不达标即直接强制输出（不重试）；</li>
     *   <li>n&gt;1 = 最多可带着反馈重新迭代 n-1 次后再强制输出。</li>
     * </ul>
     * 判定采用教程语义 {@code reflectionRound >= maxReflectionRounds}：
     * 第 1 次不达标时 reflectionRound=1，若已达上限直接输出，否则注入反馈 continue。
     */
    private final int maxReflectionRounds;

    /**
     * 记忆模块（可选）：传入 conversationId 时启用，跨请求保留历史对话，
     * 模型因此能"记住"同一会话此前的问答（如用户报过的名字）。
     */
    private final ChatMemory chatMemory;

    /** Spring AI 高层对话客户端：负责把 messages + options 组装成请求发给 ChatModel */
    private ChatClient chatClient;

    /** JSON 序列化工具：把工具执行结果统一序列化为 JSON 字符串后回喂模型 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 私有构造：只能通过 {@link Builder} 构建，避免构造函数参数过多导致可读性差。
     *
     * <p>maxReflectionRounds 为反思链路新增的增量参数：不改变原有 ReAct 行为
     * （0 = 未启用），只在 {@link #callInternalWithReflection} 反思链路中被读取。
     */
    private SimpleReactAgent(String name, ChatModel chatModel, List<ToolCallback> tools,
                             List<Advisor> advisors, String systemPrompt, int maxRounds,
                             int maxReflectionRounds, ChatMemory chatMemory) {
        this.name = name;
        this.chatModel = chatModel;
        this.tools = tools;
        this.advisors = advisors;
        this.systemPrompt = systemPrompt;
        this.maxRounds = maxRounds;
        this.maxReflectionRounds = maxReflectionRounds;
        this.chatMemory = chatMemory;
        // 构造时即初始化 ChatClient（含关闭工具自动执行的关键配置），失败快速暴露
        initChatClient();
    }

    /**
     * 初始化 ChatClient。
     *
     * <p><b>本方法最关键的一行：internalToolExecutionEnabled(false)</b>
     *
     * <p>Spring AI 的 ChatClient 默认开启「内部工具自动执行」：模型输出 ToolCall 后，
     * 框架会自动完成工具匹配、执行、结果注入并继续对话。这种模式适合单轮一次性工具调用，
     * 但对 ReAct 是致命的——因为 ReAct 模式下「调工具」不是模型推理的内部细节，
     * 而是 Agent 明确调度的一步行动。Agent 必须清楚感知：当前是否处于工具阶段、
     * 调了哪些工具、工具执行完是否要进入下一轮推理。若依赖框架自动执行，
     * 这些关键执行边界全部会被框架吞掉，Agent 就失去了对整个流程的掌控。
     *
     * <p>因此这里显式关闭：模型只负责表达「我想调用什么工具」，
     * 工具何时被调用、调用多少次、结果如何回流，全部交由本类 callInternal 的 while 循环显式控制。
     * <b>可以说 internalToolExecutionEnabled(false) 是整个 SimpleReactAgent 成立的前提</b>：
     * 没有它得到的只是一个"会使用工具的 ChatBot"；有了它，Agent 才真正掌握行动控制权。
     */
    private void initChatClient() {
        try {
            // 工具调用选项：注册工具集 + 关闭框架内部自动执行
            ToolCallingChatOptions toolOptions = ToolCallingChatOptions.builder()
                    .toolCallbacks(tools)
                    // ★ 关键配置：关闭 ChatClient 内部的工具自动执行，把行动控制权交给下面的 while 循环
                    .internalToolExecutionEnabled(false)
                    .build();

            ChatClient.Builder builder = ChatClient.builder(chatModel)
                    .defaultOptions(toolOptions)
                    // defaultToolCallbacks 与 options 里的 toolCallbacks 二选一即可，这里双重注册保证
                    // 工具 schema 在任何请求组装路径下都会下发给模型
                    .defaultToolCallbacks(tools);

            // Advisor 非空时才注册，避免注册空列表
            if (advisors != null && !advisors.isEmpty()) {
                builder.defaultAdvisors(advisors);
            }

            this.chatClient = builder.build();
        } catch (Exception e) {
            throw new RuntimeException("ChatClient 初始化失败：" + e.getMessage(), e);
        }
    }

    // ====================================================================
    // 对外入口：三个重载的 call 方法，最终都走 callInternal
    // ====================================================================

    /**
     * 无记忆调用：一次性问答，不绑定会话。
     *
     * @param question 用户问题
     * @return 最终自然语言答案
     */
    public String call(String question) {
        return callInternal(null, question);
    }

    /**
     * 带会话 ID 调用：同一 conversationId 的历史问答会被记忆模块保留，
     * 模型可以基于此前的对话继续推理（跨请求的短期记忆）。
     *
     * @param conversationId 会话标识（如 "123"，同一 ID 即同一会话）
     * @param question       用户问题
     * @return 最终自然语言答案
     */
    public String call(String conversationId, String question) {
        return callInternal(conversationId, question);
    }

    /**
     * ReAct 主流程（非流式）：核心代码只有约 100 行。
     *
     * <p>执行骨架：
     * <pre>
     * 构建上下文 messages（历史记忆 + 系统提示词 + 用户问题）
     *        │
     *        ▼
     * ┌─ while (true) ──────────────────────────────────┐
     * │  ① 轮次检查：超过 maxRounds → 强制收尾输出最终答案 │
     * │  ② Reasoning：messages 交给模型，拿一次决策       │
     * │  ③ 无 tool_call → 视为最终答案，写入记忆后返回    │
     * │  ④ Act：把含 tool_calls 的 AssistantMessage 写回  │
     * │     上下文，显式查找并执行每个工具                │
     * │  ⑤ Observation：工具结果封装为 ToolResponseMessage│
     * │     写回 messages，回到 ②                        │
     * └──────────────────────────────────────────────────┘
     * </pre>
     *
     * @param conversationId 会话 ID，null 表示不启用记忆
     * @param question       用户问题
     * @return 最终自然语言答案
     */
    public String callInternal(String conversationId, String question) {
        // messages = Agent 的状态容器：完整保存历史记忆、系统提示词、用户问题、
        // 模型每轮的工具决策（tool_calls）和工具执行结果，并在循环中不断被扩展。
        // synchronizedList：工具结果回写多线程安全兜底（本流程实际单线程执行）
        List<Message> messages = Collections.synchronizedList(new ArrayList<>());
        // 是否启用记忆：会话 ID 与记忆模块必须同时存在
        boolean useMemory = conversationId != null && chatMemory != null;

        // ===== 构建上下文 ①：加载历史记忆 =====
        if (useMemory) {
            List<Message> history = chatMemory.get(conversationId);
            if (history != null && !history.isEmpty()) {
                messages.addAll(history);
            }
        }

        // ===== 构建上下文 ②：系统提示词（仅新会话注入，防止历史会话重复携带） =====
        // 新会话判定标准：messages 为空说明历史记忆里什么都没有，是首次对话
        if (messages.isEmpty()) {
            // 先注入框架级 ReAct 提示词（定义工具调用契约），再注入用户业务提示词（定义角色）
            messages.add(new SystemMessage(REACT_AGENT_SYSTEM_PROMPT));
            messages.add(new SystemMessage(systemPrompt));
        }

        // ===== 构建上下文 ③：用户问题（用 <question> 标签包裹，帮助模型区分问题边界） =====
        messages.add(new UserMessage("<question>" + question + "</question>"));

        // 用户问题写入记忆（记忆里存原文，不带包裹标签）
        if (useMemory) {
            chatMemory.add(conversationId, new UserMessage(question));
        }

        int round = 0;

        // ================= ReAct 主循环：一切由这个 while (true) 驱动 =================
        while (true) {
            round++;

            // ===== 循环边界保护：达到最大轮次强制收尾 =====
            // maxRounds <= 0 表示不限轮次；超限时不能再依赖模型"自觉"收尾，
            // 必须由 Agent 主动注入指令要求其基于已有信息直接作答
            if (maxRounds > 0 && round > maxRounds) {
                log.warn("=== 达到 maxRounds（{}），强制生成最终答案 ===", maxRounds);
                // 兼容性处理（踩坑点）：OpenAI 规范要求带 tool_calls 的 AssistantMessage
                // 后面必须紧跟对应的 ToolResponseMessage，否则服务端直接拒绝：
                // "An assistant message with 'tool_calls' must be followed by tool messages
                //  responding to each 'tool_call_id'" → 400 错误。
                // 若上一轮模型刚给出 tool_calls 就触发了轮次上限，需要补一个空工具响应再注入收尾指令
                ensureToolCallsClosed(messages);
                messages.add(new UserMessage("""
                        你已达到最大推理轮次限制。
                        请基于当前已有的上下文信息，直接给出最终答案。
                        禁止再调用任何工具。
                        如果信息不完整，请合理总结和说明。
                        """));
                // 带收尾指令再请求一次模型，拿到的即是最终答案
                return chatClient.prompt().messages(messages).call().content();
            }

            // ===== Reasoning：把当前完整上下文交给模型做一次决策 =====
            // 请求目的有二：1) 让模型看到全部已知信息（含此前所有轮的观察结果）；
            //              2) 让模型决策下一步——输出 tool_calls（继续行动）或纯文本（收尾作答）
            ChatClientResponse chatResponse = chatClient
                    .prompt()
                    .messages(messages)
                    .call()
                    .chatClientResponse();

            // 模型本轮输出的文本内容（有 tool_calls 时通常为空）
            String aiText = chatResponse.chatResponse().getResult().getOutput().getText();
            // 循环可观测性日志：打印模型每轮的决策（文本 / 是否携带工具调用 / 工具调用明细），
            // 手搓 ReAct 的价值就在于执行过程完全透明——每一轮"模型在想什么、要做什么"都看得见
            log.info("=== ReAct round {} 模型决策：text=[{}], hasToolCalls={}, toolCalls={}",
                    round, aiText,
                    chatResponse.chatResponse().hasToolCalls(),
                    chatResponse.chatResponse().getResult().getOutput().getToolCalls());
            AssistantMessage.Builder builder = AssistantMessage.builder().content(aiText);

            // ===== 决策分支 A：没有工具调用 → 任务完成，返回最终答案 =====
            // 这是 ReAct 循环唯一的正常出口：模型认为上下文信息已足够，不再需要行动
            if (!chatResponse.chatResponse().hasToolCalls()) {
                // 最终答案写入记忆，供同一会话的后续提问使用（否则模型"记不住"自己说过什么）
                if (useMemory) {
                    chatMemory.add(conversationId, new AssistantMessage(aiText));
                }
                return aiText;
            }

            // ===== 决策分支 B：有工具调用 → 进入 Act 阶段 =====

            // Act 前置步骤：先把含 tool_calls 的 AssistantMessage 追加进上下文。
            // 目的：把模型本轮的「行动意图」记录为上下文的一部分，使后续推理能完整感知
            // 自己已经做过哪些尝试——ToolCall 只是意图不是结果，记录后整个 ReAct 状态才连续可回溯
            messages.add(builder
                    .toolCalls(chatResponse.chatResponse().getResult().getOutput().getToolCalls())
                    .build());

            // ===== Act + Observation：遍历执行所有 ToolCall，并把结果回喂上下文 =====
            // 串行执行逻辑抽取为独立方法，非流式与流式两条主链路共用同一套 Act/Observation 实现
            executeToolCalls(chatResponse.chatResponse().getResult().getOutput().getToolCalls(), messages);
            // 循环回到顶部：带着新的观察结果再次请求模型，进入下一轮推理
        }
    }

    // ====================================================================
    // 反思增强链路（教程《实战二：手搓 ReflectionAgent》的代码落地）
    //
    // 实现方式说明（重要）：本链路没有采用「直接修改上面 callInternal」的教程写法，
    // 而是【完整复制一份 callInternal 改成 callInternalWithReflection】——
    // 两份方法可以并排对照阅读，反思机制改了哪几处一目了然：
    //   ① 上下文构建：多注入一份 REFLECTION_SYSTEM_PROMPT（反思场景兜底约束）；
    //   ② 决策分支 A（无 tool_call → 最终答案）内部，被 ReflectionAdvisor 拆成三岔路：
    //      反思未达标且未达轮次上限 → 注入反馈 + continue（重新推理/调工具）；
    //      反思未达标但已达上限     → 强制输出（不再迭代）；
    //      反思通过 / 未启用        → 原版行为，写记忆并返回。
    //   其余部分（maxRounds 强制收尾、工具执行、错误回喂）与原版逐行一致。
    // 原有 callInternal / streamInternal 一行未动，两条链路互不影响。
    // ====================================================================

    /**
     * 反思链路对外入口（无记忆）：由 {@code ReflectionAgent} 委托调用。
     *
     * @param question 用户问题
     * @return 最终自然语言答案（可能经过若干轮反思迭代修正后的版本）
     */
    public String callWithReflection(String question) {
        return callInternalWithReflection(null, question);
    }

    /**
     * 反思链路对外入口（带会话记忆）：由 {@code ReflectionAgent} 委托调用。
     *
     * @param conversationId 会话 ID，null 表示不启用记忆
     * @param question       用户问题
     * @return 最终自然语言答案
     */
    public String callWithReflection(String conversationId, String question) {
        return callInternalWithReflection(conversationId, question);
    }

    /**
     * ReAct 主流程（非流式 · 反思增强版）：{@link #callInternal} 的完整副本 + 反思机制。
     *
     * <p><b>反思机制如何嵌入 ReAct 循环？</b>关键洞察：反思评估的挂载点在
     * 「模型输出最终答案」的那一刻（决策分支 A），此时答案已经生成但还没返回给用户，
     * 正好插入一次质量检查——不达标就把反馈喂回上下文重新来，达标才放行。
     * 这个挂载点正是通过 Spring AI 的 Advisor 机制（{@code ReflectionAdvisor}）实现的：
     * Advisor 在每次模型调用后自动评估答案，把结论写进响应上下文
     * （reflection.required / reflection.feedback），本方法只负责读取结论并决策。
     *
     * <p>执行骨架（★ 标记处为相对 callInternal 的差异点）：
     * <pre>
     * 构建上下文（★ 多注入一份反思提示词）
     *        │
     *        ▼
     * ┌─ while (true) ──────────────────────────────────────┐
     * │ ① 轮次检查：超过 maxRounds → 强制收尾（与原版一致）  │
     * │ ② Reasoning：messages 交给模型，拿一次决策           │
     * │ ③ 无 tool_call → ★ 反思判定：                        │
     * │      反思Advisor 已在模型调用后评估完本次答案——      │
     * │      ├─ 达标 / 反思未启用 → 写记忆，返回（原版行为）  │
     * │      ├─ 不达标 & 未达反思上限 → ★ 本轮答案 + 反思反馈 │
     * │      │   写回上下文 → continue 重新推理（可再调工具） │
     * │      └─ 不达标 & 已达反思上限 → 强制输出本轮答案      │
     * │ ④ 有 tool_call → Act + Observation（与原版一致）     │
     * └──────────────────────────────────────────────────────┘
     * </pre>
     *
     * <p><b>相对教程原版的两处修正</b>（沿用本项目 Lessons Learned）：
     * <ol>
     *   <li>教程在反思分支里重复写入 UserMessage(question)（用户问题被写记忆两次），
     *       本实现保持"用户问题只在链路开始写一次"；最终答案在所有返回点统一写记忆；</li>
     *   <li>教程注入反馈时没有把「本轮被否决的答案」写回上下文，模型重规划时看不到
     *       自己上一版答案（推理链断裂）；本实现先写回答案再注入反馈，链路完整可回溯。</li>
     * </ol>
     *
     * @param conversationId 会话 ID，null 表示不启用记忆
     * @param question       用户问题
     * @return 最终自然语言答案
     */
    public String callInternalWithReflection(String conversationId, String question) {
        // messages = Agent 的状态容器：与 callInternal 完全同构（历史记忆 + 系统提示词
        // + 用户问题 + 每轮工具决策 + 工具结果 + ★ 反思轮的答案与反馈）
        List<Message> messages = Collections.synchronizedList(new ArrayList<>());
        // 是否启用记忆：会话 ID 与记忆模块必须同时存在
        boolean useMemory = conversationId != null && chatMemory != null;

        // ===== 构建上下文 ①：加载历史记忆（与原版一致） =====
        if (useMemory) {
            List<Message> history = chatMemory.get(conversationId);
            if (history != null && !history.isEmpty()) {
                messages.addAll(history);
            }
        }

        // ===== 构建上下文 ②：系统提示词（仅新会话注入）★ 差异点：多注入反思提示词 =====
        if (messages.isEmpty()) {
            // 原版两份提示词照旧：框架级 ReAct 契约 + 用户业务角色
            messages.add(new SystemMessage(REACT_AGENT_SYSTEM_PROMPT));
            // ★ 反思专属第三份：约束「反思不通过 / 达最大轮次」时也必须尽力作答，
            // 防止模型把"被否决"误解成"任务失败无可奉告"而拒答或输出空内容
            messages.add(new SystemMessage(REFLECTION_SYSTEM_PROMPT));
            messages.add(new SystemMessage(systemPrompt));
        }

        // ===== 构建上下文 ③：用户问题（与原版一致） =====
        messages.add(new UserMessage("<question>" + question + "</question>"));
        // 用户问题写记忆只此一次（教程在反思分支里会重复写，属于其原版 bug）
        if (useMemory) {
            chatMemory.add(conversationId, new UserMessage(question));
        }

        int round = 0;
        // ★ 反思专属状态：反思迭代计数器（与 ReAct 的 round 相互独立计数——
        // round 数的是"模型推理轮"，reflectionRound 数的是"答案被否决重来的次数"）
        int reflectionRound = 0;

        // ================= ReAct 主循环（反思增强版） =================
        while (true) {
            round++;

            // ===== 循环边界保护：达到最大轮次强制收尾（与原版逐行一致） =====
            if (maxRounds > 0 && round > maxRounds) {
                log.warn("=== [Reflection 链路] 达到 maxRounds（{}），强制生成最终答案 ===", maxRounds);
                ensureToolCallsClosed(messages);
                messages.add(new UserMessage("""
                        你已达到最大推理轮次限制。
                        请基于当前已有的上下文信息，直接给出最终答案。
                        禁止再调用任何工具。
                        如果信息不完整，请合理总结和说明。
                        """));
                // 带收尾指令再请求一次模型，拿到的即是最终答案。
                // 注意：这最后一次模型调用同样会经过 ReflectionAdvisor 评估，
                // 若仍不达标会在下方分支 A 走「达上限强制输出」逻辑
                return chatClient.prompt().messages(messages).call().content();
            }

            // ===== Reasoning：把当前完整上下文交给模型做一次决策 =====
            // 这一次 call() 会穿过 Advisor 责任链，其中 ReflectionAdvisor 在
            // 「响应返回后」介入：拿用户问题 + 本轮答案喂给评估模型，
            // 把 {"passed":..,"feedback":..} 的判定写进 chatResponse 的 context
            ChatClientResponse chatResponse = chatClient
                    .prompt()
                    .messages(messages)
                    .call()
                    .chatClientResponse();

            // 模型本轮输出的文本内容（有 tool_calls 时通常为空）
            String aiText = chatResponse.chatResponse().getResult().getOutput().getText();
            // 可观测性日志（加 [Reflection 链路] 标记，与原版日志区分开便于排查）
            log.info("=== [Reflection 链路] ReAct round {}（反思第 {} 轮）模型决策：text=[{}], hasToolCalls={}, toolCalls={}",
                    round, reflectionRound, aiText,
                    chatResponse.chatResponse().hasToolCalls(),
                    chatResponse.chatResponse().getResult().getOutput().getToolCalls());
            AssistantMessage.Builder builder = AssistantMessage.builder().content(aiText);

            // ===== 决策分支 A：没有工具调用 → ★ 反思判定三岔路 =====
            if (!chatResponse.chatResponse().hasToolCalls()) {

                // ★ 反思判定入口：ReflectionAdvisor 把评估结论写在了响应上下文里。
                // reflection.required=true 表示"答案不达标，需要重新规划"；
                // 反思通过（或未启用反思，maxReflectionRounds=0）时上下文无此标记，
                // 直接走下方原版出口。Boolean.TRUE.equals 防御 null（无该 key 的场景）
                if (maxReflectionRounds != 0
                        && Boolean.TRUE.equals(chatResponse.context().get("reflection.required"))) {

                    // ★ 反思迭代计数：每次"不达标"记一次
                    reflectionRound++;
                    String feedback = (String) chatResponse.context().get("reflection.feedback");
                    log.info("===== [Reflection] 反思第 {} 轮未通过，反馈：{} =====", reflectionRound, feedback);

                    // ★ 岔路一：已达反思轮次上限 → 强制输出本轮答案，不再迭代。
                    // （教程语义 reflectionRound >= maxReflectionRounds：maxReflectionRounds=1 时
                    //   首次不达标即直接输出，"至少反思一次"的含义即评估发生但不再重试）
                    if (reflectionRound >= maxReflectionRounds) {
                        log.warn("===== [Reflection] 反思已达最大轮次（{}），直接输出本轮结论 =====", maxReflectionRounds);
                        // 达上限的答案同样是会话历史的一部分，与其他出口统一写记忆
                        if (useMemory) {
                            chatMemory.add(conversationId, new AssistantMessage(aiText));
                        }
                        return aiText;
                    }

                    // ★ 岔路二：未达上限 → 注入反馈，引导模型重新规划（反思机制的核心）。
                    // 修正①（相对教程）：先把「本轮被否决的答案」写回上下文——
                    // 模型重新规划时能看到自己上一版答案长什么样、被否决在哪，
                    // 否则推理链断裂，改进就成了"盲改"
                    messages.add(new AssistantMessage(aiText));
                    // 修正②（相对教程）：反馈以明确的【Reflection Feedback】前缀注入，
                    // 与 REFLECTION_SYSTEM_PROMPT 中"你会收到一条【Reflection Feedback】
                    // 反馈消息"的约定相呼应，模型能准确识别这段文本的角色与指令优先级
                    messages.add(new AssistantMessage("""
                            【Reflection Feedback】%s
                            请你根据以上反思意见重新规划任务，必要时可以重新调用工具，然后再给出最终答案。
                            """.formatted(feedback)));
                    // ★ continue 回到 while 顶部：带着「原问题 + 工具观察 + 被否决答案 + 反思反馈」
                    // 的完整上下文再次推理——这就是反思迭代与 ReAct 循环复用同一套骨架的实现方式
                    continue;
                }

                // ★ 岔路三：反思通过（或反思未启用）→ 原版行为，唯一正常出口
                if (useMemory) {
                    chatMemory.add(conversationId, new AssistantMessage(aiText));
                }
                return aiText;
            }

            // ===== 决策分支 B：有工具调用 → Act 阶段（与原版逐行一致） =====
            messages.add(builder
                    .toolCalls(chatResponse.chatResponse().getResult().getOutput().getToolCalls())
                    .build());

            // ===== Act + Observation：与非流式原链路共用同一套实现 =====
            executeToolCalls(chatResponse.chatResponse().getResult().getOutput().getToolCalls(), messages);
            // 循环回到顶部：带着新的观察结果再次请求模型，进入下一轮推理
        }
    }

    /**
     * Act + Observation 阶段（非流式与流式共用）：串行执行所有 ToolCall 并把结果回喂上下文。
     *
     * <p>设计说明：
     * <ul>
     *   <li>串行而非并发：工具执行通常不是瓶颈（瓶颈在模型生成），
     *       串行代码可读性最高、出错面最小；教程流式版用 boundedElastic 并发执行 + 计数回调，
     *       属于进阶优化，本实现主动放弃（详见 docs/Simple React Agent 流式.md 的差异说明）；</li>
     *   <li>单个工具失败不中断循环：以错误响应回喂，让模型"看到"失败原因并自行决策；</li>
     *   <li>工具结果统一 JSON 序列化：保证模型拿到结构化、可解析的观察结果。</li>
     * </ul>
     *
     * @param toolCalls 模型本轮输出的全部工具调用
     * @param messages 上下文容器，工具结果（ToolResponseMessage）直接写回
     */
    private void executeToolCalls(List<AssistantMessage.ToolCall> toolCalls, List<Message> messages) {
        for (AssistantMessage.ToolCall toolCall : toolCalls) {
            String toolName = toolCall.name();
            String argsJson = toolCall.arguments();

            // 按名字在已注册工具集中查找回调，找不到时以错误响应回喂而非中断，
            // 让模型能"看到"失败原因并改选其他工具（幻觉出不存在的工具时走这里）
            ToolCallback callback = findTool(toolName);
            if (callback == null) {
                addErrorToolResponse(messages, toolCall, "工具未找到：" + toolName);
                continue;
            }

            try {
                // 参数长度保护：防止模型把超长文本塞进参数导致工具执行溢出
                if (argsJson.length() > 2000) {
                    log.info("################# SimpleReactAgent call tool, toolName: {}, argsJson: 过长，超过2000字符 ###############", toolName);
                    addErrorToolResponse(messages, toolCall, "工具参数过长，拒绝执行！");
                    continue;
                }
                log.info("################# SimpleReactAgent call tool, toolName: {}, argsJson: {} ###############", toolName, argsJson);

                // ★ Act：真正执行工具。工具回调只接收 JSON 字符串参数，
                // 返回值统一序列化为 JSON —— 保证模型拿到的是结构化、可解析的观察结果
                Object result = callback.call(argsJson);
                String safeJson = objectMapper.writeValueAsString(result);
                ToolResponseMessage.ToolResponse tr =
                        new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, safeJson);

                // ★ Observation：工具结果封装为 ToolResponseMessage 写回 messages，
                // 作为下一轮推理的观察输入 —— 至此一轮 Reason → Act → Observe 闭环完成
                messages.add(ToolResponseMessage.builder().responses(List.of(tr)).build());
            } catch (Exception ex) {
                // 工具执行异常也走错误响应回喂（不中断循环），让模型感知失败并决定是否重试
                addErrorToolResponse(messages, toolCall, "工具执行失败：" + ex.getMessage());
            }
        }
    }

    // ====================================================================
    // 流式实现：stream / streamInternal
    //
    // 与非流式的本质差异：非流式一次模型调用拿完整决策（text 或 ToolCall 都是完整的），
    // 流式下模型输出被拆成多个 chunk 分片到达（text 分片、tool_calls 的 arguments 也分片），
    // 因此必须引入「轮次状态管理」—— 这是流式 ReAct 的真正难点，
    // 难点不在"怎么把内容一点点吐给用户"，而在"模型意图分片到达时如何正确管理状态"。
    //
    // 核心结构：
    //   streamInternal  入口：构建上下文（与非流式完全一致）+ 创建 Sink 输出桥
    //        │
    //        ▼
    //   scheduleRound   一轮 = 订阅一次模型流（递归调用替代非流式的 while(true)）
    //        │  chunk 到达
    //        ▼
    //   processChunk    模式判定延迟到第一个有效信号（首 chunk 常是空的角色声明，
    //                   实测硅基流动/Qwen 场景首块即判会误判），后续 chunk 按模式处理
    //        │  本轮流结束
    //        ▼
    //   finishRound     最终答案 → 收流；工具模式 → 执行工具 → 递归 scheduleRound
    //        │
    //        ▼
    //   executeToolCalls / forceFinalStream（复用串行工具执行与强制收尾保护）
    // ====================================================================

    /**
     * 流式输出入口：无记忆调用，一次性问答。
     *
     * @param question 用户问题
     * @return 最终答案的 token 级增量流（最终答案轮边生成边推送）
     */
    public Flux<String> stream(String question) {
        return streamInternal(null, question);
    }

    /**
     * 流式输出入口：带会话记忆调用，同一 conversationId 的历史问答会被保留。
     *
     * @param conversationId 会话标识
     * @param question       用户问题
     * @return 最终答案的 token 级增量流
     */
    public Flux<String> stream(String conversationId, String question) {
        return streamInternal(conversationId, question);
    }

    /**
     * ReAct 主流程（流式）。
     *
     * <p>与非流式 callInternal 的对照：
     * <pre>
     * 非流式                          流式
     * ───────────────────────        ─────────────────────────────────
     * while (true) 同步循环     →     递归 scheduleRound（上一轮 complete 触发下一轮）
     * chatClient.call() 阻塞   →     chatClient.stream() 订阅 + 回调
     * 完整 AssistantMessage     →     RoundState 边收边聚合（text/tool_calls 分片）
     * return 最终答案           →     Sinks.Many 桥接，token 实时推送
     * （不可中断）              →     下游取消时 dispose 所有模型订阅，立即中断
     * </pre>
     *
     * @param conversationId 会话 ID，null 表示不启用记忆
     * @param question       用户问题
     * @return token 级增量流，订阅后开始接收最终答案文本
     */
    public Flux<String> streamInternal(String conversationId, String question) {
        // ===== 构建上下文：与非流式 callInternal 完全一致（记忆加载 + 系统提示词 + 用户问题）=====
        List<Message> messages = Collections.synchronizedList(new ArrayList<>());
        boolean useMemory = conversationId != null && chatMemory != null;

        if (useMemory) {
            List<Message> history = chatMemory.get(conversationId);
            if (history != null && !history.isEmpty()) {
                messages.addAll(history);
            }
        }
        if (messages.isEmpty()) {
            messages.add(new SystemMessage(REACT_AGENT_SYSTEM_PROMPT));
            messages.add(new SystemMessage(systemPrompt));
        }
        messages.add(new UserMessage("<question>" + question + "</question>"));
        if (useMemory) {
            chatMemory.add(conversationId, new UserMessage(question));
        }

        // ===== 流式专属：Sink 输出桥 =====
        // 模型流的 token 通过 Sink 转发给下游订阅者，解耦「模型产生速度」与「下游消费速度」；
        // unicast：单订阅者（一次 HTTP 请求一条流），订阅前产生的 token 会被缓冲不会丢失
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();

        // 流式全程共享状态收敛到一个上下文对象（教程原版是 7 个参数在回调链里手递手，
        // 可读性和出错面都大；收敛后每个字段的线程安全职责也更清晰）
        StreamContext ctx = new StreamContext(messages, sink, useMemory, conversationId);

        // 立即调度第一轮（Sink 会缓冲第一订阅前的 token，因此先订阅再返回 Flux 是安全的）
        scheduleRound(ctx);

        // ★ 取消传播（相对教程原版补齐的关键能力）：下游取消（如浏览器断开 SSE 连接）时，
        // 中断所有尚未结束的模型订阅并停止后续轮次 —— 流式相对非流式的核心红利之一，
        // 不补这一步，用户关掉页面后 Agent 仍会在后台把剩余轮次全部跑完，白白烧 token
        return sink.asFlux()
                .doOnCancel(() -> cancelStreaming(ctx));
    }

    /**
     * 调度一轮推理：订阅一次模型流，chunk 到达交给 {@link #processChunk}，
     * 本轮流结束交给 {@link #finishRound}。
     *
     * <p>publishOn(Schedulers.boundedElastic()) 的作用：在模型流式输出与 Agent 处理逻辑之间
     * 加一层线程切换——模型可以持续、快速地把 chunk 推出来，而状态判断、参数拼接、工具执行
     * （可能较慢的阻塞逻辑）交给专门的弹性线程池消费，避免 Agent 的处理过程反压阻塞模型流。
     */
    private void scheduleRound(StreamContext ctx) {
        // 终止保护：下游已取消或已出最终答案时不再调度新轮次
        if (ctx.hasSentFinalResult.get()) {
            return;
        }
        long round = ctx.roundCounter.incrementAndGet();
        RoundState state = new RoundState();
        log.info("=== ReAct stream round {} 开始 ===", round);

        // ══════════════════════════════════════════════════════════════════════
        // 下面的链式调用 = 「ReAct 的一轮」：组装一次模型流式请求 + 注册三类事件回调。
        // Reactor 铁律：整条链只是「声明」，subscribe() 被调用的那一刻才真正发出请求；
        // subscribe() 是异步的，立即返回，不会阻塞当前线程等模型回话。
        // ══════════════════════════════════════════════════════════════════════
        Disposable disposable = chatClient.prompt()
                // ─────── 第 1 段：组装请求 ───────
                // 拿到 PromptBuilder，开始组装一次对话请求（此刻还没发请求）。
                // 设置本轮完整上下文 messages（ReAct 状态容器）：第一轮时是
                // [系统提示词 + 用户问题]，后续轮是 [.. + 前几轮 tool_calls + 工具结果]。
                // ★ 每轮都把「全部历史」重发：模型本身无状态，它"记得"之前发生的一切，
                //   全靠这份 messages 喂回去
                .messages(ctx.messages)
                // ★ 关键切换：从阻塞式切到流式。不写这行是 .call()（等模型生成完一次性
                //   拿完整响应）；写了这行返回 StreamResponseSpec，后续拿到 token 级增量。
                //   同一份 messages，两种交付方式
                .stream()
                // 从 StreamResponseSpec 取出真正的流对象 Flux<ChatResponse>。
                // 每个 ChatResponse = 一个 chunk（模型吐出的一小段增量）：
                // 可能是一小截正文文本，也可能是 tool_calls 的参数分片
                .chatResponse()

                // ─────── 第 2 段：线程切换 ───────
                // 从这里开始，下游所有回调（doOnNext/doOnComplete/doOnError）都切换到
                // boundedElastic 弹性线程池执行，不再占用模型的 IO 线程。
                // 为什么必须？因为 doOnNext 要做状态判断/参数分片合并，doOnComplete 更要
                // 【同步执行工具 + 发起下一轮模型请求】——都是可能耗时的阻塞逻辑；
                // 不切换的话它们会卡住模型的流式输出线程，"边生成边推"的优势就没了
                .publishOn(Schedulers.boundedElastic())

                // ─────── 第 3 段：注册三个回调（此刻还没执行！）───────
                // 【每个 chunk 到达时执行一次】processChunk 做两件事：
                //   a. 模式判定（只在模式未定时做）：见 tool_calls 分片 → 工具轮；
                //      见非空正文 → 最终答案轮
                //   b. 按模式处理：答案轮把 text 实时 emit 给用户（打字机效果）；
                //      工具轮静默累积分片，一个字节都不外推
                .doOnNext(chunk -> processChunk(chunk, ctx, state))
                // 【本轮流正常结束（模型说完了）时执行一次】finishRound 轮次收尾：
                //   - 答案轮 → 写记忆 + 收流，整个请求结束（唯一正常出口）
                //   - 工具轮 → tool_calls 写回上下文 → 执行工具 → 递归 scheduleRound
                //   - 达到 maxRounds → forceFinalStream 强制收尾
                // ★ 它就是非流式 while(true) 里"循环回去"这一步的响应式化身
                .doOnComplete(() -> finishRound(ctx, state))
                // 【模型流出错时执行一次】（网络断、超时、API 报错等）
                .doOnError(err -> {
                    log.error("=== ReAct stream round {} 模型流出错：{} ===", round, err.getMessage(), err);
                    // 出错即终止整个流。hasSentFinalResult 是整个请求共享的「终态开关」
                    // （最终答案已发出 / 已取消 / 已出错三态共用一个位）。
                    // compareAndSet(false, true)：只有当前还是 false 才置 true 并返回 true——
                    // 保证「发终止信号」全局只执行一次。
                    // 为什么必须 CAS？因为可能有两个线程同时想关这条流：
                    //   - 模型流出错 → 这里想发 tryEmitError
                    //   - 用户断开连接 → cancelStreaming 想置位拦截推送
                    // 两个都发信号会导致下游收到"error 后又 complete"的非法序列
                    // （Reactor 抛 IllegalStateException），CAS 让第一个到的赢
                    if (ctx.hasSentFinalResult.compareAndSet(false, true)) {
                        ctx.sink.tryEmitError(err);
                    }
                })
                // ★★★ 总开关：subscribe() 被调用的瞬间，HTTP 请求才真正发给模型，
                // 三个回调才开始生效；它立即返回，返回值是订阅句柄 Disposable
                .subscribe();

        // 登记订阅句柄：用户断开连接时 cancelStreaming 统一 dispose()，
        // 底层 HTTP 连接直接取消、模型侧立即停止生成——取消传播的抓手
        ctx.disposables.add(disposable);
    }

    /**
     * 处理单个流式 chunk：在输出尚未完整到达时，判断模型这一轮想干什么。
     *
     * <p><b>模式判定采用「延迟到第一个有效信号」而非「首块即判」</b>——这是实测踩坑后的修正：
     * 硅基流动 / Qwen 系模型的流式响应中，<b>第一个 chunk 往往只是 content='' 的角色声明</b>
     * （不带任何文本也不带 tool_calls），真正的意图从第二个 chunk 才开始表达；
     * 若照搬"首块定模式"（教程原版写法），会被这个空 chunk 骗成 FINAL_ANSWER 模式，
     * 把随后到达的 tool_calls 全部丢弃。
     *
     * <p>判定规则（模式一旦确定不再更改）：
     * <ul>
     *   <li>某个 chunk 携带 ToolCall 分片 → 工具调用模式（后续 chunk 只做参数补全与收集）；</li>
     *   <li>某个 chunk 携带非空文本 → 最终答案模式（文本实时推送给用户）；</li>
     *   <li>文本与工具分片皆空的 chunk（角色声明等）→ 跳过，不判模式不推送。</li>
     * </ul>
     *
     * <p>已知局限（启发式而非协议保证）：带 think 的推理模型（如 deepseek）会把文本
     * 发在 tool_call 之前，此判定会被"文本信号"抢先触发；Qwen 输出工具调用时会把
     * 尾部残片（如 "}\n"、"&lt;/tool_call&gt;"）漏进 content，工具模式下这些噪声
     * 会被收进 textBuffer 而不对外推送，无碍主流程。
     */
    private void processChunk(ChatResponse chunk, StreamContext ctx, RoundState state) {
        if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
            return;
        }
        String text = chunk.getResult().getOutput().getText();
        List<AssistantMessage.ToolCall> fragments = chunk.getResult().getOutput().getToolCalls();
        // chunk 级调试日志：排查流式问题（模式误判 / 分片丢失）时把日志级别调到 DEBUG 即可看到每个 chunk 的原始内容
        log.debug("=== stream chunk: text=[{}], toolCallFragments={} ===", text, fragments);

        // ===== 模式未定：等待第一个有效信号 =====
        if (state.mode == RoundMode.UNKNOWN) {
            if (fragments != null && !fragments.isEmpty()) {
                // 携带 ToolCall 分片 → 工具调用模式：后续 chunk 只做参数补全与收集
                state.mode = RoundMode.TOOL_CALL;
                collectToolCallFragments(state, fragments);
                log.info("=== chunk 判定：TOOL_CALL 模式 ===");
                return;
            }
            if (text != null && !text.isEmpty()) {
                // 非空文本 → 最终答案模式：文本实时推送
                state.mode = RoundMode.FINAL_ANSWER;
                log.info("=== chunk 判定：FINAL_ANSWER 模式 ===");
                emit(ctx, text);
                return;
            }
            // 文本与工具分片皆空（角色声明 chunk）：跳过，不判模式
            return;
        }

        // ===== 模式已定：按既定模式二选一处理 =====
        switch (state.mode) {
            case FINAL_ANSWER -> emit(ctx, text);
            case TOOL_CALL -> {
                // 工具模式下模型理论上不输出正文文本；实际观测到 Qwen 会把工具调用的
                // 尾部残片漏进 content，同样累积进 textBuffer（最终作为 AssistantMessage
                // 的 content 写回上下文，不对外推送），保证上下文完整可回溯
                if (text != null) {
                    state.textBuffer.append(text);
                }
                collectToolCallFragments(state, fragments);
            }
            default -> { }
        }
    }

    /**
     * 收集 ToolCall 分片：OpenAI 流式协议下 tool_calls 是分段到达的——
     * 首个分片携带 id/name（arguments 为空），后续分片只续接 arguments 片段。
     *
     * <p>本方法对两种到达形态都做了兼容（防御式合并）：
     * <ul>
     *   <li>增量式（原始 delta 分片）：id/name 为空的续接片段 → arguments 拼接到最后一个 ToolCall；</li>
     *   <li>快照式（框架已聚合）：同 id 的更完整片段 → 直接覆盖上一个。
     *       若不合并，残缺的 argsJson（如只收到半截 JSON）拿去执行工具必然失败。</li>
     * </ul>
     */
    private void collectToolCallFragments(RoundState state, List<AssistantMessage.ToolCall> fragments) {
        if (fragments == null || fragments.isEmpty()) {
            return;
        }
        for (AssistantMessage.ToolCall fragment : fragments) {
            if (state.toolCalls.isEmpty()) {
                state.toolCalls.add(fragment);
                continue;
            }
            AssistantMessage.ToolCall last = state.toolCalls.get(state.toolCalls.size() - 1);
            boolean sameId = fragment.id() != null && fragment.id().equals(last.id());
            boolean isArgsContinuation = (fragment.id() == null || fragment.id().isBlank())
                    && (fragment.name() == null || fragment.name().isBlank());

            if (sameId) {
                // 快照式：同 id 的片段是更完整的累积结果，直接覆盖
                state.toolCalls.set(state.toolCalls.size() - 1, fragment);
            } else if (isArgsContinuation) {
                // 增量式：id/name 均为空，纯 arguments 续接片段，拼到最后一个 ToolCall
                String fragArgs = fragment.arguments() == null ? "" : fragment.arguments();
                String lastArgs = last.arguments() == null ? "" : last.arguments();
                state.toolCalls.set(state.toolCalls.size() - 1, new AssistantMessage.ToolCall(
                        last.id(), last.type(), last.name(), lastArgs + fragArgs));
            } else {
                // 新工具（并行多工具调用时，各工具的首个分片都带 id/name，依次开新条目）
                state.toolCalls.add(fragment);
            }
        }
    }

    /**
     * 一轮流式输出结束后的收尾判断：相当于非流式 while 循环体末尾的「回到顶部 or 返回」。
     *
     * <ul>
     *   <li>最终答案模式：模型已给出完整结论，收流终止（唯一正常出口）；</li>
     *   <li>工具模式：把收集到的 ToolCall 与文本封装成 AssistantMessage 写回上下文
     *       （保证推理链可回溯），执行工具后递归调度下一轮；</li>
     *   <li>达到 maxRounds：走强制收尾（含 ensureToolCallsClosed 的 400 兼容保护）。</li>
     * </ul>
     */
    private void finishRound(StreamContext ctx, RoundState state) {
        // 终止保护：下游取消或已出最终答案后，迟到的 complete 回调直接忽略
        if (ctx.hasSentFinalResult.get()) {
            return;
        }
        log.info("=== ReAct stream round {} 结束：mode={}, toolCalls={} ===",
                ctx.roundCounter.get(), state.mode, state.toolCalls);

        // ===== 最终答案模式（含 UNKNOWN：空流兜底）→ 正常出口 =====
        if (state.mode != RoundMode.TOOL_CALL) {
            if (ctx.hasSentFinalResult.compareAndSet(false, true)) {
                // 最终答案写入记忆：从 finalAnswerBuffer 取聚合全文（而非某个 chunk），
                // 供同一会话的后续提问使用；与非流式版一样，不写记忆模型就"记不住"自己说过什么
                if (ctx.useMemory) {
                    chatMemory.add(ctx.conversationId, new AssistantMessage(ctx.finalAnswerBuffer.toString()));
                }
                ctx.sink.tryEmitComplete();
            }
            return;
        }

        // ===== 工具模式：把本轮「行动意图」写回上下文（与非流式一致）=====
        ctx.messages.add(AssistantMessage.builder()
                .content(state.textBuffer.toString())
                .toolCalls(state.toolCalls)
                .build());

        // ===== Act + Observation：串行执行所有工具（与非流式共用同一实现）=====
        executeToolCalls(state.toolCalls, ctx.messages);

        // ===== 轮次边界：达到 maxRounds 强制收尾 =====
        // 语义与非流式对齐：第 maxRounds 轮的工具已完整执行，之后的模型调用换成强制收尾指令
        // （教程原版在此检查 >= maxRounds 但不执行本轮工具，实际只允许 maxRounds-1 个完整工具轮，与本模块非流式语义不一致）
        if (maxRounds > 0 && ctx.roundCounter.get() >= maxRounds) {
            log.warn("=== 流式达到 maxRounds（{}），强制生成最终答案 ===", maxRounds);
            forceFinalStream(ctx);
            return;
        }

        // 带着新的观察结果递归进入下一轮（= 非流式 while 循环的响应式翻译）
        scheduleRound(ctx);
    }

    /**
     * 强制收尾（流式版）：达到 maxRounds 后注入收尾指令，让模型基于已有信息直接作答。
     *
     * <p>与非流式一样必须先调用 ensureToolCallsClosed：OpenAI 规范要求带 tool_calls 的
     * AssistantMessage 后面必须紧跟对应的 ToolResponseMessage，否则 400 错误。
     * 教程原版此处没有写记忆，本实现补齐（强制收尾的答案同样是会话历史的一部分）。
     */
    private void forceFinalStream(StreamContext ctx) {
        // 400 兼容保护：给最后一条带 tool_calls 的 AssistantMessage 补空响应
        ensureToolCallsClosed(ctx.messages);
        ctx.messages.add(new UserMessage("""
                你已达到最大推理轮次限制。
                请基于当前已有的上下文信息，直接给出最终答案。
                禁止再调用任何工具。
                如果信息不完整，请合理总结和说明。
                """));

        chatClient.prompt()
                .messages(ctx.messages)
                .stream()
                .chatResponse()
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(chunk -> {
                    if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                        return;
                    }
                    // 收尾轮的输出全部视为最终答案，边生成边推送
                    emit(ctx, chunk.getResult().getOutput().getText());
                })
                .doOnComplete(() -> {
                    if (ctx.hasSentFinalResult.compareAndSet(false, true)) {
                        if (ctx.useMemory) {
                            chatMemory.add(ctx.conversationId, new AssistantMessage(ctx.finalAnswerBuffer.toString()));
                        }
                        ctx.sink.tryEmitComplete();
                    }
                })
                .doOnError(err -> {
                    log.error("=== 强制收尾流式输出出错：{} ===", err.getMessage(), err);
                    if (ctx.hasSentFinalResult.compareAndSet(false, true)) {
                        ctx.sink.tryEmitError(err);
                    }
                })
                .subscribe();
        // 注：收尾轮的订阅句柄同样可登记进 disposables 让取消传播生效，
        // 但收尾已是最后一轮且 emit 内部有 hasSentFinalResult 检查，这里从简不登记
    }

    /**
     * 下游取消处理：中断所有未结束的模型订阅并停止后续轮次。
     *
     * <p>相对教程原版补齐的关键能力——原版只置 hasSentFinalResult 标记位，
     * 当前正在生成的模型流不会被取消，会完整跑完白白烧 token。
     * dispose 会取消底层 WebClient 请求，模型侧立即停止生成。
     */
    private void cancelStreaming(StreamContext ctx) {
        ctx.hasSentFinalResult.set(true);
        for (Disposable disposable : ctx.disposables) {
            disposable.dispose();
        }
        ctx.disposables.clear();
        log.warn("=== 下游已取消（客户端断开），模型流已中断，停止后续轮次 ===");
    }

    /**
     * 统一的对外推送出口：把一段最终答案文本同时写入聚合缓冲与 Sink。
     *
     * <p>聚合缓冲（finalAnswerBuffer）的用途：流结束时作为完整答案写入 ChatMemory——
     * 记忆里必须存全文而不是某个 token 分片。空文本直接跳过：
     * 流式响应中存在 content='' 的角色声明 chunk，推出去只会产生空 SSE 事件。
     */
    private void emit(StreamContext ctx, String text) {
        if (text == null || text.isEmpty() || ctx.hasSentFinalResult.get()) {
            return;
        }
        ctx.finalAnswerBuffer.append(text);
        ctx.sink.tryEmitNext(text);
    }

    /**
     * 流式全程共享的上下文：把跨回调传递的可变状态收敛到一个对象。
     *
     * <p>非流式版这些状态都是 while 块里的局部变量（天然线程安全），
     * 流式版被拆散到多个回调与线程中，必须显式管理：
     * <ul>
     *   <li>roundCounter / hasSentFinalResult：原子类型，轮次计数与终态判定跨线程可见；</li>
     *   <li>finalAnswerBuffer：StringBuffer（线程安全），多轮回调路径都可能写入；</li>
     *   <li>disposables：每轮模型订阅的句柄，CopyOnWriteArrayList 支持并发登记与统一 dispose。</li>
     * </ul>
     */
    private static class StreamContext {
        /** 上下文消息容器（与非流式同一个角色：Agent 的状态容器） */
        final List<Message> messages;
        /** 输出桥：token 通过它推送给下游订阅者 */
        final Sinks.Many<String> sink;
        /** 当前轮次（每调度一轮 +1） */
        final AtomicLong roundCounter = new AtomicLong(0);
        /** 终止标记：已发送最终结果 / 已取消 / 已出错，三态共用一个位 */
        final AtomicBoolean hasSentFinalResult = new AtomicBoolean(false);
        /** 最终答案聚合缓冲：流结束时写入 ChatMemory 的完整答案 */
        final StringBuffer finalAnswerBuffer = new StringBuffer();
        /** 是否启用记忆 */
        final boolean useMemory;
        /** 会话 ID（useMemory=false 时为 null） */
        final String conversationId;
        /** 每轮模型订阅的句柄，取消时统一 dispose */
        final List<Disposable> disposables = new CopyOnWriteArrayList<>();

        StreamContext(List<Message> messages, Sinks.Many<String> sink, boolean useMemory, String conversationId) {
            this.messages = messages;
            this.sink = sink;
            this.useMemory = useMemory;
            this.conversationId = conversationId;
        }
    }

    /**
     * 单轮执行状态：流式实现最关键的概念（类似官方 ReactAgent 的 OverAllState，但粒度是单轮）。
     *
     * <p>只记录三件事：
     * <ol>
     *   <li>本轮是「最终答案模式」还是「工具调用模式」（由第一个有效信号 chunk 判定，
     *       空的角色声明 chunk 不触发判定）；</li>
     *   <li>已累积的文本（工具模式下，含 Qwen 泄漏进 content 的工具调用残片）；</li>
     *   <li>已累积的 ToolCall 信息（工具模式下分片合并后的完整调用列表）。</li>
     * </ol>
     */
    private static class RoundState {
        /** 当前轮次的运行模式 */
        RoundMode mode = RoundMode.UNKNOWN;
        /** 工具模式下累积的文本（含 Qwen 泄漏进 content 的工具调用残片，无碍主流程） */
        final StringBuilder textBuffer = new StringBuilder();
        /** 工具模式下累积的完整 ToolCall 列表（分片已合并） */
        final List<AssistantMessage.ToolCall> toolCalls = Collections.synchronizedList(new ArrayList<>());
    }

    /**
     * 轮次运行模式：未知、最终答案、工具调用。
     */
    private enum RoundMode {
        UNKNOWN, FINAL_ANSWER, TOOL_CALL
    }

    /**
     * 工具调用收尾保护：给最后一条带 tool_calls 的 AssistantMessage 补空响应。
     *
     * <p>使用场景：达到 maxRounds 强制收尾时，若上一轮模型刚好输出了 tool_calls
     * 而工具尚未执行（或不需要执行），直接追加收尾指令会违反 OpenAI 消息规范——
     * 每个 tool_call_id 都必须有对应的 tool 响应消息，否则服务端返回 400：
     * <pre>
     * NonTransientAiException: 400 - {"error":{"message":
     *   "An assistant message with 'tool_calls' must be followed by tool messages
     *    responding to each 'tool_call_id'. ..."}}
     * </pre>
     * 处理方式：为每个未响应的 tool_call 拼接一个空字符串结果的 ToolResponse。
     */
    private void ensureToolCallsClosed(List<Message> messages) {
        if (messages.isEmpty()) {
            return;
        }

        Message last = messages.get(messages.size() - 1);

        // 最后一条不是 AssistantMessage（如已是收尾 UserMessage）则无需处理
        if (!(last instanceof AssistantMessage assistantMsg)) {
            return;
        }

        List<AssistantMessage.ToolCall> toolCalls = assistantMsg.getToolCalls();
        if (toolCalls == null || toolCalls.isEmpty()) {
            return;
        }

        // 为每个悬空的 tool_call 补一个空结果响应，满足「每个 tool_call_id 必须有响应」的规范
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        for (AssistantMessage.ToolCall tc : toolCalls) {
            responses.add(new ToolResponseMessage.ToolResponse(tc.id(), tc.name(), ""));
        }

        messages.add(
                ToolResponseMessage.builder()
                        .responses(responses)
                        .build()
        );
    }

    /**
     * 工具调用失败时的错误响应回喂。
     *
     * <p>失败信息不走日志悄悄吞掉，而是同样封装为 ToolResponseMessage 注入上下文——
     * 模型必须"看得到"失败原因（工具不存在 / 参数过长 / 执行异常），
     * 才能在下一轮推理中做出合理决策（换工具、改参数或放弃工具直接作答）。
     */
    private void addErrorToolResponse(List<Message> messages, AssistantMessage.ToolCall toolCall, String errorText) {
        ToolResponseMessage.ToolResponse errorResponse =
                new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), errorText);
        messages.add(ToolResponseMessage.builder().responses(List.of(errorResponse)).build());
    }

    /**
     * 按工具名在注册的工具集中查找回调。
     *
     * @return 对应的 ToolCallback；找不到返回 null（模型幻觉出不存在的工具名时触发）
     */
    private ToolCallback findTool(String toolName) {
        if (tools == null) {
            return null;
        }
        return tools.stream()
                .filter(tool -> Objects.equals(tool.getToolDefinition().name(), toolName))
                .findFirst()
                .orElse(null);
    }

    /**
     * Builder 入口：{@code SimpleReactAgent.builder().chatModel(...).build()}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder 模式构建 SimpleReactAgent。
     *
     * <p>用 Builder 而不是多参构造函数的原因：
     * 1) 参数已达 7 个，位置参数可读性差；2) 可选参数（advisors、chatMemory、maxRounds）
     * 可以带默认值省略不传；3) 后续扩展能力（如反思轮次）只需加一个 Builder 方法，不影响主流程。
     */
    public static class Builder {
        private String name;
        private ChatModel chatModel;
        private List<ToolCallback> tools;
        private String systemPrompt = "";
        private int maxRounds;
        /** 反思轮次上限：0=未启用（默认），仅 ReflectionAgent 委托链路会显式设置 */
        private int maxReflectionRounds;
        private List<Advisor> advisors;
        private ChatMemory chatMemory;

        public Builder chatMemory(ChatMemory chatMemory) {
            this.chatMemory = chatMemory;
            return this;
        }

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

        public Builder advisors(List<Advisor> advisors) {
            this.advisors = advisors;
            return this;
        }

        public Builder advisors(Advisor... advisors) {
            this.advisors = Arrays.asList(advisors);
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder maxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
            return this;
        }

        /**
         * 反思链路专属配置：最大反思轮次。
         *
         * <p>0（默认）= 未启用反思，只走原有 callInternal 链路；
         * &gt;0 时 {@code ReflectionAgent} 会委托进入 {@code callInternalWithReflection}。
         *
         * @param maxReflectionRounds 最大反思轮次
         */
        public Builder maxReflectionRounds(int maxReflectionRounds) {
            this.maxReflectionRounds = maxReflectionRounds;
            return this;
        }

        public SimpleReactAgent build() {
            // 唯一必填项：没有模型就无法推理（工具允许为空，纯问答场景）
            if (chatModel == null) {
                throw new IllegalArgumentException("chatModel 不能为空！");
            }
            return new SimpleReactAgent(name, chatModel, tools, advisors, systemPrompt,
                    maxRounds, maxReflectionRounds, chatMemory);
        }
    }

}
