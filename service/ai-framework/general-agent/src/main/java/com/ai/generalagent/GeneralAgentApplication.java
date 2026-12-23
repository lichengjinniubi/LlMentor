package com.ai.generalagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * general-agent 模块启动类。
 *
 * <p>本模块的目标：不依赖 Spring AI Alibaba Agent 框架（agent 模块已实践过），
 * 只用原生 Spring AI 的 ChatClient / ChatModel / ToolCallback，
 * 从零手搓一个完整的 ReAct Agent（非流式版），把 ReAct 循环的每一个环节
 * （构建上下文 → 模型决策 → 工具执行 → 观察结果回喂）都摊开在自己写的代码里。
 *
 * <p>大模型走硅基流动的 OpenAI 兼容协议（与 agent 模块同款，
 * 默认免费模型 Qwen/Qwen2.5-7B-Instruct），Key 从 .env 注入。
 */
@SpringBootApplication
public class GeneralAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(GeneralAgentApplication.class, args);
    }

}
