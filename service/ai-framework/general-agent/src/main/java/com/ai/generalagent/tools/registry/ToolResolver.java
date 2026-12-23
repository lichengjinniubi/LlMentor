package com.ai.generalagent.tools.registry;

import java.util.List;

import org.springframework.ai.tool.ToolCallback;

/**
 * 工具解析器（函数式接口）：生产化工具加载的核心抽象。
 *
 * <p><b>解决什么问题</b>：教程/demo 写法在 Bean 构建期把固定的工具数组塞给 Agent
 * （{@code ToolCallbacks.from(new WeatherService(), new SearchService())}），
 * 把「本该运行时决定的事」提到了编译期。生产级语义是：
 * <ul>
 *   <li><b>工具的存在</b>——全量放在工具注册中心（AgentToolRegistry），随业务动态增删；</li>
 *   <li><b>工具的选用</b>——每次请求按 {@link ToolQuery}（场景 + 角色）现场过滤出小子集。</li>
 * </ul>
 *
 * <p>Agent 类只依赖本接口而非具体注册中心实现：解析逻辑（查库、查 MCP Server、
 * 查配置中心）可以随时替换，Agent 代码零改动——与「ChatModelProvider 绕开
 * 单例固化」是同一套依赖倒置思路。
 */
@FunctionalInterface
public interface ToolResolver {

    /**
     * 解析本次请求可见的工具子集。
     *
     * @param query 本次请求的工具查询条件（场景 + 角色权限），不允许为 null
     * @return 本次请求可注入 tools 字段的工具回调列表（实现应保证不可变）
     */
    List<ToolCallback> resolve(ToolQuery query);
}
