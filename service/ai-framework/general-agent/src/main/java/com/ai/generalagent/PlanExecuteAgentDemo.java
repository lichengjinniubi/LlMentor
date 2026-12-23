package com.ai.generalagent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import com.ai.generalagent.agent.PlanExecuteAgent;
import com.ai.generalagent.tools.SearchService;
import com.ai.generalagent.tools.WeatherService;

/**
 * PlanExecuteAgent 的 main 方法触发入口（与教程《实战三：手搓 PlanExecuteAgent》
 * 效果演示的触发方式完全一致：手动组装 ChatModel → 工具 → 记忆 → Agent，
 * 然后 agent.call(复杂任务) 在控制台观察完整的多轮迭代日志）。
 *
 * <p>与教程原版的唯一差异（工程约束所致）：
 * <ul>
 *   <li>大模型端点：教程用百炼 DashScope 兼容模式，本模块统一用硅基流动
 *       （OpenAI 兼容协议，starter 默认的 /v1/chat/completions 路径即其端点）；</li>
 *   <li>API Key：教程原版写死在代码里，本实现按项目硬约束改为
 *       「环境变量 SILICONFLOW_API_KEY 优先，其次解析 .env 文件」注入，禁止硬编码；</li>
 *   <li>模型与参数（qwen 系列、maxTokens=3000、maxRounds=3、maxToolRetries=2、
 *       contextCharLimit=1000）与教程保持一致，方便对比执行日志。</li>
 * </ul>
 *
 * <p>运行方式：IDEA 中直接运行本类的 main 方法（模块目录与项目根目录下的 .env
 * 都能被自动解析），或命令行：
 * <pre>
 * export JAVA_HOME=$(/usr/libexec/java_home -v 21)
 * ./mvnw -pl ai-framework/general-agent exec:java -Dexec.mainClass=com.ai.generalagent.PlanExecuteAgentDemo
 * </pre>
 */
public class PlanExecuteAgentDemo {

    public static void main(String[] args) {
        // 硅基流动（OpenAI 兼容协议）端点；换成百炼则是
        // https://dashscope.aliyuncs.com/compatible-mode/
        String baseUrl = "https://api.siliconflow.cn";
        // 敏感配置只能从环境变量 / .env 注入，禁止硬编码进源码
        String apiKey = resolveApiKey();
        String modelName = "Qwen/Qwen2.5-7B-Instruct";

        OpenAiChatOptions opts = new OpenAiChatOptions();
        opts.setModel(modelName);
        opts.setMaxTokens(3000);
        opts.setTemperature(0.7);

        ChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(OpenAiApi.builder()
                        .baseUrl(baseUrl)
                        .apiKey(new SimpleApiKey(apiKey))
                        .build())
                .defaultOptions(opts)
                .build();

        ToolCallback[] toolCallbacks = ToolCallbacks.from(new WeatherService(), new SearchService());

        ChatMemory chatMemory = MessageWindowChatMemory.builder().maxMessages(20).build();

        PlanExecuteAgent agent = PlanExecuteAgent.builder()
                .chatModel(chatModel)
                .tools(toolCallbacks)
                .maxRounds(3)
                .maxToolRetries(2)
                .chatMemory(chatMemory)
                .contextCharLimit(1000).build();

        String result = agent.call("""
                请你先查询北京今天的天气，搜索本周末北京天气的预警情况，并基于本周末北京的天气预警情况，搜索北京本周末适合旅游打卡的景点有哪些，最终生成一份不少于 600 字的综合分析报告。
                """);

        System.out.println("\n===== FINAL ANSWER =====");
        System.out.println(result);
    }

    /**
     * 解析硅基流动 API Key：环境变量 SILICONFLOW_API_KEY 优先；
     * 未设置时按顺序解析「当前工作目录 / 上级目录」下的 .env 文件
     * （IDEA 运行 main 的工作目录即模块目录 ai-framework/general-agent，
     * 该目录与项目根目录 service 下各有一份被 gitignore 的 .env）。
     */
    private static String resolveApiKey() {
        String key = System.getenv("SILICONFLOW_API_KEY");
        if (key != null && !key.isBlank()) {
            return key;
        }
        List<Path> candidates = List.of(
                Path.of(".env"),
                Path.of("..", ".env")
        );
        try {
            for (Path path : candidates) {
                if (Files.isRegularFile(path)) {
                    for (String line : Files.readAllLines(path)) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("SILICONFLOW_API_KEY=")) {
                            String value = trimmed.substring("SILICONFLOW_API_KEY=".length()).trim();
                            if (!value.isBlank()) {
                                return value;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 读取失败交给下面的显式报错
        }
        throw new IllegalStateException(
                "未找到 SILICONFLOW_API_KEY：请设置环境变量，或在 ai-framework/general-agent/.env、service/.env 中配置");
    }
}
