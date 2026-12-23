package com.ai.generalagent.agent.hitl;

import java.util.List;
import java.util.Map;

/**
 * Agent 一次调用的最终结果（教程同款代码，sealed 密封接口限定只有 2 个实现类）。
 *
 * <p>sealed + permits 是 HITL 结果建模的关键：调用方拿到 AgentResult 后
 * 只需处理「完成」与「中断」两种形态，编译器保证没有第三种可能——
 * pattern match 穷尽所有分支，新增形态必须显式改这里。
 */
public sealed interface AgentResult permits AgentFinished, AgentInterrupted {
}
