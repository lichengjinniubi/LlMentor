package com.ai.generalagent.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

import com.ai.generalagent.tools.registry.ToolQuery;
import com.ai.generalagent.tools.registry.ToolResolver;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

/**
 * 手搓版 PlanExecuteAgent：不依赖任何 Agent 框架，基于原生 Spring AI 实现
 * 「Plan & Execute」架构 —— 与 ReAct「边想边做」相对，它是「先想清楚，再做」。
 *
 * <p><b>架构定位（对应教程《实战三：手搓 PlanExecuteAgent》）</b>：
 * Plan & Execute 将智能体决策显式拆分为两个阶段——
 * <ul>
 *   <li><b>Plan（规划）</b>：模型不执行任何动作，只负责判断是否需要工具、
 *       拆解任务、明确每步调用什么工具、定义步骤依赖关系，输出结构化执行计划；</li>
 *   <li><b>Execute（执行）</b>：系统按计划串行/并行调用工具，收集结果并回写状态。</li>
 * </ul>
 *
 * <p><b>与 SimpleReactAgent / ReflectionAgent 的本质区别</b>：前两者是「一步一决策」
 * （模型→判断要不要用工具→执行→观察→再判断），适合短链路即时决策；PlanExecuteAgent
 * 的核心不是某一次模型调用，而是<b>围绕一个全局状态持续进行的多轮迭代与收敛过程</b>，
 * 适合目标复杂、步骤可并行/串行、最终产出是完整分析报告的任务。
 *
 * <p><b>六阶段流水线（全部围绕全局状态 {@link OverAllState} 展开）</b>：
 * <pre>
 * ┌──────────┬──────────────────────────────────────────────────────────────┐
 * │ 阶段      │ 职责                                                         │
 * ├──────────┼──────────────────────────────────────────────────────────────┤
 * │ 规划      │ generatePlan：基于当前状态生成结构化工具执行计划             │
 * │          │ （order 相同可并行、不同则串行；已可作答则返回 id=null）      │
 * │ 执行      │ executePlan：按 order 分组，同组并行（信号量限流）、          │
 * │          │ 跨组串行；每个任务复用 SimpleReactAgent 执行并叠加重试        │
 * │ 批判      │ critique：基于完整上下文判断用户目标是否真正满足，            │
 * │          │ 未通过则给出可执行的改进反馈写回状态                          │
 * │ 压缩      │ compressIfNeeded：上下文超阈值时做「状态裁剪」式压缩，       │
 * │          │ 保留事实、裁掉冗余，为下轮迭代腾出稳定的工作记忆              │
 * │ 迭代      │ callInternal 的 while 循环：规划→执行→批判→（压缩）反复收敛   │
 * │ 总结      │ summarize：基于已收敛的完整执行上下文生成面向用户的最终回答   │
 * └──────────┴──────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>为什么先建全局状态而不是先编排执行逻辑？</b>Plan & Execute 天生是
 * 多轮、非线性的执行过程。若只靠 message 列表堆叠，很容易出现上下文漂移、
 * 关键信息丢失、执行结果被后续推理无意覆盖。把「用户目标」「执行计划」
 * 「工具调用结果」「批判结论」统一收敛进结构化状态，才能在多轮迭代中
 * 保证上下文的稳定与一致，也为批判判断、上下文压缩和最终总结提供事实基础。
 *
 * <p><b>自我修正能力的来源</b>：批判环节让 Agent 基于事实状态自我校验与
 * 自我修复——某轮规划丢任务、工具执行失败，都会被下一轮基于批判反馈的
 * 重新规划补上，而不是依赖预设流程或固定轮次结束任务。
 */
@Slf4j
public class PlanExecuteAgent {

    /** 大模型：规划、批判、压缩、总结四类「纯思考」调用共用 */
    private final ChatModel chatModel;

    /**
     * 工具解析器（生产化改造）：不再持有固定的工具数组，每次请求按
     * {@link ToolQuery}（场景 + 角色）从工具注册中心动态解析本次可见的工具子集。
     * 教程写法 {@code .tools(new WeatherService(), new SearchService())} 是
     * 「编译期决定」，本改造把工具的选用下沉为「每请求的运行时过滤」。
     */
    private final ToolResolver toolResolver;

    /** 默认工具查询：未显式传入 ToolQuery 的 call 重载使用（如教程 main 方法路径） */
    private final ToolQuery defaultToolQuery;

    /** 最大迭代轮次：达到上限强制收口，防止「规划→执行→批判」无限循环 */
    private final int maxRounds;

    /** 单个工具任务的最大重试次数（执行阶段叠加重试机制） */
    private final int maxToolRetries;

    /** 会话记忆（可选）：传入 conversationId 时启用，跨请求保留历史对话 */
    private final ChatMemory chatMemory;

    /** 上下文压缩触发阈值（字符数）：超过则先压缩再进入下一轮迭代 */
    private final int contextCharLimit;

    /**
     * 工具并发限流信号量：限制同时执行的工具任务数量，防止工具调用失控。
     * <p>教程正文说明了该机制（「执行阶段引入了 toolSemaphore 机制，用于限制
     * 并发工具调用的数量」）但未给出初始化代码，本实现按工具数量发放许可。
     */
    private final Semaphore toolSemaphore;

    /**
     * 私有构造：只能通过 {@link Builder} 构建（与 SimpleReactAgent 同一约定）。
     */
    private PlanExecuteAgent(ChatModel chatModel, ToolResolver toolResolver,
                             ToolQuery defaultToolQuery,
                             int maxRounds, int maxToolRetries,
                             ChatMemory chatMemory, int contextCharLimit) {
        this.chatModel = chatModel;
        this.toolResolver = toolResolver;
        this.defaultToolQuery = defaultToolQuery;
        this.maxRounds = maxRounds;
        this.maxToolRetries = maxToolRetries;
        this.chatMemory = chatMemory;
        this.contextCharLimit = contextCharLimit;
        // 用默认查询预解析一次来定信号量许可数：静态 tools 路径=工具数（与教程一致），
        // 注册中心路径=默认场景可见的工具数；运行期实际解析结果变化不影响已定许可数（上限语义）
        this.toolSemaphore = new Semaphore(
                Math.max(1, toolResolver.resolve(defaultToolQuery).size()));
    }

    /**
     * 无记忆调用：一次性问答，不绑定会话。
     *
     * @param question 用户问题
     * @return 最终答案（基于多轮迭代收敛后的执行上下文总结生成）
     */
    public String call(String question) {
        return callInternal(null, question, defaultToolQuery);
    }

    /**
     * 带工具查询的调用（生产化改造新增）：每次请求现场按场景 + 角色解析工具子集，
     * 同一个 Agent 实例对不同请求可以暴露完全不同的工具集。
     */
    public String call(String question, ToolQuery toolQuery) {
        return callInternal(null, question, toolQuery);
    }

    /**
     * 带会话 ID 调用：同一 conversationId 的历史问答会被记忆模块保留。
     *
     * @param conversationId 会话标识（如 "123"，同一 ID 即同一会话）
     * @param question       用户问题
     * @return 最终答案
     */
    public String call(String conversationId, String question) {
        return callInternal(conversationId, question, defaultToolQuery);
    }

    /**
     * 带会话 ID + 工具查询的调用：记忆与工具过滤正交，可自由组合。
     */
    public String call(String conversationId, String question, ToolQuery toolQuery) {
        return callInternal(conversationId, question, toolQuery);
    }

    /**
     * Plan & Execute 迭代主流程（对应教程《实战三（下）》的「迭代主流程」一节）。
     *
     * <p>执行骨架：
     * <pre>
     * 构建全局状态 OverAllState（历史记忆 + 用户问题）
     *        │
     *        ▼
     * ┌─ while (round &lt; maxRounds) ────────────────────────┐
     * │  ① 规划 generatePlan：生成结构化工具执行计划          │
     * │     └ 计划为空 / 全部 id=null → 已可作答，break      │
     * │  ② 执行 executePlan：同 order 并行、跨 order 串行    │
     * │  ③ 批判 critique：目标是否真正满足？                  │
     * │     └ passed → 收敛完成，break                       │
     * │     └ 未通过 → 反馈写回状态                          │
     * │  ④ 压缩 compressIfNeeded：超阈值先裁剪工作记忆        │
     * └──────────────────── 回到 ①（下一轮迭代）───────────┘
     *        │
     *        ▼
     * ⑤ 总结 summarize：基于完整执行上下文生成最终回答
     * </pre>
     *
     * @param conversationId 会话 ID，null 表示不启用记忆
     * @param question       用户问题
     * @return 最终答案
     */
    public String callInternal(String conversationId, String question, ToolQuery toolQuery) {
        boolean useMemory = conversationId != null && chatMemory != null;
        OverAllState state = new OverAllState(conversationId, question);

        // ===== 工具组装（生产化改造的核心动作）：每次请求现场解析，而非构建期写死 =====
        // 场景 + 角色过滤出本次可见的工具子集，本轮迭代全程使用这一个子集
        // （规划阶段的工具描述、执行阶段的子 Agent 都以它为准）
        List<ToolCallback> tools = toolResolver.resolve(toolQuery);

        // 加载历史记忆到上下文messages中
        if (useMemory) {
            List<Message> history = chatMemory.get(conversationId);
            // 教程原版为 commons-collections4 的 CollectionUtils.isNotEmpty；
            // 本模块未引该依赖，用 Spring 同语义方法替代
            if (!CollectionUtils.isEmpty(history)) {
                history.forEach(state::add);
            }
        }

        // 当前用户问题
        state.add(new UserMessage(question));

        // 当前问题存入memory
        if (useMemory) {
            chatMemory.add(conversationId, new UserMessage(question));
        }

        while (state.getRound() < maxRounds) {
            state.nextRound();
            log.info("===== Plan-Execute Round {} =====", state.getRound());

            // 1.生成计划
            List<PlanTask> plan = generatePlan(state, tools);
            log.info("【Execution Plan】\n\n" + plan);
            state.add(new AssistantMessage("【Execution Plan】\n" + plan));

            if (plan.isEmpty() || plan.stream().allMatch(t -> t.id() == null)) {
                log.info("===== No execution needed, direct answer =====");
                break;
            }

            // 2.执行
            Map<String, TaskResult> results = executePlan(plan, state, tools);

            // 3.批判
            CritiqueResult critique = critique(state);

            state.addRound(new PlanRoundState(
                    state.getRound(), plan, results, critique
            ));

            if (critique.passed()) {
                log.info("===== Goal satisfied, finish =====");
                break;
            }
            log.info("===== critique Goal not satisfied, continue round =====,\n reason is {} ", critique.feedback());
            state.add(new AssistantMessage("""
                    【Critique Feedback】
                    %s
                    """.formatted(critique.feedback())));
            // 4. 压缩context
            compressIfNeeded(state);
        }
        if (state.round == maxRounds)
            log.info("===== Max rounds reached, force finish =====");

        // 5.总结输出
        return summarize(state);
    }

    /**
     * 规划阶段：基于当前全局状态生成结构化的工具执行计划。
     *
     * <p>此阶段不执行任务、不产出结论，只判断「是否仍需要通过工具调用来推进
     * 用户目标」——每一轮的执行计划都依赖上一轮的执行结果和批判建议来生成。
     * 模型若认为现有上下文已具备作答条件，则返回 id=null 的计划项（“无需执行”）。
     *
     * <p>输出的执行计划不是自然语言描述，而是可通过 BeanOutputConverter 反序列化
     * 的严格 JSON 数组——模型原本隐式的思考过程被前移并固化为系统可调度的执行结构：
     * 每个 task 必须对应一个具体工具，order 相同表示可并行，不同则按序串行。
     */
    private List<PlanTask> generatePlan(OverAllState state, List<ToolCallback> tools) {
        // 渲染工具描述信息（本次请求可见的子集，而非全量）
        String toolDesc = renderToolDescriptions(tools);
        BeanOutputConverter<List<PlanTask>> converter = new BeanOutputConverter<>(new ParameterizedTypeReference<>() {
        });

        Prompt prompt = new Prompt(List.of(
                new SystemMessage("""
                        你是【执行计划生成器】。

                        当前是迭代的第 %s 轮次。

                        你的职责：
                        - 判断是否需要【调用工具】来推进问题解决；
                        - 如果不需要任何工具调用，返回“无需执行计划”；
                        - 如果需要，生成【仅包含工具调用的执行计划】。

                        ## 重要规则（必须严格遵守）

                        1. 你只能规划【工具调用型任务】；
                           - 每一个 task 都必须明确对应一个具体工具；
                           - instruction 中必须显式包含工具名称。

                        2. 严禁规划以下内容：
                           - 总结、分析、对比、写报告、生成结论；
                           - 整合信息、输出答案、给出建议；
                           - 任何不直接调用工具的纯文本任务。

                        3. 如果问题已经具备作答条件，或后续由其他智能体负责总结：
                           - 返回一个对象，且 id = null；
                           - 表示“无需生成工具执行计划”。

                        4. 支持并行与串行：
                           - order 相同表示可并行执行；
                           - 如果没有明确依赖关系，尽量并行（order 相同）；
                           - 如果是有先后关系，order数字小的先执行，并在后续指令中也尽可能的指明依赖前序的工具结果信息。

                        5. 输出必须是严格的 JSON 数组：
                           - 不要任何额外文字、解释或注释；
                           - 不要输出 tool_call 或函数调用。

                        6. instruction 只能是自然语言的【工具调用指令】，
                           用于指导后续执行模块解析并调用工具。

                        ## 可用工具说明（仅用于规划参考）
                        %s

                        ## 输出格式（严格 JSON）

                        示例1：无需工具执行计划
                        [
                          {
                            "id": null,
                            "instruction": "无需调用任何工具",
                            "order": 0
                          }
                        ]

                        示例2：需要工具执行计划（并行）
                        [
                          {
                            "id": "task-1",
                            "instruction": "调用 <工具名> 工具，执行 <明确查询或操作>",
                            "order": 1
                          },
                          {
                            "id": "task-2",
                            "instruction": "调用 <工具名> 工具，执行 <明确查询或操作>",
                            "order": 1
                          }
                        ]
                        
                        示例3：具有先后关系的执行计划（串行）
                        [
                          {
                            "id": "task-1",
                            "instruction": "调用 <工具名> 工具，执行 <明确查询或操作>，获取XX结果",
                            "order": 1
                          },
                          {
                            "id": "task-2",
                            "instruction": "根据task-1的执行结果，调用 <工具名> 工具，执行 <明确查询或操作>",
                            "order": 2
                          }
                        ]
                        
                        示例4：具有先后关系的执行计划（并行+串行）
                        [
                           {"id":"task-1","instruction":"调用 XXX 工具，执行<明确查询或操作>","order":1},
                           {"id":"task-2","instruction":"调用 XXX 工具，执行<明确查询或操作>","order":1},
                           {"id":"task-3","instruction":"根据 task1 和 task-2 的结果，调用 XXX 工具，执行<明确查询或操作>","order":2}
                         ]

                        ## 输出format
                        %s

                        """.formatted(state.round, toolDesc, converter.getFormat())),
                new UserMessage(renderMessages(state.getMessages()))
        ));

        String json = chatModel.call(prompt).getResult().getOutput().getText();

        List<PlanTask> planTasks = converter.convert(json);
        return planTasks;
    }

    /**
     * 执行阶段：按 order 分组调度执行计划——同 order 任务并行、跨 order 串行。
     *
     * <p>「顺序相同并行、不同串行」的设计把规划阶段隐含的任务依赖关系转化为
     * 明确可控的执行顺序：后置 order 执行前先对累积结果做快照
     * （dependencySnapshot），保证前置任务的执行结果始终可见、可被安全依赖。
     *
     * <p>无论成功失败，执行结果都会统一记录：既作为后续任务的依赖输入，
     * 也同步写入全局状态，成为批判判断与最终总结的事实依据。
     */
    private Map<String, TaskResult> executePlan(List<PlanTask> plan,
                                                OverAllState state,
                                                List<ToolCallback> tools) {

        Map<String, TaskResult> results = new ConcurrentHashMap<>();

        // 按 order 分组：order 相同的 task 可并行
        Map<Integer, List<PlanTask>> grouped =
                plan.stream().collect(Collectors.groupingBy(PlanTask::order));

        Map<String, String> accumulatedResults = new ConcurrentHashMap<>();

        // 按 order 顺序执行（不同 order 串行）
        for (Integer order : new TreeSet<>(grouped.keySet())) {

            // 保存当前工具执行快照
            String dependencySnapshot = renderDependencySnapshot(accumulatedResults);

            List<PlanTask> tasks = grouped.get(order);
            List<CompletableFuture<Void>> futures = tasks.stream()
                    .map(task -> CompletableFuture.runAsync(() -> {

                        try {
                            // 获取执行许可
                            toolSemaphore.acquire();
                            // 教程原版为 commons-lang3 的 StringUtils.isBlank；
                            // 用 Spring 同语义的 !hasText 替代
                            if (task == null || !StringUtils.hasText(task.id())) {
                                return;
                            }
                            TaskResult result = executeWithRetry(task, dependencySnapshot, tools);
                            results.put(task.id(), result);

                            if (result.success() && result.output() != null) {
                                accumulatedResults.put(task.id(), result.output());
                            }

                            state.add(new AssistantMessage("""
                                    【Completed Task Result】
                                    taskId: %s
                                    success: %s
                                    result:
                                    %s
                                    error:
                                    %s
                                    【End Task Result】
                                    """.formatted(
                                    task.id(),
                                    result.success(),
                                    result.output(),
                                    result.error()
                            )));

                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();

                            results.put(task.id(),
                                    new TaskResult(
                                            task.id(),
                                            false,
                                            null,
                                            "Task execution interrupted"
                                    ));
                        } finally {
                            // 释放许可
                            toolSemaphore.release();
                        }

                    }))
                    .toList();

            // 等待当前order组全部完成
            CompletableFuture.allOf(
                    futures.toArray(new CompletableFuture[0])
            ).join();
        }

        return results;
    }

    /**
     * 单任务执行 + 重试：具体的工具执行复用之前实现的 SimpleReactAgent，
     * 通过复用其工具调用能力并叠加重试机制，在保证执行语义一致性的同时，
     * 尽可能提升整体执行的成功率。
     *
     * <p>每次尝试都 new 一个独立的 SimpleReactAgent（教程原版写法）：
     * 子任务的上下文只有「依赖快照 + 当前任务指令」，与其他任务完全隔离，
     * 避免多任务并行时互相污染上下文。
     */
    private TaskResult executeWithRetry(PlanTask task, String dependencySnapshot, List<ToolCallback> tools) {

        int attempt = 0;
        Throwable lastError = null;

        while (attempt < maxToolRetries) {
            attempt++;
            try {
                SimpleReactAgent agent = SimpleReactAgent.builder()
                        .chatModel(chatModel)
                        .tools(tools)
                        .maxRounds(5)
                        .systemPrompt("""
                                你是一个专业的工具执行助手。
                                你只能基于提供的依赖结果和当前任务指令执行任务，
                                禁止假设任何未明确给出的信息。
                                """)
                        .build();

                String result = agent.call("""
                        【Available Results】
                        %s

                        【Current Task】
                        %s
                        """.formatted(
                        dependencySnapshot.isBlank() ? "NONE" : dependencySnapshot,
                        task.instruction()
                ));

                return new TaskResult(task.id(), true, result, null);
            } catch (Exception e) {
                lastError = e;
                log.warn("Task {} failed attempt {}/{}", task.id(), attempt, maxToolRetries, e);
            }
        }

        return new TaskResult(
                task.id(),
                false,
                null,
                lastError == null ? "unknown error" : lastError.getMessage()
        );
    }

    /**
     * 渲染依赖快照：把已完成任务的结果整理为文本，作为后续串行任务的输入上下文。
     */
    private String renderDependencySnapshot(Map<String, String> results) {

        if (results.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        results.forEach((taskId, output) -> {
            sb.append("- taskId: ")
                    .append(taskId)
                    .append("\n")
                    .append("  output:\n")
                    .append(output)
                    .append("\n\n");
        });
        return sb.toString();
    }

    /**
     * 批判阶段：一轮任务执行完成后，基于当前累积的完整上下文，
     * 判断用户最初的目标是否被真正满足。
     *
     * <p>判断标准不局限于「工具是否成功调用」，而是从整体目标出发，
     * 评估现有信息是否足以支撑一个可靠、完整的最终回答。通过则收敛完成；
     * 未通过则给出明确、可执行的改进反馈写回状态，作为下一轮规划的重要输入
     * ——这正是 PlanExecuteAgent 自我校验与自我修复能力的来源。
     */
    private CritiqueResult critique(OverAllState state) {
        BeanOutputConverter<CritiqueResult> converter = new BeanOutputConverter<>(new ParameterizedTypeReference<>() {
        });

        Prompt prompt = new Prompt(List.of(
                new SystemMessage("""
                        你是【任务批判评估专家】。
                        基于完整上下文判断是否已满足用户目标。

                        只允许输出 JSON：
                        {
                          "passed": true | false,
                          "feedback": "如果未通过，给出明确改进建议，建议不要过长，描述清楚问题即可。"
                        }
                        """),
                new UserMessage(renderMessages(state.getMessages()))
        ));

        String raw = chatModel.call(prompt).getResult().getOutput().getText();

        return converter.convert(raw);
    }

    /**
     * 压缩阶段（按需触发）：上下文超过阈值时做「严格受控的状态裁剪」。
     *
     * <p>压缩不是摘要、不是重写：冗余对话、重复推理和中间思考会被移除，
     * 但影响后续规划、执行和判断的关键信息（用户最终目标、已执行任务结论、
     * 工具结果事实、最近一次批判结论、未解决问题）一个都不能丢——
     * 把不断膨胀的对话历史收敛为「最小但充分」的全局状态。
     *
     * <p>只在接近或超过安全阈值时触发（「按需压缩」），避免过早丢失信息。
     */
    private void compressIfNeeded(OverAllState state) {

        // 小于设定的阈值则直接放过
        if (state.currentChars() < contextCharLimit) {
            return;
        }

        log.warn("===== Context too large, compressing ,size is {} =====", state.currentChars());

        Prompt prompt = new Prompt(List.of(
                new SystemMessage("""
                                 你是【上下文内容压缩器】。

                                 你的输出将直接作为 Agent 的下一轮上下文输入，
                                 用于继续规划、判断和工具调用。
                                 这是工作记忆压缩，不是给人类阅读的摘要。

                                 ## 压缩目标
                                 将当前上下文压缩为：
                                 在不丢失关键信息的前提下，支持 Agent 下一轮正确决策的最小状态。

                                 ## 最大压缩限制（必须遵守）
                                 - 你输出的最终内容【总字符数（包含所有标签、空格、换行）】
                                    不得超过：%s
                                 - 这是硬性上限，不是建议
                                 - 如超过该限制，视为压缩失败

                                 ## 必须保留的信息（不可丢失）
                                 ### 1. 用户最终目标
                                 - 保留用户的原始问题或最终确认的目标
                                 - 不得改变语义，不得抽象或泛化

                                 ### 2. 已完成的关键任务（任务级别）
                                 - 只保留已经实际执行的任务
                                 - 每个任务必须包含明确结论或结果
                                 - 不得保留计划、假设或未执行内容

                                 ### 3. 工具执行结果（必须完整）
                                 - 每一次工具调用都必须保留：
                                   - 工具名称
                                   - 关键输入参数
                                   - 输出中的关键事实、数据或结论
                                 - 不得仅保留总结而丢失工具来源
                                 - 不得合并多个工具结果为模糊描述

                                 ### 4. 最近一次 Critique / Reflection（如存在）
                                 - 是否通过（Passed: true / false）
                                 - 如果未通过，明确失败原因和改进要求

                                 ### 5. 当前未解决的问题
                                 - 明确缺失的信息或未完成的条件
                                 - 不得引入新的任务或推理

                                 ## 压缩规则
                                 - 删除冗余对话、重复解释和思考过程
                                 - 保留事实、结论、判断、约束和失败原因
                                 - 不得使用模糊指代（如“之前提到的”“上一步”）
                                 - 不得引入任何新信息、新结论或新推理
                                 - 不得生成计划、建议或下一步行动

                                 ## 超限时的压缩优先级（仅在接近或超过上限时使用）
                                 - 优先压缩或删除：
                                    1) 较早且对当前决策影响较小的已完成任务
                                    2) 工具输出中的描述性或重复性文本，仅保留关键事实
                                    3) Critique / Reflection 中的细节描述（但 Passed 字段必须保留）
                                 - 禁止删除或改写用户最终目标

                                 ## 输出格式（严格遵守）
                                 【User Goal】
                                 <用户原始问题或最终目标>

                                 【Completed Work】
                                 - Task: <已执行的任务>
                                   Conclusion: <结论或结果>
                                 - ...

                                 【Key Tool Results】
                                  - Tool: <tool_name>
                                   Input: <关键输入参数>
                                   Result: <关键事实、数据或结论>
                                 - ...

                                 【Last Critique】
                                  - Passed: true / false
                                  - Feedback: <失败原因或通过结论；如不存在填写 NONE>

                                 【Open Issues】
                                  - <尚未解决的问题或缺失信息>
                                """.formatted(contextCharLimit)),

                new UserMessage(renderMessages(state.getMessages()))
        ));

        String snapshot = chatModel.call(prompt)
                .getResult()
                .getOutput()
                .getText();

        state.clearMessages();
        state.add(new SystemMessage("【Compressed Agent State】\n" + snapshot));

        log.warn("===== Context compress has completed, size is {} =====", state.currentChars());
    }

    /**
     * 总结阶段：任务收敛（批判通过 / 无需执行 / 达到最大轮次）后，
     * 基于已经收敛的完整执行上下文生成直接面向用户的最终回答。
     *
     * <p>全局状态中的信息已经过多轮执行、评估与压缩校验，可视为稳定可信的
     * 事实集合；总结不再参与任何规划、执行或纠错逻辑，也不向用户暴露
     * 执行计划、轮次、批判等中间过程。
     */
    private String summarize(OverAllState state) {
        Prompt prompt = new Prompt(List.of(
                new SystemMessage("""
                        你是【结果总结专家】。

                        你的任务：
                        - 基于【完整执行上下文】生成最终回答
                        - 直接回应用户最初的问题
                        - 工具执行结果是事实依据，应充分利用
                        - 不要提及执行计划、轮次、批判、上下文等中间过程
                        - 不要解释你是如何得到答案的
                        - 输出应专业、完整、结构清晰

                        如果用户要求报告 / 分析 / 总结：
                        - 使用清晰的段落或小标题
                        - 保证内容完整而不是简单汇总
                        - 语言与用户提问保持一致
                        """),

                new UserMessage("""
                        【用户原始问题】
                        %s

                        【执行上下文（含工具结果）】
                        %s
                        """.formatted(
                        state.getQuestion(),
                        renderMessages(state.getMessages())
                ))
        ));

        String answer = chatModel.call(prompt).getResult().getOutput().getText();
        // 追加记忆
        if (state.conversationId != null && chatMemory != null) {
            chatMemory.add(state.conversationId, new AssistantMessage(answer));
        }
        return answer;
    }

    /**
     * 渲染工具描述：拼装工具名 + 能力描述，供规划阶段的提示词引用
     * （仅用于规划参考，执行时由 SimpleReactAgent 真正调度工具）。
     */
    private String renderToolDescriptions(List<ToolCallback> tools) {
        StringBuilder sb = new StringBuilder();
        for (ToolCallback tool : tools) {
            sb.append("- ").append(tool.getToolDefinition().name())
                    .append(": ")
                    .append(tool.getToolDefinition().description())
                    .append("\n");
        }
        return sb.toString();
    }

    /**
     * 渲染消息列表：把结构化 Message 列表转为「[角色]: 文本」的纯文本块，
     * 供规划 / 批判 / 压缩三类提示词以 UserMessage 形式携带完整上下文。
     */
    private String renderMessages(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message message : messages) {
            sb.append("[").append(message.getMessageType().getValue()).append("]: ")
                    .append(message.getText() == null ? "" : message.getText())
                    .append("\n\n");
        }
        return sb.toString();
    }

    /**
     * 全局状态实体：Plan & Execute 的核心。
     *
     * <p>承载用户的原始问题、当前可见的上下文消息，以及每一轮规划、执行与
     * 评估所产生的结构化结果，贯穿整个 Agent 的生命周期，是后续所有决策、
     * 判断与状态演进的基础。
     */
    public static class OverAllState {
        //会话id
        private final String conversationId;
        // 用户目标，原始问题
        private final String question;
        // 执行历史上下文（执行阶段会被并行线程写入，用同步列表兜底线程安全）
        private final List<Message> messages = Collections.synchronizedList(new ArrayList<>());
        // 当前轮次的执行结果
        private final List<PlanRoundState> rounds = new ArrayList<>();
        // 当前轮次
        private int round;

        public OverAllState(String conversationId, String question) {
            this.conversationId = conversationId;
            this.question = question;
        }

        /** 追加一条消息到执行历史上下文 */
        public void add(Message message) {
            messages.add(message);
        }

        /** 清空执行历史上下文（压缩阶段裁剪后重建使用） */
        public void clearMessages() {
            messages.clear();
        }

        /** 记录某一轮 Plan & Execute 的完整结果 */
        public void addRound(PlanRoundState roundState) {
            rounds.add(roundState);
        }

        /** 进入下一轮迭代 */
        public void nextRound() {
            round++;
        }

        public List<Message> getMessages() {
            return messages;
        }

        public String getQuestion() {
            return question;
        }

        public int getRound() {
            return round;
        }

        /** 当前上下文的总字符数（压缩阈值的判断依据） */
        public int currentChars() {
            return messages.stream()
                    .mapToInt(m -> m.getText() == null ? 0 : m.getText().length())
                    .sum();
        }
    }

    /**
     * 某一轮 Plan & Execute 的完整结果：计划 + 执行结果 + 批判结论。
     */
    public record PlanRoundState(
            // 第几轮次
            int round,
            // 当前轮次的计划
            List<PlanTask> plan,
            // 当前轮次的结果
            Map<String, TaskResult> results,
            // 当前轮次的批判结果
            CritiqueResult critique
    ) {
    }

    /**
     * 计划项：一个明确的工具调用任务。
     * <p>order 越小越先执行，相同则表示可以并发。
     */
    public record PlanTask(
            // 任务id
            String id,
            // 任务指令
            String instruction,
            // 排序（越小越先执行，相同则表示可以并发）
            int order
    ) {
    }

    /**
     * 批判结论：本轮执行完成后评估是否满足用户目标。
     */
    public record CritiqueResult(
            // 是否批判通过
            boolean passed,
            // 不通过的理由和建议
            String feedback
    ) {
    }

    /**
     * 单个计划任务的执行结果（教程未展示定义，按调用处使用方式补齐）。
     */
    public record TaskResult(
            // 任务id
            String taskId,
            // 是否执行成功
            boolean success,
            // 执行输出（成功时的子 Agent 回答）
            String output,
            // 失败原因
            String error
    ) {
    }

    /**
     * Builder 入口：{@code PlanExecuteAgent.builder().chatModel(...).build()}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder 模式构建 PlanExecuteAgent（与 SimpleReactAgent.Builder 同款约定）。
     *
     * <p>教程演示参数：maxRounds=3（最大迭代 3 轮）、maxToolRetries=2（单任务
     * 最多重试 2 次）、contextCharLimit=1000（压缩阈值，演示值，实际需按模型
     * 能力调整）。
     */
    public static class Builder {
        /** 大模型（必填）：规划 / 批判 / 压缩 / 总结共用 */
        private ChatModel chatModel;
        /** 工具解析器：默认 null，build() 时校验 */
        private ToolResolver toolResolver;
        /** 默认工具查询：默认通用场景 + 空角色（静态 tools 路径下解析器忽略它） */
        private ToolQuery defaultToolQuery = new ToolQuery("general", Set.of());
        /** 最大迭代轮次：默认 3（对应教程演示场景） */
        private int maxRounds = 3;
        /** 单个工具任务的最大重试次数：默认 2 */
        private int maxToolRetries = 2;
        /** 会话记忆（可选）：不传时为 null，即不启用记忆 */
        private ChatMemory chatMemory;
        /** 上下文压缩触发阈值（字符数）：默认 1000（教程演示值） */
        private int contextCharLimit = 1000;

        public Builder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        /**
         * 静态工具注册（教程写法，保留兼容）：包装为「忽略查询条件、永远返回固定列表」
         * 的解析器。教程 main 方法（PlanExecuteAgentDemo）继续用本写法，行为与教程一致。
         */
        public Builder tools(ToolCallback... tools) {
            List<ToolCallback> fixed = List.of(tools);
            this.toolResolver = query -> fixed;
            return this;
        }

        /** 列表风格静态注册（同上） */
        public Builder tools(List<ToolCallback> tools) {
            List<ToolCallback> fixed = List.copyOf(tools);
            this.toolResolver = query -> fixed;
            return this;
        }

        /**
         * 动态工具解析（生产化写法）：传入工具注册中心，每次请求按 ToolQuery 现场过滤。
         */
        public Builder toolResolver(ToolResolver toolResolver) {
            this.toolResolver = toolResolver;
            return this;
        }

        /** 默认工具查询：未显式传 ToolQuery 的 call 重载使用 */
        public Builder defaultToolQuery(ToolQuery defaultToolQuery) {
            this.defaultToolQuery = defaultToolQuery;
            return this;
        }

        public Builder maxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
            return this;
        }

        public Builder maxToolRetries(int maxToolRetries) {
            this.maxToolRetries = maxToolRetries;
            return this;
        }

        public Builder chatMemory(ChatMemory chatMemory) {
            this.chatMemory = chatMemory;
            return this;
        }

        public Builder contextCharLimit(int contextCharLimit) {
            this.contextCharLimit = contextCharLimit;
            return this;
        }

        public PlanExecuteAgent build() {
            if (chatModel == null) {
                throw new IllegalArgumentException("chatModel 不能为空");
            }
            if (toolResolver == null) {
                throw new IllegalArgumentException("toolResolver 不能为空（用 tools(...) 静态注册或 toolResolver(...) 动态解析）");
            }
            if (defaultToolQuery == null) {
                throw new IllegalArgumentException("defaultToolQuery 不能为空");
            }
            return new PlanExecuteAgent(chatModel, toolResolver, defaultToolQuery, maxRounds,
                    maxToolRetries, chatMemory, contextCharLimit);
        }
    }
}
