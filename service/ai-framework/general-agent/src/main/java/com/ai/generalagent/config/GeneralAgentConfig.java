package com.ai.generalagent.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.ai.generalagent.agent.PlanExecuteAgent;
import com.ai.generalagent.agent.ReflectionAgent;
import com.ai.generalagent.agent.SimpleReactAgent;
import com.ai.generalagent.agent.hitl.HITLAdvisor;
import com.ai.generalagent.agent.hitl.HITLReactAgent;
import com.ai.generalagent.tools.SearchService;
import com.ai.generalagent.tools.SearchTool;
import com.ai.generalagent.tools.WeatherQueryTool;
import com.ai.generalagent.tools.WeatherService;
import com.ai.generalagent.tools.registry.AgentToolRegistry;
import com.ai.generalagent.tools.registry.ToolQuery;

import java.util.List;
import java.util.Set;

/**
 * general-agent 模块配置类：装配手搓 SimpleReactAgent、ReflectionAgent
 * 与 PlanExecuteAgent 所需的全部组件。
 *
 * <p>装配关系（依赖全部由 Spring 容器注入，Agent 类本身与 Spring 解耦，可脱离容器独立使用）：
 * <pre>
 * ChatModel（硅基流动，starter 自动装配） ──────┬──→ SimpleReactAgent（单例 Bean）
 * ToolCallback x 2（天气 / 搜索，本类手动构建）──┤
 * ChatMemory（对话级短记忆）                    ┘
 *              同一套组件 ──→ ReflectionAgent（单例 Bean，委托带反思配置的 SimpleReactAgent）
 * ChatModel + ChatMemory + 教程同款 @Tool 工具 ──→ PlanExecuteAgent（单例 Bean，六阶段迭代）
 * </pre>
 */
@Configuration
public class GeneralAgentConfig {

    /**
     * 对话级短记忆：只保留每个会话最近 20 条消息。
     *
     * <p>同一 conversationId 的历史消息会在每次请求开始时加载进上下文，
     * 使模型具备跨请求的记忆能力（对应教程里的 ChatMemory 组件）。
     */
    @Bean
    public ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder().maxMessages(20).build();
    }

    /**
     * 天气工具：FunctionToolCallback 包装普通 Function 对象为标准 ToolCallback。
     *
     * <p>三个必填要素：
     * <ul>
     *   <li>name="weather" —— 模型在 tool_calls 里引用的工具名，必须唯一；</li>
     *   <li>description —— 工具能力描述，模型据此判断"什么时候该调它"，写不清楚模型就不会用；</li>
     *   <li>inputType —— 参数类型，Spring AI 据此自动生成 JSON Schema 下发给模型。
     *       注意必须用 record 类型：String 入参会生成 {"type":"string"} 的非法 schema，
     *       OpenAI 兼容端点无法识别（详见 WeatherQueryTool 类注释的踩坑说明）。</li>
     * </ul>
     */
    @Bean
    public ToolCallback weatherTool() {
        return FunctionToolCallback
                .builder("weather", new WeatherQueryTool())
                .description("查询指定城市的实时天气和未来一周天气趋势")
                .inputType(WeatherQueryTool.WeatherRequest.class)
                .build();
    }

    /**
     * 搜索工具：与天气工具搭配，演示 ReAct 的多工具编排能力。
     */
    @Bean
    public ToolCallback searchTool() {
        return FunctionToolCallback
                .builder("search", new SearchTool())
                .description("搜索指定关键词的信息，补充主题分析所需的背景数据")
                .inputType(SearchTool.SearchRequest.class)
                .build();
    }

    /**
     * 手搓 SimpleReactAgent 单例。
     *
     * <p>说明：ChatModel 由 spring-ai-starter-model-openai 自动装配，
     * 底层指向硅基流动端点（与 agent 模块同款，见 application.yml 的 spring.ai.openai 配置）。
     *
     * @param chatModel 硅基流动 ChatModel（自动装配注入）
     * @param chatMemory 对话记忆
     * @param weatherTool 天气工具回调
     * @param searchTool 搜索工具回调
     * @param maxRounds 最大迭代轮次（yml 的 general-agent.max-rounds，默认 15；<=0 表示不限）
     * @param systemPrompt 业务系统提示词（yml 的 general-agent.system-prompt）
     */
    @Bean
    public SimpleReactAgent simpleReactAgent(ChatModel chatModel,
                                             ChatMemory chatMemory,
                                             ToolCallback weatherTool,
                                             ToolCallback searchTool,
                                             @Value("${general-agent.max-rounds:15}") int maxRounds,
                                             @Value("${general-agent.system-prompt:}") String systemPrompt) {
        return SimpleReactAgent.builder()
                .name("simple-react-agent")
                .chatModel(chatModel)
                .maxRounds(maxRounds)
                .tools(weatherTool, searchTool)
                .systemPrompt(systemPrompt)
                .chatMemory(chatMemory)
                .build();
    }

    /**
     * 反思增强版 ReflectionAgent 单例（教程《实战二：手搓 ReflectionAgent》的 Bean 装配）。
     *
     * <p>与 simpleReactAgent Bean 的装配差异：
     * <ul>
     *   <li>复用同一个 ChatModel（主对话与反思评估共用硅基流动模型）和同一套工具回调；</li>
     *   <li><b>共用同一个 ChatMemory Bean</b>——两个 Agent 的同 conversationId 会话互通：
     *       先用 /react-agent/call-memory 告知信息，再用 /reflection-agent/call-memory 追问，
     *       反思链路同样能读到历史（教程原版在此 new 了一个独立记忆，会话彼此隔离）；</li>
     *   <li>ReflectionAdvisor 的创建与注册由 ReflectionAgent.Builder 内部完成
     *       （build() 时自动追加进 Advisor 列表），配置类无需感知。</li>
     * </ul>
     *
     * <p>mock 工具与反思机制是「天生一对」的演示组合：工具数据写死必然信息有限，
     * 反思评估大概率判不达标 → 触发反馈注入与重新规划 → 达到反思轮次上限后强制输出，
     * 一条请求即可完整观察反思闭环的每个阶段。
     *
     * @param chatModel        硅基流动 ChatModel（自动装配注入，主对话与反思评估共用）
     * @param chatMemory       对话记忆（与 simpleReactAgent 共用同一 Bean）
     * @param weatherTool      天气工具回调
     * @param searchTool       搜索工具回调
     * @param maxRounds        ReAct 推理轮次上限（yml 的 general-agent.max-rounds，默认 15）
     * @param maxReflectionRounds 最大反思轮次（yml 的 general-agent.reflection.max-rounds，
     *                            默认 2：首次不达标 → 带反馈重答一轮 → 仍不达标 → 强制输出）
     * @param systemPrompt     业务系统提示词（yml 的 general-agent.system-prompt）
     */
    @Bean
    public ReflectionAgent reflectionAgent(ChatModel chatModel,
                                           ChatMemory chatMemory,
                                           ToolCallback weatherTool,
                                           ToolCallback searchTool,
                                           @Value("${general-agent.max-rounds:15}") int maxRounds,
                                           @Value("${general-agent.reflection.max-rounds:2}") int maxReflectionRounds,
                                           @Value("${general-agent.system-prompt:}") String systemPrompt) {
        return ReflectionAgent.builder()
                .name("reflection-react-agent")
                .chatModel(chatModel)
                .maxRounds(maxRounds)
                .maxReflectionRounds(maxReflectionRounds)
                .tools(weatherTool, searchTool)
                .systemPrompt(systemPrompt)
                // 共用 ChatMemory Bean：与 simpleReactAgent 的会话互通（教程原版为独立记忆）
                .chatMemory(chatMemory)
                .build();
    }

    /**
     * 模块级工具注册中心（生产化改造）：「工具有哪些」与「本次请求带哪些」彻底分离。
     * 当前注册 planExecuteAgent 消费的教程同款工具对（按场景 + 角色门槛声明）：
     * <pre>
     * getWeather → scenarios={plan-demo, general}, 所有人可见
     * search     → scenarios={plan-demo, general}, 需 user/admin 角色（演示权限过滤）
     * </pre>
     * 注意：既有 Function 式 weatherTool/searchTool 暂不走注册中心——searchTool 的
     * callback 名与教程 SearchService 的 @Tool 方法名同为 "search"，注册中心按工具名
     * 唯一索引（生产语义：重名注册应报错），二者并存需先改名；SimpleReactAgent /
     * ReflectionAgent 沿用静态装配，后续接入时直接注入本 Bean 即可。
     */
    @Bean
    public AgentToolRegistry agentToolRegistry(WeatherService weatherService,
                                               SearchService searchService) {
        AgentToolRegistry registry = new AgentToolRegistry();
        // 教程同款 @Tool 工具（planExecuteAgent 演示用）：search 设角色门槛，用于演示权限过滤
        registry.register(ToolCallbacks.from(weatherService)[0], Set.of("plan-demo", "general"), Set.of());
        registry.register(ToolCallbacks.from(searchService)[0], Set.of("plan-demo", "general"), Set.of("user", "admin"));
        return registry;
    }

    /**
     * 手搓 PlanExecuteAgent 单例（教程《实战三：手搓 PlanExecuteAgent》的 Bean 装配）。
     *
     * <p>与前两个 Agent 的装配差异：
     * <ul>
     *   <li><b>工具动态解析（生产化改造）</b>：不再在装配期写死工具数组，而是注入
     *       AgentToolRegistry + 默认查询（plan-demo 场景、user/admin 角色）；
     *       HTTP 端点每次请求还会按 role 参数现场构建 ToolQuery 覆盖默认值——
     *       同一个 Agent 实例对不同请求暴露不同的工具子集；</li>
     *   <li><b>复用同一个 ChatModel 与 ChatMemory Bean</b>：规划/批判/压缩/总结四类
     *       纯思考调用共用硅基流动模型，/plan-agent/call-memory 与其他 Agent 端点
     *       的同 conversationId 会话互通。</li>
     * </ul>
     *
     * <p>除 HTTP 端点外，本模块还提供与教程触发方式一致的 main 方法入口
     * {@link com.ai.generalagent.PlanExecuteAgentDemo}（静态 tools 写法，手动组装、
     * 控制台观察，与教程完全一致）。
     *
     * @param chatModel        硅基流动 ChatModel（自动装配注入）
     * @param chatMemory       对话记忆（与其他 Agent 共用同一 Bean）
     * @param agentToolRegistry 模块级工具注册中心（全量工具在此，按场景+角色过滤）
     * @param maxRounds        最大迭代轮次（yml 的 general-agent.plan.max-rounds，默认 3）
     * @param maxToolRetries   单任务最大重试次数（yml 的 general-agent.plan.max-tool-retries，默认 2）
     * @param contextCharLimit 上下文压缩阈值（yml 的 general-agent.plan.context-char-limit，默认 1000）
     */
    @Bean
    public PlanExecuteAgent planExecuteAgent(ChatModel chatModel,
                                              ChatMemory chatMemory,
                                              AgentToolRegistry agentToolRegistry,
                                              @Value("${general-agent.plan.max-rounds:3}") int maxRounds,
                                              @Value("${general-agent.plan.max-tool-retries:2}") int maxToolRetries,
                                              @Value("${general-agent.plan.context-char-limit:1000}") int contextCharLimit) {
        return PlanExecuteAgent.builder()
                .chatModel(chatModel)
                // ★ 生产化写法：注入注册中心，工具选用下沉到每次请求
                .toolResolver(agentToolRegistry)
                .defaultToolQuery(new ToolQuery("plan-demo", Set.of("user", "admin")))
                .maxRounds(maxRounds)
                .maxToolRetries(maxToolRetries)
                .chatMemory(chatMemory)
                .contextCharLimit(contextCharLimit)
                .build();
    }

    /**
     * HITLReactAgent 单例（教程《实战四：手搓 Human in the Loop》的 Bean 装配）。
     *
     * <p>与教程 main 装配的对应关系（组件完全同款，来源换成容器注入）：
     * <ul>
     *   <li>工具：教程同款 @Tool 工具对（getWeather + search，SearchService 为
     *       哈尔滨 mock 数据）；</li>
     *   <li>HITLAdvisor：拦截名单 Set.of("getWeather", "search")，两个工具都走人工审批；</li>
     *   <li>ChatModel：硅基流动 starter 自动装配（教程为手动 OpenAiChatModel 构建，
     *       HTTP 链路走容器注入，main 链路见 {@link com.ai.generalagent.HITLReactAgentDemo}）。</li>
     * </ul>
     *
     * @param chatModel 硅基流动 ChatModel（自动装配注入）
     * @param maxRounds 最大 ReAct 轮次（yml 的 general-agent.hitl.max-rounds，默认 10；
     *                  HITL 场景轮次要多留些——拒绝审批后模型可能重试，每次重试占一轮）
     */
    @Bean
    public HITLReactAgent hitlReactAgent(ChatModel chatModel,
                                          WeatherService weatherService,
                                          SearchService searchService,
                                          @Value("${general-agent.hitl.max-rounds:10}") int maxRounds) {
        // 拦截 getWeather和search（教程同款拦截名单）
        HITLAdvisor hitlAdvisor = new HITLAdvisor(Set.of("getWeather", "search"));
        return HITLReactAgent.builder()
                .name("HITLReactAgent")
                .chatModel(chatModel)
                .advisors(List.of(hitlAdvisor))
                .tools(List.of(ToolCallbacks.from(weatherService)[0], ToolCallbacks.from(searchService)[0]))
                .maxRounds(maxRounds)
                .build();
    }

}
