package com.ai.generalagent.agent;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;

/**
 * 反思机制核心组件：基于 Spring AI 的 {@link CallAdvisor} 实现的「答案质量评估器」。
 *
 * <p><b>职责一句话概括</b>：模型每次生成「无 tool_call 的最终答案」后，本 Advisor
 * 自动介入，判断答案是否充分满足用户原始问题；不达标就生成可执行的改进反馈，
 * 写进响应上下文交给 Agent 的 ReAct 循环决定是否重新规划。
 *
 * <p><b>为什么用 Advisor 而不是写在 ReAct 循环里？</b>
 * Spring AI 的 Advisor 是「模型调用前后插入特殊处理」的责任链机制
 * （Agent 模块与 RAG 模块都用过它的兄弟 Advisor）。反思的挂载点天然就是
 * 「模型调用之后」，与 CallAdvisor 的语义严丝合缝；把评估逻辑放进 Advisor 还有
 * 两个工程红利：
 * <ol>
 *   <li>与 ReAct 循环解耦——SimpleReactAgent 的循环只负责读结论（reflection.required /
 *       reflection.feedback 两个上下文键），评估本身完全独立，换评估策略不动循环；</li>
 *   <li>自动生效——ReflectionAdvisor 注册进 ChatClient 后，循环里<b>每一次</b>模型调用
 *       （工具轮、反思重试轮、强制收尾轮）都会被自动评估，无需在循环里手工埋点。</li>
 * </ol>
 *
 * <p><b>评估链路</b>：
 * <pre>
 * chatClient.call() 返回响应
 *      │  （责任链：ReflectionAdvisor.adviseCall 在模型调用后拿到响应）
 *      ▼
 * 响应带 tool_calls？ ──是──→ 直接放行（工具轮不是最终答案，不评估）
 *      │否
 *      ▼
 * extractQuestion：从请求 prompt 里取用户原始问题
 *      │
 *      ▼
 * reflect()：[评估提示词 + 用户问题 + 当前答案] 喂给 reflectionModel（ChatModel 直调）
 *      │         └─ 要求只输出 JSON {"passed": true|false, "feedback": "..."}
 *      ▼
 * BeanOutputConverter 转成 ReflectionJudgement（结构化判定，免解析脏数据）
 *      │
 *      ├─ passed=true  → 原样放行响应（反思通过）
 *      └─ passed=false → 响应上下文写入 reflection.required=true + reflection.feedback
 *                        （Agent 循环读到后注入反馈、重新规划）
 * </pre>
 *
 * <p><b>为什么评估要用结构化输出？</b>评估结论要被<b>代码</b>消费（分支判断），
 * 必须是确定性的结构化数据而非自由文本；BeanOutputConverter 会把 JSON Schema
 * 自动拼进提示词并反序列化，评估模型即使输出多余的空白/围栏也能稳定解析。
 */
@Slf4j
public class ReflectionAdvisor implements CallAdvisor {

    /**
     * 反思评估提示词：约束评估模型的输出为「只含一个 JSON 对象」的结构化判定。
     *
     * <p>设计要点：
     * <ul>
     *   <li>评估标准可执行（信息完整 / 逻辑清晰 / 结论可靠 / 交付质量），不是空泛的"好不好"；</li>
     *   <li>feedback 限制 100 字以内且必须可执行——反馈要喂回下一轮推理，
     *       又长又空泛的反馈只会稀释上下文、拖慢迭代；</li>
     *   <li>"只输出一个 JSON 对象、禁止额外文本"配合 BeanOutputConverter 的 schema 注入，
     *       保证解析稳定性。</li>
     * </ul>
     */
    private static final String REFLECTION_PROMPT = """
            你是一个严格的智能体反思评估专家。

            请判断【当前回答】是否已经充分、准确地满足【用户问题】。

            评估标准：
            1. 信息是否完整
            2. 逻辑是否清晰
            3. 结论是否可靠、与上下文一致
            4. 表达是否符合最终交付质量

            【你必须且只能输出一个 JSON 对象，格式如下】
            {
              "passed": true | false,
              "feedback": "如果 passed=false，给出明确、可执行的改进建议，但是必须不要过长，控制在100字以内；如果 passed=true，值为 null"
            }

            禁止输出任何额外文本。
            """;

    /**
     * 反思评估专用模型：直接用 Agent 的同一个 ChatModel（与主对话共用模型，
     * 不单独配评估模型）。注意它绕开 ChatClient/Advisor 责任链，用 ChatModel 原生
     * call() 直调——否则评估调用又会穿过本 Advisor，形成「评估自己的评估」死循环。
     */
    private final ChatModel reflectionModel;

    /**
     * 结构化输出转换器：把评估模型的 JSON 文本转成 {@link ReflectionJudgement}。
     * getFormat() 生成 JSON Schema，会拼进评估 prompt 中约束输出格式。
     */
    private final BeanOutputConverter<ReflectionJudgement> outputConverter =
            new BeanOutputConverter<>(ReflectionJudgement.class);

    /**
     * @param reflectionModel 反思评估使用的大模型（与主对话共用一个 ChatModel 即可）
     */
    public ReflectionAdvisor(ChatModel reflectionModel) {
        this.reflectionModel = reflectionModel;
    }

    /**
     * Advisor 主方法：模型调用完成后介入，对「最终答案」做反思评估。
     *
     * <p>调用时机说明：ChatClient 的每一次 call() 都会穿过责任链到本方法
     * （chain.nextCall(request) 里才真正发起模型调用并拿到响应），因此 ReAct 循环的
     * 工具轮、答案轮、反思重试轮、强制收尾轮——全部经过这里，方法内必须做轮次甄别：
     * 带 tool_calls 的轮次直接放行（那是行动意图不是最终答案，没东西可评估）。
     */
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 先放行请求拿到响应：责任链下一环（最终是模型调用本身），
        // 反思逻辑全部发生在「响应回来之后」——这正是 CallAdvisor 的 Post 语义
        ChatClientResponse response = chain.nextCall(request);

        // ===== 甄别一：工具调用轮直接放行 =====
        // 带 tool_calls 的响应是「行动意图」而非最终答案，评估它没有意义；
        // 且此时 content 通常为空，真去评估只会得到"答案为空、不达标"的误判
        if (response.chatResponse() != null && response.chatResponse().hasToolCalls()) {
            return response;
        }

        // ===== 甄别二：空响应防御 =====
        // 响应缺失或无结果时无从评估，原样放行（上层循环自有兜底）
        if (response.chatResponse() == null || response.chatResponse().getResult() == null) {
            return response;
        }

        // ===== 提取评估素材：本轮最终答案 + 用户原始问题 =====
        String answer = response.chatResponse().getResult().getOutput().getText();
        String question = extractQuestion(request.prompt());

        // ===== 反思评估：一次独立的模型调用 =====
        ReflectionJudgement judgement = reflect(question, answer);

        // ===== 评估通过：原样放行（Agent 循环读到无 reflection.required 标记即正常收口） =====
        if (judgement.passed()) {
            log.debug("=======Reflection 反思通过=======");
            return response;
        }

        // ===== 评估不通过：把结论写进响应上下文 =====
        // 不在这里改写答案、也不在这里重试——Advisor 只负责「判定与传递结论」，
        // 是否重新规划、何时停止迭代由 SimpleReactAgent#callInternalWithReflection 决策。
        // mutate().context(k, v)：在原响应上附加上下文键值，不破坏响应本身
        log.info("=======Reflection 反思未通过, 需要agent重新规划生成，feedback: {}=======", judgement.feedback());
        return response.mutate()
                // 反思判定开关：Agent 循环以 Boolean.TRUE.equals(...) 方式读取
                .context("reflection.required", true)
                // 改进反馈：注入下一轮上下文的具体修正意见
                .context("reflection.feedback", judgement.feedback())
                .build();
    }

    /** Advisor 身份标识（日志与链路追踪用） */
    @Override
    public String getName() {
        return "ReflectionAdvisor";
    }

    /**
     * 责任链顺序：50。
     *
     * <p>本 Advisor 不依赖其他 Advisor 的执行顺序（评估只读响应文本），数值取教程
     * 同款 50；Spring AI 的 Advisor 按 order 升序执行，记忆类 Advisor 有默认保留位。
     */
    @Override
    public int getOrder() {
        return 50;
    }

    /**
     * 执行一次反思评估：把「用户问题 + 当前答案 + 输出格式约束」组装成 prompt，
     * 直调 ChatModel 拿结构化判定。
     *
     * <p>为什么用 reflectionModel.call() 而不是 chatClient？
     * ChatClient 责任链上挂着本 Advisor 自己，从 Advisor 内部再走 ChatClient
     * 会造成「评估调用再次触发评估」的自递归；ChatModel 是无责任的裸模型调用，
     * 天然适合做这种旁路调用（与工具类旁路调用 ChatModel 的理由相同）。
     */
    private ReflectionJudgement reflect(String question, String answer) {
        // 评估 prompt 三要素：系统级评估标准 + 用户问题与当前答案 + 输出 JSON Schema。
        // outputConverter.getFormat() 会渲染成 "Your response should be in JSON format..."，
        // 与 REFLECTION_PROMPT 里的格式约定双保险
        Prompt prompt = new Prompt(List.of(
                new SystemMessage(REFLECTION_PROMPT),
                new UserMessage("""
                        ## 用户问题：
                        %s

                        ## 当前回答：
                        %s

                        ## 输出format
                        %s
                        """.formatted(question, answer, outputConverter.getFormat()))
        ));

        // ChatModel 直调（同步、非流式）：评估只需要一个完整的小 JSON，流式无意义
        String raw = reflectionModel.call(prompt).getResult().getOutput().getText();

        // 结构化转换：评估模型偶发输出围栏（```json ...```）或前后空白时，
        // BeanOutputConverter 内置的清洗逻辑会把 JSON 提取出来再反序列化
        return outputConverter.convert(raw);
    }

    /**
     * 从请求 prompt 中提取用户原始问题。
     *
     * <p>请求里的 instructions 包含 ReAct 循环的全部上下文（系统提示词、
     * 工具决策、工具结果……），评估要对照的是「最初那个问题」——即第一条
     * UserMessage 的文本（本模块会把用户问题包裹 &lt;question&gt; 标签放在最前，
     * findFirst 恰好命中；标签本身对评估模型理解问题无干扰，不做剥离）。
     */
    private String extractQuestion(Prompt prompt) {
        return prompt.getInstructions().stream()
                .filter(m -> m instanceof UserMessage)
                .map(m -> ((UserMessage) m).getText())
                .findFirst()
                .orElse("");
    }

    /**
     * 反思评估的结构化判定结果。
     *
     * <p>record + @JsonProperty：字段名与评估 JSON 的 key 一一对应，
     * BeanOutputConverter 借 Jackson 直接反序列化为不可变对象。
     * <ul>
     *   <li>passed：答案是否达标（false 时 Agent 循环进入重新规划分支）；</li>
     *   <li>feedback：不达标时的改进建议（100 字内、可执行）。</li>
     * </ul>
     */
    public record ReflectionJudgement(
            @JsonProperty("passed") boolean passed,
            @JsonProperty("feedback") String feedback) {
    }
}
