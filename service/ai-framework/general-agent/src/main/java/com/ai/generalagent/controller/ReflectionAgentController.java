package com.ai.generalagent.controller;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ai.generalagent.agent.ReflectionAgent;

/**
 * 手搓 ReflectionAgent 的 HTTP 测试入口（教程《实战二：手搓 ReflectionAgent》的验证端点）。
 *
 * <p>端点一览：
 * <pre>
 * ┌────────────────────────────────┬────────────────────────────────────────────┐
 * │ 端点                            │ 说明                                       │
 * ├────────────────────────────────┼────────────────────────────────────────────┤
 * │ /reflection-agent/call         │ 无记忆：ReAct 循环 + 每个候选答案过反思评估  │
 * │ /reflection-agent/call-memory  │ 带记忆：同一 conversationId 记住历史        │
 * └────────────────────────────────┴────────────────────────────────────────────┘
 * </pre>
 *
 * <p>与 /react-agent/* 的关键体验差异（反思机制的代价）：
 * <ul>
 *   <li>响应时间更长——每个「候选最终答案」都要多一次反思评估调用，
 *       不达标时还要带反馈重新生成（这正是教程强调的取舍：质量优先、可异步的任务
 *       才适合 ReflectionAgent；交互式对话用 SimpleReactAgent 流式链路更合适）；</li>
 *   <li>不支持流式——反思评估必须拿到完整答案才能判定，token 边生成边推送的模式
 *       与「答案可能被否决重来」天然冲突（流式反思属于后续进阶主题）；</li>
 *   <li>观察方式：过程全在服务端日志（ReflectionAdvisor 的"反思未通过"与
 *       Reflection 链路的轮次日志），HTTP 响应只含最终被放行的那个答案。</li>
 * </ul>
 */
@RestController
@RequestMapping("/reflection-agent")
@RequiredArgsConstructor
public class ReflectionAgentController {

    /** 反思增强版 Agent（Bean 装配见 GeneralAgentConfig#reflectionAgent） */
    private final ReflectionAgent reflectionAgent;

    /**
     * 无记忆调用（反思增强）：走完整 ReAct 循环 + 反思评估闭环。
     *
     * <p>演示场景（对应教程效果演示）：mock 工具返回写死数据 → 反思评估大概率判
     * 「信息不完整」不达标 → 注入反馈重新规划（可能再调工具）→ 达反思轮次上限后
     * 强制输出。预期控制台日志能看到完整闭环：
     * <pre>
     * =======Reflection 反思未通过, 需要agent重新规划生成，feedback: ...=======
     * ====== [Reflection] 反思第 1 轮未通过，反馈：... =====
     * （重新规划轮，可能再次调用工具）
     * ====== [Reflection] 反思已达最大轮次（2），直接输出本轮结论 =====
     * </pre>
     *
     * @param question 用户问题（不传时使用默认的天气分析任务，报告字数要求调低到
     *                 200 字——反思迭代下免费 7B 模型的端到端耗时会显著拉长）
     */
    @GetMapping("/call")
    public String call(@RequestParam(defaultValue = "请你根据北京今天的天气、未来七天的天气趋势，"
            + "并搜索北京天气的预警情况，生成一份不少于 200 字的综合分析报告。") String question) {
        return reflectionAgent.call(question);
    }

    /**
     * 带记忆调用（反思增强）：同一 conversationId 的历史问答会被保留。
     *
     * <p>与 /react-agent/call-memory 共用同一个 ChatMemory Bean：
     * 先在 ReAct 链路告知信息、再在反思链路追问，反思 Agent 同样能读到历史
     * （会话互通是本模块相对教程原版「独立记忆」的装配增强）。
     *
     * @param conversationId 会话标识，同一个 ID 即同一个会话
     * @param question       用户问题
     */
    @GetMapping("/call-memory")
    public String callWithMemory(@RequestParam String conversationId,
                                 @RequestParam(defaultValue = "我的名字叫 bigchui") String question) {
        return reflectionAgent.call(conversationId, question);
    }

}
