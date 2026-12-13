package com.ai.agent.tools;

import java.util.List;
import java.util.Map;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * HITL（Human in the Loop）演示用的高风险工具集。
 *
 * <p>HITL 的典型场景是「高风险工具调用」：写文件、执行 SQL、调用外部系统接口等。
 * 这类操作一旦执行成本或影响面较大，不适合完全由模型自动决定，必须经过人工审批。
 * 因此本工具集刻意按风险等级分成两类（与 {@link StockTools} 的查询类工具相反）：
 * <ul>
 *   <li>{@code execute_sql} / {@code write_file} —— 高风险写操作，
 *       会在 {@code HumanInTheLoopHook} 中通过 {@code approvalOn} 声明为受控工具；</li>
 *   <li>{@code read_data} —— 只读查询，不声明审批，用于对照：
 *       同一个 Agent 里，受控工具会被中断等待人工确认，非受控工具直接放行执行。</li>
 * </ul>
 *
 * <p>工具均为 mock 实现（不真正动库、不动文件系统），返回值即约定好的「唯一事实来源」。
 */
public class HitlTools {

    /**
     * 高风险：执行 SQL（mock）。
     * 声明为受控工具后，模型生成的调用请求只会在内存里被拦截并送人工审批，
     * 批准前本方法体永远不会被执行。
     */
    @Tool(name = "execute_sql", description = "在业务数据库上执行SQL语句（高风险操作，需要人工审批）")
    public String executeSql(@ToolParam(description = "要执行的完整SQL语句") String sql) {
        System.out.println("execute_sql 真正执行（说明已获人工批准）: " + sql);
        // mock：假定删除了 128 条过期记录
        return "SQL 执行成功，影响 128 行";
    }

    /**
     * 高风险：写文件（mock）。
     */
    @Tool(name = "write_file", description = "把内容写入指定文件（高风险操作，需要人工审批）")
    public String writeFile(@ToolParam(description = "目标文件路径") String path,
            @ToolParam(description = "要写入的文件内容") String content) {
        System.out.println("write_file 真正执行（说明已获人工批准）: path=" + path);
        return "文件写入成功: " + path;
    }

    /**
     * 只读：查询数据（mock），不声明审批，作为非受控工具的对照。
     */
    @Tool(name = "read_data", description = "只读查询业务数据，无副作用，无需人工审批")
    public List<Map<String, Object>> readData(@ToolParam(description = "要查询的表名") String table) {
        System.out.println("read_data 执行: " + table);
        return List.of(
                Map.of("id", 1, "name", "过期记录A", "created_at", "2026-11-01"),
                Map.of("id", 2, "name", "过期记录B", "created_at", "2026-11-20"));
    }
}
