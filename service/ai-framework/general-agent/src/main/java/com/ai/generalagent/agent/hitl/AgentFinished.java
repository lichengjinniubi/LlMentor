package com.ai.generalagent.agent.hitl;

/**
 * Agent 正常完成的结果（教程同款代码）：content 即最终回答文本。
 */
public record AgentFinished(String content) implements AgentResult {
}
