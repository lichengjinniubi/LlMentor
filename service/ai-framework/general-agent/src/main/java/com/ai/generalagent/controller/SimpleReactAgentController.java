package com.ai.generalagent.controller;

import lombok.RequiredArgsConstructor;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ai.generalagent.agent.SimpleReactAgent;

import reactor.core.publisher.Flux;

/**
 * 手搓 SimpleReactAgent 的 HTTP 测试入口。
 *
 * <p>四个端点对应教程里的两种调用方式 × 两种输出模式：
 * <pre>
 * ┌────────────────────────────────┬────────────────────────────────────────┐
 * │ 端点                            │ 说明                                       │
 * ├────────────────────────────────┼────────────────────────────────────────┤
 * │ /react-agent/call              │ 非流式 · 无记忆：跑完整循环后一次性返回       │
 * │ /react-agent/call-memory       │ 非流式 · 带记忆：同一 conversationId 记住历史 │
 * │ /react-agent/call-stream       │ 流式 · 无记忆：SSE，token 级增量推送         │
 * │ /react-agent/call-stream-memory│ 流式 · 带记忆：SSE，token 级增量推送         │
 * └────────────────────────────────┴────────────────────────────────────────┘
 * </pre>
 *
 * <p>流式端点说明：
 * <ul>
 *   <li>返回 Flux&lt;String&gt; + text/event-stream → Spring MVC 自动按 SSE 协议
 *       把每个元素包装成一条 data: 事件推送；</li>
 *   <li>必须显式声明 charset=UTF-8，否则 SSE 响应的中文会出现乱码
 *       （agent 模块 SseEmitter 踩过的同一类坑）；</li>
 *   <li>客户端断开连接时 Spring 会取消对 Flux 的订阅，触发 Agent 内部的取消传播，
 *       中断模型流并停止后续轮次（流式相对非流式的核心优势之一）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/react-agent")
@RequiredArgsConstructor
public class SimpleReactAgentController {

    /** 手搓 ReAct Agent（Bean 装配见 GeneralAgentConfig） */
    private final SimpleReactAgent simpleReactAgent;

    /**
     * 无记忆调用（非流式）：走完整的 ReAct 循环，一次性返回最终答案。
     *
     * <p>演示场景（对应教程效果演示）：综合天气 + 搜索的多工具多轮编排。
     * 预期行为：模型先调用 weather 工具查北京/上海天气，再调用 search 工具查预警，
     * 多轮 Reason → Act → Observe 之后输出综合分析报告。
     *
     * @param question 用户问题（不传时使用默认的天气分析任务）
     */
    @GetMapping("/call")
    public String call(@RequestParam(defaultValue = "请你根据北京今天的天气、未来七天的天气趋势、以及上海今天的天气，"
            + "并搜索北京天气的预警情况，生成一份不少于 600 字的综合分析报告。") String question) {
        return simpleReactAgent.call(question);
    }

    /**
     * 带记忆调用（非流式）：同一 conversationId 的历史问答会被保留。
     *
     * <p>演示场景（对应教程的历史记忆测试）：先告诉模型自己的名字，再追问"我叫什么"，
     * 第二次请求能正确回答，说明记忆链路生效。
     *
     * <p>注意：第一次请求（"我的名字叫 bigchui"）不涉及工具调用，
     * 模型直接回复后答案也已写入记忆，第二次请求模型从历史记忆里读出名字。
     *
     * @param conversationId 会话标识，同一个 ID 即同一个会话
     * @param question       用户问题
     */
    @GetMapping("/call-memory")
    public String callWithMemory(@RequestParam String conversationId,
                                 @RequestParam(defaultValue = "我的名字叫 bigchui") String question) {
        return simpleReactAgent.call(conversationId, question);
    }

    /**
     * 无记忆调用（流式）：走完整的 ReAct 循环，最终答案 token 级增量推送（SSE）。
     *
     * <p>验证方式：curl -N "http://localhost:8085/react-agent/call-stream" 可看到
     * 一条条 data: 事件持续到达；浏览器直接打开则显示逐条事件文本。
     * 中间工具调用轮不对外推送任何内容（工具模式下模型只发 tool_calls 不发文本），
     * 用户看到的连续 token 流就是最终答案轮的实时生成过程。
     *
     * @param question 用户问题（不传时使用默认的天气分析任务）
     */
    @GetMapping(value = "/call-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8")
    public Flux<String> callStream(@RequestParam(defaultValue = "请你根据北京今天的天气、未来七天的天气趋势、以及上海今天的天气，"
            + "并搜索北京天气的预警情况，生成一份不少于 600 字的综合分析报告。") String question) {
        return simpleReactAgent.stream(question);
    }

    /**
     * 带记忆调用（流式）：同一 conversationId 的历史问答被保留，最终答案 token 级推送。
     *
     * @param conversationId 会话标识，同一个 ID 即同一个会话
     * @param question       用户问题
     */
    @GetMapping(value = "/call-stream-memory", produces = MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8")
    public Flux<String> callStreamWithMemory(@RequestParam String conversationId,
                                             @RequestParam(defaultValue = "我的名字叫 bigchui") String question) {
        return simpleReactAgent.stream(conversationId, question);
    }

}
