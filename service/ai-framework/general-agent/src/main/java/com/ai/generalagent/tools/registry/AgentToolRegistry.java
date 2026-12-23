package com.ai.generalagent.tools.registry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.tool.ToolCallback;

/**
 * 模块级工具注册中心：生产化工具加载的「注册 + 发现 + 过滤」三合一实现。
 *
 * <p><b>与教程写法的关系</b>：教程在 Agent 装配处写死工具数组；本类把「工具有哪些」
 * 收敛到一个注册中心（生产上对应数据库表 / MCP Server 发现 / 配置中心），
 * 把「本次请求带哪些」变成每次请求的过滤函数：
 * <pre>
 * 工具注册中心（全量，随业务动态增删）
 *      │  每次请求到达时
 *      ▼
 * resolve(ToolQuery) = f(场景, 角色权限) → 本次可见的小子集（通常 3~10 个）
 *      │
 *      ▼
 * 渲染成 JSON Schema 注入本次请求的 tools 字段（下一请求可能就是另一个子集）
 * </pre>
 *
 * <p><b>为什么不能全量塞给模型</b>（也是本过滤器存在的理由）：
 * ① 工具太多会稀释模型的选择准确率（相似 schema 互相干扰，甚至幻觉出未注册工具名）；
 * ② tools 字段每轮 ReAct 循环都重复计费，schema 堆积比对话本身还贵；
 * ③ 工具可见性本身就是权限边界——用户没权限的工具不应该让模型「看见」。
 *
 * <p><b>过滤语义</b>：工具可见 = 声明的场景命中请求场景，且
 * requiredRoles 为空（所有人可用）或与请求角色有交集。
 */
@Slf4j
public class AgentToolRegistry implements ToolResolver {

    /** 全量注册表：工具名 → 注册元数据（生产上这是一张表，这里用内存 Map 演示） */
    private final Map<String, ToolRegistration> registrations = new ConcurrentHashMap<>();

    /**
     * 注册一个工具：生产化语义里这是「工具提供方」的动作（上线一个新工具 = 一次注册），
     * Agent 进程无需重启、无需改代码。
     *
     * @param callback      工具回调（@Tool 注解工具经 ToolCallbacks.from 包装，或 FunctionToolCallback）
     * @param scenarios     声明可用的 Agent 场景（如 plan-demo / react / research）
     * @param requiredRoles 调用所需角色，空集合 = 所有角色可见
     */
    public void register(ToolCallback callback, Set<String> scenarios, Set<String> requiredRoles) {
        String name = callback.getToolDefinition().name();
        // 生产语义：注册中心按工具名唯一索引，重名注册直接拒绝
        // （本模块实测踩坑：教程 SearchService 的 @Tool 方法名与 Function 式 searchTool
        //   的 callback 名同为 "search"，Map 键冲突会静默覆盖后注册者）
        if (registrations.containsKey(name)) {
            throw new IllegalStateException("工具重名注册: " + name + "（注册中心要求工具名全局唯一）");
        }
        ToolRegistration registration = new ToolRegistration(callback, Set.copyOf(scenarios), Set.copyOf(requiredRoles));
        registrations.put(name, registration);
        log.info("[ToolRegistry] 注册工具: name={}, scenarios={}, requiredRoles={}",
                name, scenarios, requiredRoles);
    }

    /**
     * 每次请求的工具解析（本类的核心动作）：场景 + 角色双重过滤。
     *
     * <p>过滤规则：
     * <ol>
     *   <li>场景必须命中：工具声明 scenarios 包含 query.scenario 才参与候选；</li>
     *   <li>角色校验：工具 requiredRoles 为空 = 所有角色可见；
     *       非空则与 query.roles 有交集才可见（可见性即权限边界）。</li>
     * </ol>
     * 返回不可变列表——调用方只读，子集由注册中心单方面决定。
     */
    @Override
    public List<ToolCallback> resolve(ToolQuery query) {
        List<ToolCallback> resolved = registrations.values().stream()
                .filter(reg -> reg.scenarios().contains(query.scenario()))
                .filter(reg -> reg.requiredRoles().isEmpty()
                        || reg.requiredRoles().stream().anyMatch(query.roles()::contains))
                .map(ToolRegistration::callback)
                .toList();
        log.info("[ToolRegistry] 解析本次请求工具: scenario={}, roles={} → 可见工具={}（全量 {} 个中筛出 {} 个）",
                query.scenario(), query.roles(),
                resolved.stream().map(t -> t.getToolDefinition().name()).toList(),
                registrations.size(), resolved.size());
        return Collections.unmodifiableList(resolved);
    }

    /** 当前注册的工具总数（观测用） */
    public int size() {
        return registrations.size();
    }

    /**
     * 注册元数据：工具回调 + 可用场景 + 角色门槛。
     */
    record ToolRegistration(ToolCallback callback, Set<String> scenarios, Set<String> requiredRoles) {
    }
}
