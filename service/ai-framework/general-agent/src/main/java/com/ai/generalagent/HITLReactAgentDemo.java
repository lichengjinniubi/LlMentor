package com.ai.generalagent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Scanner;
import java.util.Set;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import com.ai.generalagent.agent.hitl.AgentFinished;
import com.ai.generalagent.agent.hitl.AgentInterrupted;
import com.ai.generalagent.agent.hitl.AgentResult;
import com.ai.generalagent.agent.hitl.HITLAdvisor;
import com.ai.generalagent.agent.hitl.HITLReactAgent;
import com.ai.generalagent.agent.hitl.PendingToolCall;
import com.ai.generalagent.tools.SearchService;
import com.ai.generalagent.tools.WeatherService;

/**
 * HITLReactAgent 的 main 方法触发入口（与教程《实战四：手搓 Human in the Loop》
 * 效果演示的触发方式完全一致：手动组装 ChatModel → 工具 → HITLAdvisor → Agent，
 * 调用后在控制台交互式完成人工审批）。
 *
 * <p>与教程的三处适配（其余逐字对齐）：
 * <ul>
 *   <li>大模型后端切换为硅基流动：baseUrl/model 从环境变量或 .env 解析；</li>
 *   <li>API Key 从环境变量 SILICONFLOW_API_KEY 优先解析，禁止硬编码；</li>
 *   <li>模型参数（maxTokens=3000、temperature=0.7）与教程保持一致。</li>
 * </ul>
 *
 * <p>运行方式：IDEA 中直接运行本类的 main 方法（模块目录与项目根目录下的 .env
 * 都能被自动解析），或命令行：
 * <pre>
 * export JAVA_HOME=$(/usr/libexec/java_home -v 21)
 * ./mvnw -pl ai-framework/general-agent exec:java -Dexec.mainClass=com.ai.generalagent.HITLReactAgentDemo
 * </pre>
 * 运行后控制台会在每次 HITL 中断时打印待审批工具，输入「同意」或「拒绝」回车继续。
 */
public class HITLReactAgentDemo {

    public static void main(String[] args) {
        String baseUrl = System.getenv().getOrDefault("SILICONFLOW_BASE_URL", "https://api.siliconflow.cn");
        String apiKey = resolveApiKey();
        String modelName = System.getenv().getOrDefault("SILICONFLOW_MODEL", "Qwen/Qwen2.5-7B-Instruct");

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

        // 拦截 getWeather和search
        HITLAdvisor hitlAdvisor = new HITLAdvisor(Set.of("getWeather", "search"));

        HITLReactAgent agent = HITLReactAgent.builder()
                .name("HITLReactAgent")
                .chatModel(chatModel)
                .advisors(List.of(hitlAdvisor))
                .tools(Arrays.stream(toolCallbacks).toList())
                .build();

        // 第一次 call
        AgentResult result = agent.call("北京今天的天气如何？并搜索下北京有什么好吃的饭店？基于以上的结果，搜索下，上海如何去这个好吃的饭店，上海");

        // 多次 HITL 处理
        while (result instanceof AgentInterrupted interrupted) {

            System.out.println("===== HITL 中断 =====");

            for (PendingToolCall tc : interrupted.pendingToolCalls()) {
                System.out.println("=================== 需要用户审批的工具： =================");
                System.out.println("工具: " + tc.name());
                System.out.println("参数: " + tc.arguments());
            }
            System.out.println("=================== 以上工具需要用户审批 ===================");

            // 模拟人工审批
            List<PendingToolCall> feedbacks = new ArrayList<>();
            List<PendingToolCall> pendingToolCalls = interrupted.pendingToolCalls();
            for (PendingToolCall tc : pendingToolCalls) {
                System.out.println("请输入审批结果（同意/拒绝）：");
                Scanner scanner = new Scanner(System.in);
                String approval = scanner.nextLine();
                if (approval.equalsIgnoreCase("同意")) {
                    feedbacks.add(tc.approve());
                } else {
                    feedbacks.add(tc.reject("用户拒绝使用"));
                }
            }

            // 再次发起调用
            result = agent.resume(interrupted, feedbacks);
        }

        if (result instanceof AgentFinished finished) {
            System.out.println("===== 最终结果 =====");
            System.out.println(finished.content());
        }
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
                    String content = Files.readString(path);
                    for (String line : content.split("\n")) {
                        line = line.strip();
                        if (line.startsWith("SILICONFLOW_API_KEY=")) {
                            return line.substring("SILICONFLOW_API_KEY=".length()).strip();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 落到下面的异常提示
        }
        throw new IllegalStateException("未找到 SILICONFLOW_API_KEY：请设置环境变量或在 .env 中配置");
    }
}
