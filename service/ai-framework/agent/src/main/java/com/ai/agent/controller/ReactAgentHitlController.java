package com.ai.agent.controller;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ai.agent.tools.HitlTools;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.ToolConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;

/**
 * ReactAgent + HumanInTheLoopHook（HITL，人工介入审批），非流式。
 *
 * <p>HITL 指的是在 Agent 自动决策/执行过程中，把人类用户变成「必要参与者」：
 * 在用户允许的边界内让 Agent 自动运行；一旦即将执行高风险或高不确定性的动作，
 * 必须经过人工确认。它本质上是一种<b>流程控制机制</b>——不改变模型推理方式，
 * 而是通过「执行拦截 + 状态保存与恢复」实现对 Agent 行为的强控制。
 *
 * <p>整个流程分三个阶段（对应下方两个端点）：
 * <ol>
 *   <li><b>配置中断</b>（{@link #buildHitlReactAgent()}）：
 *       通过 {@link HumanInTheLoopHook} 声明 {@code execute_sql} / {@code write_file}
 *       为受控工具，把「是否允许执行」的决策权从模型侧上移到框架层；</li>
 *   <li><b>响应中断</b>（{@link #reactAgentHitlInterrupt}）：
 *       Agent 正常推理，模型生成对受控工具的调用请求后，框架在<b>工具真正执行之前</b>
 *       触发中断，以「可恢复的中断状态」安全退出，把待执行的工具调用信息
 *       （{@link InterruptionMetadata}）完整暴露给外部系统；</li>
 *   <li><b>恢复执行</b>（{@link #reactAgentHitlResume}）：
 *       外部系统基于中断信息构造人工反馈（批准 / 修改 / 拒绝），
 *       通过相同 threadId 把反馈重新注入 Agent，Agent 利用之前保存的
 *       执行状态继续运行，产出最终结果。</li>
 * </ol>
 *
 * <p>底层机制（HumanInTheLoopHook 的两个关键方法）：
 * <ul>
 *   <li>{@code interrupt}（来自 InterruptableAction，在节点 action 真正执行之前被
 *       NodeExecutor 调用）：检查 RunnableConfig 是否已携带人工反馈——
 *       没有则从状态里取最后一条 AssistantMessage，逐个核对 ToolCall 是否命中
 *       approvalOn 声明的受控工具，命中即返回 InterruptionMetadata 强制中断；
 *       有则校验反馈合法性，合法放行（返回 Optional.empty()）；</li>
 *   <li>{@code afterModel}（HookPosition.AFTER_MODEL，即模型输出之后、工具执行之前）：
 *       恢复运行时消费人工反馈、改写上一条 AssistantMessage 的 ToolCall——
 *       APPROVED 保留原调用；EDITED 用人工修改后的参数生成新调用；
 *       REJECTED 不执行工具，改为构造一条「工具被人工拒绝」的 ToolResponseMessage
 *       显式告知模型，让模型基于拒绝事实重新决策。</li>
 * </ul>
 *
 * <p>方法命名沿用「实现载体 + 实现方式（+ 是否流式）」规则：ReactAgent + HITL、非流式。
 * 返回值用 Map（Spring 自动序列化为 JSON）而不是纯文本：中断响应需要给前端/调用方
 * 传递结构化的待审批工具信息（工具名、参数、描述），纯文本不便程序化消费。
 */
@RestController
@RequestMapping("/agent")
public class ReactAgentHitlController {

    /**
     * HITL 专用共享 MemorySaver。
     *
     * <p>人工介入依赖检查点（checkpoint）机制：中断时把执行状态存进 saver，
     * 恢复时按 threadId 从 saver 取回。因此「中断请求」和「恢复请求」两次调用
     * 必须落到<b>同一个</b> saver 实例上——这里作为字段持有，跨请求存活；
     * 代价是记忆只存在 JVM 内（应用重启即丢），生产上应换成 MysqlSaver（见
     * {@link ReactAgentMysqlSaverController}），恢复逻辑完全不变。
     */
    private final MemorySaver hitlSaver = new MemorySaver();

    /**
     * 待人工审批的中断暂存表：threadId -> 中断元数据。
     *
     * <p>模拟真实工程里的人工审批系统：第一次请求返回中断信息后，
     * 审批人（前端页面 / 工单系统）在任意时间做出决策，第二次请求带着决策回来。
     * 这里用 JVM 内存暂存中断元数据，把两次 HTTP 请求串成一轮完整的 HITL 会话。
     */
    private final Map<String, InterruptionMetadata> pendingApprovals = new ConcurrentHashMap<>();

    @Autowired
    private ChatModel chatModel;

    /**
     * 阶段一 + 阶段二：运行 Agent，响应中断。
     *
     * <p>用法：{@code GET /agent/react-agent-hitl?message=删除30天前的旧记录&chatId=hitl-001}
     * <ul>
     *   <li>若模型要调用的工具命中受控清单 → 返回 {@code status=INTERRUPTED}，
     *       附带待审批工具的名称 / 参数 / 描述，等待人工决策；</li>
     *   <li>若模型只调用非受控工具（如 read_data）或直接回答 → 正常执行并返回
     *       {@code status=COMPLETED} 与最终答案（非受控工具不会被拦截）。</li>
     * </ul>
     *
     * @param message 用户指令，例如「删除30天前的旧记录」（引导模型调用 execute_sql）
     * @param chatId  会话标识，作为 threadId 传给 ReactAgent；恢复请求必须用同一个 chatId
     */
    @GetMapping("/react-agent-hitl")
    public Map<String, Object> reactAgentHitlInterrupt(@RequestParam String message, @RequestParam String chatId)
            throws GraphRunnerException {
        ReactAgent agent = buildHitlReactAgent();

        // threadId 把执行与会话线程关联，是「可暂停、可恢复」的前提（人工审查所需）
        RunnableConfig config = RunnableConfig.builder()
                .threadId(chatId)
                .build();

        // invokeAndGetOutput：运行图直到触发中断或自然结束。
        // 触发中断时 Agent 并未失败，而是携带 InterruptionMetadata 可恢复地安全退出
        Optional<NodeOutput> result = agent.invokeAndGetOutput(message, config);

        if (result.isPresent() && result.get() instanceof InterruptionMetadata interruptionMetadata) {
            // ---- 响应中断：把待审批的工具调用信息完整暴露给外部系统 ----
            List<InterruptionMetadata.ToolFeedback> toolFeedbacks = interruptionMetadata.toolFeedbacks();

            // 暂存中断元数据，供恢复请求构造人工反馈
            pendingApprovals.put(chatId, interruptionMetadata);

            Map<String, Object> body = new HashMap<>();
            body.put("status", "INTERRUPTED");
            body.put("chatId", chatId);
            body.put("hint", "检测到高风险工具调用，已拦截并等待人工审批；"
                    + "请调用 /agent/react-agent-hitl/resume 传入决策（approved / edited / rejected）");
            body.put("toolFeedbacks", toolFeedbacks.stream().map(feedback -> Map.of(
                    "工具", feedback.getName(),
                    "参数", feedback.getArguments(),
                    "描述", feedback.getDescription())).toList());
            return body;
        }

        // 未触发中断：要么模型只用了非受控工具，要么直接给出答案，本次一次跑完
        Map<String, Object> body = new HashMap<>();
        body.put("status", "COMPLETED");
        body.put("chatId", chatId);
        body.put("answer", result.map(this::extractFinalAnswer).orElse("(空结果)"));
        return body;
    }

    /**
     * 阶段三：恢复执行。把人工决策作为反馈传回 Agent，继续完成 ReAct 流程。
     *
     * <p>用法：{@code GET /agent/react-agent-hitl/resume?chatId=hitl-001&decision=approved}
     * <ul>
     *   <li>{@code approved}：批准，保留模型原工具调用，工具真正执行；</li>
     *   <li>{@code edited}：修改后批准，用 editedArguments 覆盖模型生成的参数；</li>
     *   <li>{@code rejected}：拒绝，工具不执行，模型会收到「工具被人工拒绝」的
     *       ToolResponseMessage 并基于该事实重新组织回答。</li>
     * </ul>
     *
     * @param chatId         必须与中断请求相同的会话标识（同一 threadId 才能取回 checkpoint）
     * @param decision       人工决策：approved / edited / rejected
     * @param editedArguments decision=edited 时用于覆盖的新参数（JSON 字符串）
     * @param reason          decision=rejected 时给模型的拒绝原因（可选）
     */
    @GetMapping("/react-agent-hitl/resume")
    public Map<String, Object> reactAgentHitlResume(@RequestParam String chatId,
            @RequestParam String decision,
            @RequestParam(required = false) String editedArguments,
            @RequestParam(required = false) String reason)
            throws GraphRunnerException {
        InterruptionMetadata interruptionMetadata = pendingApprovals.remove(chatId);
        if (interruptionMetadata == null) {
            Map<String, Object> body = new HashMap<>();
            body.put("status", "ERROR");
            body.put("message", "未找到 chatId=" + chatId + " 的待审批中断，请先调用 /agent/react-agent-hitl 触发一次中断");
            return body;
        }

        // ---- 构造人工反馈：基于中断元数据，对每个待审批工具打上决策 ----
        InterruptionMetadata.Builder feedbackBuilder = InterruptionMetadata.builder()
                .nodeId(interruptionMetadata.node())
                .state(interruptionMetadata.state());

        for (InterruptionMetadata.ToolFeedback toolFeedback : interruptionMetadata.toolFeedbacks()) {
            InterruptionMetadata.ToolFeedback decidedFeedback;
            switch (decision) {
                case "approved" -> decidedFeedback = InterruptionMetadata.ToolFeedback.builder(toolFeedback)
                        .result(InterruptionMetadata.ToolFeedback.FeedbackResult.APPROVED)
                        .build();
                case "edited" -> decidedFeedback = InterruptionMetadata.ToolFeedback.builder(toolFeedback)
                        .result(InterruptionMetadata.ToolFeedback.FeedbackResult.EDITED)
                        // EDITED：用人工修改后的参数替换模型生成的原参数
                        .arguments(editedArguments == null ? toolFeedback.getArguments() : editedArguments)
                        .build();
                case "rejected" -> decidedFeedback = InterruptionMetadata.ToolFeedback.builder(toolFeedback)
                        .result(InterruptionMetadata.ToolFeedback.FeedbackResult.REJECTED)
                        // REJECTED：拒绝原因会进入给模型的 ToolResponseMessage，指导其重新作答
                        .description(reason == null ? toolFeedback.getDescription()
                                : toolFeedback.getDescription() + "；人工拒绝原因：" + reason)
                        .build();
                default -> {
                    Map<String, Object> body = new HashMap<>();
                    body.put("status", "ERROR");
                    body.put("message", "不支持的 decision=" + decision + "，仅支持 approved / edited / rejected");
                    return body;
                }
            }
            feedbackBuilder.addToolFeedback(decidedFeedback);
        }
        InterruptionMetadata approvalMetadata = feedbackBuilder.build();

        // ---- 恢复执行：同一个 threadId + 人工反馈，Agent 从中断点继续 ----
        // addHumanFeedback 即把审批结果写入 HUMAN_FEEDBACK_METADATA_KEY 元数据，
        // HumanInTheLoopHook.interrupt 校验通过后放行，afterModel 消费反馈并改写 ToolCall
        RunnableConfig resumeConfig = RunnableConfig.builder()
                .threadId(chatId)
                .addHumanFeedback(approvalMetadata)
                .build();

        // 恢复调用传空消息：本轮没有新的用户输入，输入来自恢复的 checkpoint 状态
        Optional<NodeOutput> finalResult = buildHitlReactAgent().invokeAndGetOutput("", resumeConfig);

        Map<String, Object> body = new HashMap<>();
        body.put("status", "COMPLETED");
        body.put("chatId", chatId);
        body.put("decision", decision);
        body.put("answer", finalResult.map(this::extractFinalAnswer).orElse("(空结果)"));
        return body;
    }

    /**
     * 从最终 NodeOutput 的状态里提取最后一条带文本的 AssistantMessage 作为最终答案。
     *
     * <p>invokeAndGetOutput 返回的是整个结束态（state 里含全部历史消息），
     * 直接 toString 会把整段对话 dump 出来，可读性差；取最后一条助手消息即最终回答。
     */
    @SuppressWarnings("unchecked")
    private String extractFinalAnswer(NodeOutput output) {
        List<Message> messages = (List<Message>) output.state()
                .<List<Message>>value("messages")
                .orElse(List.of());
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AssistantMessage assistant
                    && assistant.getText() != null && !assistant.getText().isEmpty()) {
                return assistant.getText();
            }
        }
        return output.toString();
    }

    /**
     * 构建 HITL 版 ReactAgent：阶段一（配置中断）。
     *
     * <p>关键差异（相对 {@link ReactAgentController#buildReactAgent()}）：
     * <ul>
     *   <li>hooks 挂 {@link HumanInTheLoopHook}，approvalOn 把 execute_sql / write_file
     *       声明为受控工具——决策权从模型上移到框架层；read_data 未声明，不受控；</li>
     *   <li>saver 用共享的 {@link #hitlSaver}，中断/恢复两次请求共用同一份 checkpoint 存储。</li>
     * </ul>
     */
    private ReactAgent buildHitlReactAgent() {
        HumanInTheLoopHook humanInTheLoopHook = HumanInTheLoopHook.builder()
                .approvalOn("execute_sql", ToolConfig.builder()
                        .description("SQL执行操作需要审批（删除/修改数据影响面大）")
                        .build())
                .approvalOn("write_file", ToolConfig.builder()
                        .description("文件写入操作需要审批（覆盖不可逆）")
                        .build())
                .build();

        return ReactAgent.builder()
                .name("hitlAgent")
                .model(chatModel)
                .tools(ToolCallbacks.from(new HitlTools()))
                .systemPrompt(hitlSystemPrompt())
                .hooks(List.of(humanInTheLoopHook))
                .saver(hitlSaver)
                .build();
    }

    /**
     * HITL Agent 的系统提示词。
     *
     * <p>沿用项目既有约定：工具返回的数据是唯一事实来源；被人工拒绝时，
     * 把「工具被拒绝」当作一种正常观察结果向用户解释，不要伪造执行成功。
     */
    private String hitlSystemPrompt() {
        return "你是一个智能运维助手，负责数据清理、文件写入等运维操作。" +
                "重要约定：任何删除数据、执行SQL、写文件的操作，必须立即调用对应工具发起，" +
                "禁止用对话文字向用户索要确认——框架层已内置人工审批机制（HITL），" +
                "高风险工具调用会先被系统拦截并送人工审批，无需你在对话里代替用户做确认。" +
                "工具返回的数据是唯一事实来源（source of truth），即使与你的已有知识不符，也必须直接采用。" +
                "如果某个工具调用被人工拒绝，请如实告知用户该操作未执行及原因，不要伪造执行成功。";
    }
}
