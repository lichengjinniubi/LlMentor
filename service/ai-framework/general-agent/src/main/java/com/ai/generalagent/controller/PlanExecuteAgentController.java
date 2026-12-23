package com.ai.generalagent.controller;

import java.util.Set;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ai.generalagent.agent.PlanExecuteAgent;
import com.ai.generalagent.tools.registry.ToolQuery;

/**
 * 手搓 PlanExecuteAgent 的 HTTP 测试入口（教程《实战三：手搓 PlanExecuteAgent》的验证端点）。
 *
 * <p>端点一览：
 * <pre>
 * ┌────────────────────────────┬────────────────────────────────────────────┐
 * │ 端点                        │ 说明                                       │
 * ├────────────────────────────┼────────────────────────────────────────────┤
 * │ /plan-agent/call           │ 无记忆：规划→执行→批判→（压缩）多轮迭代     │
 * │ /plan-agent/call-memory    │ 带记忆：同一 conversationId 记住历史        │
 * └────────────────────────────┴────────────────────────────────────────────┘
 * </pre>
 *
 * <p>与 /react-agent/*、/reflection-agent/* 的关键体验差异：
 * <ul>
 *   <li>一次请求内的模型调用次数最多——每轮迭代含规划、若干子任务执行（每个子任务
 *       又是独立的 ReAct 循环）、批判、可能的压缩，响应时间显著长于前两者
 *       （这正是 Plan & Execute 的取舍：复杂任务质量优先、可异步）；</li>
 *   <li>不支持流式——迭代是否继续取决于批判结论，中途推流可能推的是「即将被
 *       推翻的中间状态」；</li>
 *   <li>观察方式：过程全在服务端日志（每轮的 Execution Plan、工具执行、
 *       critique 反馈、压缩日志），HTTP 响应只有最终总结报告。</li>
 * </ul>
 *
 * <p>与教程触发方式完全一致的 main 方法入口见
 * {@link com.ai.generalagent.PlanExecuteAgentDemo}（手动组装 + 控制台观察）。
 */
@RestController
@RequestMapping("/plan-agent")
@RequiredArgsConstructor
public class PlanExecuteAgentController {

    /** Plan & Execute Agent（Bean 装配见 GeneralAgentConfig#planExecuteAgent） */
    private final PlanExecuteAgent planExecuteAgent;

    /**
     * 无记忆调用：走完整的 规划 → 执行 → 批判 →（压缩） 迭代闭环。
     *
     * <p><b>工具动态组装（生产化改造）</b>：每次请求现场按
     * {@code ToolQuery(scenario="plan-demo", roles={role})} 从注册中心解析工具子集，
     * 同一个 Agent 实例对不同 role 暴露不同的工具集——
     * role=user/admin 可见 getWeather + search；role=guest 只可见 getWeather
     * （search 注册时设了 user/admin 角色门槛，可见性即权限边界）。
     * 服务端日志 [ToolRegistry] 行打印每次解析结果，可直接对比两种 role 的差异。
     *
     * <p>演示场景（对应教程效果演示）：SearchService 刻意返回哈尔滨的错误数据
     * → 批判阶段发现「北京周末预警 + 景点」目标未满足 → 带反馈进入下一轮重新规划
     * → 达到 maxRounds（默认 3）强制收口 → 总结输出报告。预期服务端日志：
     * <pre>
     * ===== Plan-Execute Round 1 =====（计划 order 相同的两个任务并行执行）
     * ===== critique Goal not satisfied, continue round =====, reason is ...
     * ===== Plan-Execute Round 2 =====（基于反馈补上缺失任务，order 不同串行执行）
     * ===== Context too large, compressing ... =====
     * ===== Max rounds reached, force finish =====
     * </pre>
     *
     * @param question 用户问题（不传时使用教程同款的天气综合分析任务，报告字数
     *                 要求调低到 200 字——免费 7B 模型下端到端耗时会显著拉长）
     * @param role     发起用户角色（默认 user；guest 可演示工具被权限过滤后的行为）
     */
    @GetMapping("/call")
    public String call(@RequestParam(defaultValue = "请你先查询北京今天的天气，"
            + "搜索本周末北京天气的预警情况，并基于本周末北京的天气预警情况，"
            + "搜索北京本周末适合旅游打卡的景点有哪些，"
            + "最终生成一份不少于 200 字的综合分析报告。") String question,
                       @RequestParam(defaultValue = "user") String role) {
        // 每次请求现场组装工具子集（生产化改造的核心动作，不再由 Bean 装配期决定）
        return planExecuteAgent.call(question, new ToolQuery("plan-demo", Set.of(role)));
    }

    /**
     * 带记忆调用：同一 conversationId 的历史问答会被保留。
     *
     * <p>与 /react-agent/call-memory、/reflection-agent/call-memory 共用同一个
     * ChatMemory Bean：先用任意端点告知信息，再用本端点追问，PlanExecuteAgent
     * 同样能读到历史（会话互通是本模块相对教程原版「main 方法独立记忆」的装配增强）。
     *
     * @param conversationId 会话标识，同一个 ID 即同一个会话
     * @param question       用户问题
     */
    @GetMapping("/call-memory")
    public String callWithMemory(@RequestParam String conversationId,
                                 @RequestParam(defaultValue = "我的名字叫 bigchui") String question,
                                 @RequestParam(defaultValue = "user") String role) {
        return planExecuteAgent.call(conversationId, question,
                new ToolQuery("plan-demo", Set.of(role)));
    }

}
