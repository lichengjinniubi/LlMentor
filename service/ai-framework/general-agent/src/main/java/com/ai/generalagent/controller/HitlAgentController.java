package com.ai.generalagent.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ai.generalagent.agent.hitl.AgentFinished;
import com.ai.generalagent.agent.hitl.AgentInterrupted;
import com.ai.generalagent.agent.hitl.AgentResult;
import com.ai.generalagent.agent.hitl.HITLReactAgent;
import com.ai.generalagent.agent.hitl.PendingToolCall;

/**
 * HITLReactAgent 端点：完整演示「调用 → 中断 → 人工审批 → 恢复 → 完成」闭环。
 *
 * <p><b>HTTP 下的会话保持问题</b>：教程 main 方法在同一个进程栈里完成
 * call/resume，AgentInterrupted 直接在变量间传递；HTTP 是无状态的，
 * 中断现场（checkpointMessages + 审批状态）必须存到服务端——本 Controller
 * 用 ConcurrentHashMap 按 sessionId 保存 AgentInterrupted，resume 时取回。
 * 生产语义等价于「把中断状态持久化到数据库/Redis」的简化版（进程内存活）。
 *
 * <p>典型调用序列：
 * <pre>
 * 1. GET /hitl-agent/call?question=...           → 返回 INTERRUPTED + sessionId + 待审批工具列表
 * 2. GET /hitl-agent/resume?sessionId=..&decision=approve   → 全部同意，恢复执行
 *    或 POST /hitl-agent/resume?sessionId=..（JSON 数组逐个决策）
 * 3. 若返回再次 INTERRUPTED → 继续审批；返回 FINISHED 即最终结果
 * </pre>
 */
@Slf4j
@RestController
@RequestMapping("/hitl-agent")
@RequiredArgsConstructor
public class HitlAgentController {

    private final HITLReactAgent hitlReactAgent;

    /** 中断现场存储：sessionId → AgentInterrupted（进程内存活，重启丢失） */
    private final Map<String, AgentInterrupted> interruptedSessions = new ConcurrentHashMap<>();

    /**
     * 发起调用：走 ReAct 循环直到完成或被 HITL 拦截。
     *
     * @param question 用户问题（默认问题同时触发天气与搜索两类工具，
     *                 与教程演示问题一致，便于对比日志）
     */
    @GetMapping("/call")
    public Map<String, Object> call(@RequestParam(defaultValue = "北京今天的天气如何？"
            + "并搜索下北京有什么好吃的饭店？基于以上的结果，搜索下，上海如何去这个好吃的饭店") String question) {
        AgentResult result = hitlReactAgent.call(question);
        return toView(result);
    }

    /**
     * 恢复执行（统一决策版）：对该会话所有待审批工具给出同一决策。
     *
     * @param sessionId call 返回的会话 ID
     * @param decision  approve / reject（大小写不敏感）
     * @param reason    拒绝原因（可选，默认「用户拒绝使用」，会作为工具结果回传给模型）
     */
    @GetMapping("/resume")
    public Map<String, Object> resume(@RequestParam String sessionId,
                                      @RequestParam String decision,
                                      @RequestParam(required = false, defaultValue = "用户拒绝使用") String reason) {
        AgentInterrupted interrupted = interruptedSessions.get(sessionId);
        if (interrupted == null) {
            throw new IllegalArgumentException("会话不存在或已完成: " + sessionId);
        }
        List<PendingToolCall> feedbacks = interrupted.pendingToolCalls().stream()
                .map(tc -> "approve".equalsIgnoreCase(decision)
                        ? tc.approve()
                        : tc.reject(reason))
                .toList();
        return resumeInternal(sessionId, interrupted, feedbacks);
    }

    /**
     * 恢复执行（逐工具决策版）：JSON 数组按 toolCallId 给出各自决策。
     * <pre>
     * POST /hitl-agent/resume?sessionId=xxx
     * Content-Type: application/json
     * [
     *   {"toolCallId": "call_001", "decision": "approve"},
     *   {"toolCallId": "call_002", "decision": "reject", "reason": "不需要搜索"}
     * ]
     * </pre>
     */
    @PostMapping("/resume")
    public Map<String, Object> resumeWithFeedback(@RequestParam String sessionId,
                                                  @RequestBody List<Map<String, String>> feedbackItems) {
        AgentInterrupted interrupted = interruptedSessions.get(sessionId);
        if (interrupted == null) {
            throw new IllegalArgumentException("会话不存在或已完成: " + sessionId);
        }
        Map<String, PendingToolCall> pendingById = interrupted.pendingToolCalls().stream()
                .collect(java.util.stream.Collectors.toMap(PendingToolCall::id, tc -> tc));
        List<PendingToolCall> feedbacks = new ArrayList<>();
        for (Map<String, String> item : feedbackItems) {
            PendingToolCall tc = pendingById.get(item.get("toolCallId"));
            if (tc == null) {
                throw new IllegalArgumentException("toolCallId 不属于本次中断: " + item.get("toolCallId"));
            }
            feedbacks.add("approve".equalsIgnoreCase(item.getOrDefault("decision", "approve"))
                    ? tc.approve()
                    : tc.reject(item.getOrDefault("reason", "用户拒绝使用")));
        }
        return resumeInternal(sessionId, interrupted, feedbacks);
    }

    /** resume 公共逻辑：恢复 → 可能再次中断（存新现场）→ 或完成（清理现场） */
    private Map<String, Object> resumeInternal(String sessionId, AgentInterrupted interrupted,
                                               List<PendingToolCall> feedbacks) {
        AgentResult result = hitlReactAgent.resume(interrupted, feedbacks);
        // 可能出现"审批后模型重试被拒工具再次中断"的情况：更新会话现场；
        // 若直接完成则清理现场（生产语义：删除持久化的中断状态）
        if (result instanceof AgentFinished) {
            interruptedSessions.remove(sessionId);
        } else {
            interruptedSessions.put(sessionId, (AgentInterrupted) result);
        }
        return toView(result);
    }

    /** AgentResult → HTTP 视图：中断返回 sessionId + 待审批工具；完成返回内容并清理会话 */
    private Map<String, Object> toView(AgentResult result) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (result instanceof AgentInterrupted interrupted) {
            String sessionId = UUID.randomUUID().toString();
            interruptedSessions.put(sessionId, interrupted);
            view.put("status", "INTERRUPTED");
            view.put("sessionId", sessionId);
            view.put("pendingToolCalls", interrupted.pendingToolCalls().stream()
                    .map(tc -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("toolCallId", tc.id());
                        item.put("name", tc.name());
                        item.put("arguments", tc.arguments());
                        item.put("description", tc.description());
                        return item;
                    })
                    .toList());
            view.put("hint", "调用 /hitl-agent/resume?sessionId=..&decision=approve|reject 恢复执行，"
                    + "或 POST /hitl-agent/resume?sessionId=.. 逐工具决策");
        } else if (result instanceof AgentFinished finished) {
            view.put("status", "FINISHED");
            view.put("content", finished.content());
        }
        return view;
    }
}
