package com.ai.generalagent.tools.registry;

import java.util.Set;

/**
 * 一次请求的工具查询条件：属于哪个 Agent 场景 + 发起用户的角色集合。
 *
 * <p>作为 {@link ToolResolver#resolve(ToolQuery)} 的入参，把「本次请求能看见哪些工具」
 * 的决定因素显式化为两个维度：
 * <ul>
 *   <li>{@code scenario}——Agent 场景（如 plan-demo / react / research），圈定工具大类；</li>
 *   <li>{@code roles}——发起用户的角色，工具可见性即权限边界。</li>
 * </ul>
 */
public record ToolQuery(String scenario, Set<String> roles) {

    public ToolQuery {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }
}
