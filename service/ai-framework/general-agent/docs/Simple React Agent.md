# 手搓 ReAct Agent（非流式）—— general-agent 模块

> 对应 LLMentor 教程《实战一：手搓 ReactAgent（非流式）》的代码落地。
> 本模块不依赖任何 Agent 框架，只用原生 Spring AI 从零实现一个完整的 ReAct Agent，
> 目的是把 ReAct 循环的每一个环节摊开在自己写的代码里，彻底消除"黑盒"。

## 1. 本章目标

- 不用 Spring AI Alibaba 的 `ReactAgent`（agent 模块已实践过），只用原生 Spring AI 的
  `ChatClient` + `ChatModel` + `ToolCallback`，手写一个 **SimpleReactAgent（非流式版）**；
- 清楚看到 ReAct 循环里三件事的真实发生位置：
  1. 模型每一轮是如何做决策的；
  2. 工具调用是如何被触发和执行的；
  3. ReAct 循环究竟是由模型驱动，还是由代码驱动（答案：**由代码驱动**，一个 `while (true)` 而已）；
- 走完整个实现后，再去看任何框架化的 ReactAgent 实现（状态图、节点、边），
  本质都只是把手搓的 while 循环换了一种组织方式。

## 2. 整体流程

### 2.1 ReAct 三阶段与代码对应关系

```
用户问题（Query）
      │
      ▼
┌─────────────────────────────────────────────────────────────┐
│ 构建上下文 messages：                                          │
│   历史记忆(ChatMemory) + 框架提示词 + 业务提示词 + 用户问题      │
└─────────────────────────────────────────────────────────────┘
      │
      ▼
┌─ while (true) ───────────── ReAct 主循环 ──────────────────┐
│ ① 轮次检查：round > maxRounds？                               │
│    是 → ensureToolCallsClosed + 收尾指令 → 强制生成最终答案     │
│                                                              │
│ ② 【Reasoning】messages 交给 ChatModel 做一次决策             │
│      │                                                       │
│      ├─ 无 tool_call ──→ 决策分支 A：任务完成                 │
│      │                      写入记忆，返回最终答案（唯一出口）  │
│      │                                                       │
│      └─ 有 tool_call ──→ 决策分支 B：进入 Act 阶段            │
│           ③ 把含 tool_calls 的 AssistantMessage 写回上下文    │
│              （记录行动意图，保证 ReAct 状态连续可回溯）        │
│           ④ 【Act】按名字查找 ToolCallback 并显式执行          │
│           ⑤ 【Observation】结果封装为 ToolResponseMessage     │
│              写回 messages，回到 ②                            │
└──────────────────────────────────────────────────────────────┘
```

| ReAct 阶段 | 对应代码（SimpleReactAgent#callInternal） |
|---|---|
| Reasoning | `chatClient.prompt().messages(messages).call()` |
| Act | `hasToolCalls()` 判断后，遍历 ToolCall 执行 `callback.call(argsJson)` |
| Observation | 工具结果封装为 `ToolResponseMessage` 写回 `messages` |

### 2.2 与 agent 模块（框架版）的关系

| 维度 | agent 模块（框架版） | general-agent 模块（手搓版） |
|---|---|---|
| 编排载体 | Spring AI Alibaba `ReactAgent`（StateGraph 状态图） | 自己写的 `while (true)` |
| 工具执行 | 框架的 AgentToolNode 节点 | 手动遍历 ToolCall 并调用 |
| 循环边界 | 框架内部控制 | 自己检查 maxRounds |
| 大模型 | 硅基流动免费模型（OpenAI 兼容） | 硅基流动（同款，OpenAI 兼容） |
| 适合场景 | 生产、快速搭建 | 学习原理、完全掌控流程 |

## 3. 代码结构

```
ai-framework/general-agent/
├── pom.xml                          # 模块依赖（spring-ai-starter-model-openai 指向硅基流动）
├── .env                             # 本地密钥（SILICONFLOW_API_KEY，已 gitignore，禁止提交）
├── docs/
│   └── Simple React Agent.md        # 本文档
└── src/main/
    ├── resources/application.yml    # 端口 8085、硅基流动模型配置、Agent 可调参数
    └── java/com/ai/generalagent/
        ├── GeneralAgentApplication.java       # 启动类
        ├── agent/
        │   └── SimpleReactAgent.java           # ★ 核心手搓类（框架提示词 + 主循环 + Builder）
        ├── tools/
        │   ├── WeatherQueryTool.java          # 演示工具①：查城市天气（模拟数据）
        │   └── SearchTool.java                 # 演示工具②：关键词搜索（模拟数据）
        ├── config/
        │   └── GeneralAgentConfig.java         # 装配 ChatMemory / 工具回调 / Agent 单例
        └── controller/
            └── SimpleReactAgentController.java # HTTP 测试端点（/react-agent/*）
```

## 4. 为什么这样写（设计理由）

### 4.1 一个 ReAct Agent 工程结构上由什么组成？

结合 ReAct 结构图，一个基础且完整的 ReAct Agent 至少包含：

| 组件 | 代码位置 | 职责 |
|---|---|---|
| Query + Prompt | `REACT_AGENT_SYSTEM_PROMPT` + 用户 `systemPrompt` | 行为约束：定义"怎么调工具、怎么结束" |
| Model | `ChatModel chatModel` | 推理与决策：输出 tool_calls 或最终答案 |
| Tools | `List<ToolCallback> tools` | 执行具体动作 |
| 循环控制 | `maxRounds` + `while (true)` | 防死循环、控制流程边界 |
| 记忆 | `ChatMemory chatMemory` | 跨请求保留会话历史 |

### 4.2 为什么提示词要那样写？

`REACT_AGENT_SYSTEM_PROMPT` 的核心是三条输出契约：

1. **要调工具 → 必须且只能通过 OpenAI ToolCall 字段输出**，禁止在 content 文本里出现
   JSON、函数名、标签等"伪工具调用"——伪调用程序解析不了，只有规范的 tool_calls
   才能被代码识别并执行；
2. **工具结果由系统注入**（ToolResponseMessage），模型只需读取并决定下一步；
3. **本轮无 tool_call = 任务完成信号**，必须输出纯自然语言最终答案——
   这就是 ReAct 循环唯一的正常出口。

另按项目已有实践补充了「工具结果优先」约束：工具返回是唯一事实来源，
模型不得用自身知识质疑、修正工具数据（agent 模块踩过模型用世界知识
覆盖 mock 股价数据的坑）。

两份提示词职责分离：框架提示词定义「怎么调工具」（不随业务变），
用户 systemPrompt 定义「扮演什么角色」（随业务注入，走 Builder/yml 配置）。

### 4.3 ★ 关键配置：internalToolExecutionEnabled(false)

这是整个 SimpleReactAgent 能够成立的**前提条件**，也是本教程最重要的一行代码：

```java
ToolCallingChatOptions toolOptions = ToolCallingChatOptions.builder()
        .toolCallbacks(tools)
        // 关闭 ChatClient 内部的工具自动执行，把行动控制权交给 while 循环
        .internalToolExecutionEnabled(false)
        .build();
```

- **默认行为**：ChatClient 内部具备自动工具调用能力——模型输出 ToolCall 后，
  框架自动完成工具匹配、执行、结果注入并继续后续流程。适合单轮、一次性工具调用，
  前提假设是"工具调用只是模型推理的内部实现细节"。
- **ReAct 并不是这样工作的**：工具调用不再是内部细节，而是 Agent 明确调度的一步行动。
  Agent 需要清楚感知：当前是否进入工具阶段、调用了哪些工具、工具执行完是否继续下一轮推理。
  依赖框架自动执行时，这些关键执行边界全被框架吞掉，Agent 失去流程掌控。
- **一句话总结**：没有它，得到的只是一个"会使用工具的 ChatBot"；
  有了它，Agent 才真正掌握行动控制权，从而具备实现完整 ReAct 循环的能力。

### 4.4 messages 为什么是"状态容器"？

`List<Message> messages` 不仅是聊天记录，还是 Agent 的状态容器，完整保存：

- 历史会话记忆（ChatMemory 加载）
- 框架提示词 + 业务系统提示词（仅新会话注入，防止重复）
- 用户问题（`<question>` 标签包裹，帮助模型区分问题边界）
- 模型每轮的工具决策（含 tool_calls 的 AssistantMessage）
- 工具执行结果（ToolResponseMessage，即 Observation）

它在整个 while 循环中不断被扩展，模型每一轮都能看到自己此前的全部"尝试轨迹"。

### 4.5 为什么执行工具前要先把 AssistantMessage 写回上下文？

模型返回 ToolCall 后，Agent 并不立刻执行工具，而是**先把含 tool_calls 的
AssistantMessage 追加进 messages**。因为 ToolCall 只是模型表达的"行动意图"而非结果，
把意图记录进上下文后，后续推理才能完整感知自己已经做过哪些尝试，
整个 ReAct 状态才是连续、可回溯的。这一步是很多"手搓"版本容易漏掉的关键细节。

### 4.6 踩坑点：ensureToolCallsClosed（OpenAI 规范兼容）

达到 maxRounds 强制收尾时，若上一轮模型刚输出了 tool_calls（还没执行完/不需要执行），
直接追加收尾指令会违反 OpenAI 消息规范——**带 tool_calls 的 AssistantMessage
后面必须紧跟对每个 tool_call_id 的 tool 响应消息**，否则服务端直接拒绝：

```
NonTransientAiException: 400 - {"error":{"message":
  "An assistant message with 'tool_calls' must be followed by tool messages
   responding to each 'tool_call_id'. The following tool_call_ids did not have
   response messages: message[7].role", ...}}
```

处理方式（`ensureToolCallsClosed`）：为每个悬空的 tool_call 补一个空字符串结果的
ToolResponseMessage，再注入"禁止再调工具、基于已有信息直接作答"的收尾指令，
带指令再请求一次模型拿最终答案。

### 4.7 失败为什么要"回喂"而不是中断？

工具未找到（模型幻觉出不存在的工具）、参数超长（>2000 字符拒绝执行）、执行异常，
统一封装为**错误 ToolResponseMessage** 注入上下文（`addErrorToolResponse`）。
失败信息必须让模型"看得到"，它才能在下一轮做出合理决策（换工具、改参数或直接作答）；
直接抛异常中断则把纠错机会也一并丢掉了。

### 4.8 ★ 踩坑实录：inputType(String.class) 生成非法工具 Schema（已修复）

**现象**：最初照教程写 `FunctionToolCallback.builder("weather", new WeatherQueryTool())
.inputType(String.class)`，接口返回 HTTP 200 但响应体为**空**，日志显示模型决策为
`text=[], hasToolCalls=false, toolCalls=[]`——模型输出了"什么都没有"。

**排查过程**：
1. 直连硅基流动（相同的系统提示词 + 手写的工具 schema）→ 模型正常返回 tool_calls，
   排除模型和提示词问题；
2. 临时加日志打印 Spring AI 生成的工具定义，发现 `inputSchema` 是：

```json
{ "$schema": "https://json-schema.org/draft/2020-12/schema", "type": "string" }
```

**根因**：OpenAI 函数调用规范要求 `tools[].function.parameters` 必须是
`type: object` 的 JSON Schema；Spring AI 1.1.0 对 `inputType(String.class)`
生成的是 `type: string` 的**非法 schema**，硅基流动等 OpenAI 兼容端点拿到后
模型无法发起工具调用——再叠加本模块系统提示词里"禁止在 content 中输出工具调用文本"
的硬约束，模型两头堵死，只能输出空内容。

**修复**：工具入参改用 record 类型（字段即参数），生成规范的 object schema：

```java
public record WeatherRequest(@JsonPropertyDescription("城市名称") String city) { }
// 生成的 schema：{"type":"object","properties":{"city":{"type":"string",...}}}
FunctionToolCallback.builder("weather", new WeatherQueryTool())
        .inputType(WeatherQueryTool.WeatherRequest.class)   // 而不是 String.class
```

修复后模型立刻正常发起工具调用（参数形如 `{"city": "北京"}`，Spring AI 自动
反序列化为 record 后传给工具的 apply 方法）。教程原版代码大概率因当时所用
Spring AI 版本/端点差异未暴露此问题，照搬教程代码时需注意。

### 4.9 与教程原版的其他有意差异

1. **最终答案写入记忆**：教程原版在"无工具调用"分支里重复写入了一次用户消息、
   但从未存储最终答案；本实现改为只写一次用户问题 + 把最终 AssistantMessage 写入
   ChatMemory，否则模型在同一会话里"记不住"自己说过什么，记忆链路不完整。
2. **Builder 补静态入口**：`SimpleReactAgent.builder()` 静态方法照教程调用习惯补齐
   （教程代码里直接调用但未展示该方法）。
3. **工具入参用 record**：即 4.8 的踩坑修复，与教程的 `inputType(String.class)` 不同。

其余实现（提示词、主循环结构、maxRounds 语义、参数长度保护、错误回喂）与教程保持一致。

## 5. 涉及的代码文件

| 文件 | 说明 |
|---|---|
| [SimpleReactAgent.java](../src/main/java/com/ai/generalagent/agent/SimpleReactAgent.java) | ★ 核心手搓类：框架提示词、ChatClient 初始化、ReAct 主循环、工具执行、Builder |
| [WeatherQueryTool.java](../src/main/java/com/ai/generalagent/tools/WeatherQueryTool.java) | 演示工具：查城市天气（模拟数据，实现 Function 供 FunctionToolCallback 包装） |
| [SearchTool.java](../src/main/java/com/ai/generalagent/tools/SearchTool.java) | 演示工具：关键词搜索（模拟数据） |
| [GeneralAgentConfig.java](../src/main/java/com/ai/generalagent/config/GeneralAgentConfig.java) | 装配 ChatMemory、两个 ToolCallback、SimpleReactAgent 单例 |
| [SimpleReactAgentController.java](../src/main/java/com/ai/generalagent/controller/SimpleReactAgentController.java) | HTTP 端点：/react-agent/call（无记忆）、/react-agent/call-memory（带记忆） |
| [application.yml](../src/main/resources/application.yml) | 端口 8085、硅基流动模型配置、max-rounds/system-prompt 参数 |
| [pom.xml](../pom.xml) | 模块依赖：spring-ai-starter-model-openai（base-url 指向硅基流动） |

## 6. 大模型配置说明（硅基流动）

本模块使用**硅基流动 SiliconFlow**的大模型（与 agent 模块同款配置），
走 OpenAI 兼容协议，由 `spring-ai-starter-model-openai` 自动装配：

```yaml
spring:
  ai:
    openai:
      base-url: ${SILICONFLOW_BASE_URL:https://api.siliconflow.cn}
      api-key: ${SILICONFLOW_API_KEY:}
      chat:
        options:
          model: ${SILICONFLOW_MODEL:Qwen/Qwen2.5-7B-Instruct}
```

- starter 默认拼接 `/v1/chat/completions` 路径，与 base-url 组合后正好是
  硅基流动的聊天补全端点，无需修改 completions-path；
- 默认模型为免费档 `Qwen/Qwen2.5-7B-Instruct`（支持 function call），
  agent 模块已实测该模型可完整跑通 ReAct 循环 + 工具调用 + 记忆链路；
  但相比 qwen-plus 等更强模型，多工具编排的遵从性偏弱（见已知限制）；
- API Key 通过 `.env`（service 根目录与 ai-framework/general-agent/ 各一份，均被
  .gitignore 忽略）的 `SILICONFLOW_API_KEY` 注入，**禁止硬编码进源码或提交到 Git**；
- 如需更换模型（如 Qwen/Qwen2.5-72B-Instruct），改 `.env` 里的 `SILICONFLOW_MODEL`
  即可，无需改代码。

## 7. 怎么使用

### 7.1 前置条件

1. 本地 `service/.env` 或 `ai-framework/general-agent/.env` 中配置了有效的
   `SILICONFLOW_API_KEY`（硅基流动账号可正常调用免费模型）；
2. JDK 17+（项目要求 Java 17，本机用 JDK 21 编译验证通过）。

### 7.2 启动应用

```bash
cd /Users/momo/AILearn/LLMentor/LlMentor/service
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./mvnw -pl ai-framework/general-agent spring-boot:run
```

启动成功后服务监听 **8085** 端口。

### 7.3 接口一览

| 端点 | 方法 | 参数 | 说明 |
|---|---|---|---|
| `/react-agent/call` | GET | `question`（可选，有默认值） | 无记忆调用，走完整 ReAct 循环 |
| `/react-agent/call-memory` | GET | `conversationId`（必填）、`question`（有默认值） | 带记忆调用，同一会话记住历史 |

### 7.4 验证步骤与实测结果（2026-12-15，全部通过）

#### 测试一：多工具多轮编排（无记忆）——✅ 通过

请求：

```bash
curl "http://localhost:8085/react-agent/call?question=请你根据北京今天的天气、未来七天的天气趋势、以及上海今天的天气，并搜索北京天气的预警情况，生成一份不少于600字的综合分析报告。"
```

实测过程（控制台日志，三个工具调用由模型在第 1 轮一次性并行发起，forEach 全部执行）：

```
=== ReAct round 1 模型决策：text=[], hasToolCalls=true, toolCalls=[weather({"city": "北京"}), weather({"city": "上海"}), search({"query": "北京天气预警"})]
SimpleReactAgent call tool, toolName: weather, argsJson: {"city": "北京"}
SimpleReactAgent call tool, toolName: weather, argsJson: {"city": "上海"}
SimpleReactAgent call tool, toolName: search, argsJson: {"query": "北京天气预警"}
=== ReAct round 2 模型决策：text=[（完整报告正文）], hasToolCalls=false, toolCalls=[]
```

实测结果：HTTP 200，耗时 28 秒，返回 2538 字（>600 要求）的结构化分析报告
（标题《北京与上海今日及未来七天天气综合分析报告》，分城市分节，正确引用了
两个天气工具和预警搜索工具返回的全部 mock 数据）。符合预期。

#### 测试二：历史记忆链路 ——✅ 通过

| 步骤 | 请求 | 实测返回 | 是否符合预期 |
|---|---|---|---|
| ① 告诉名字 | `GET /react-agent/call-memory?conversationId=123&question=我的名字叫bigchui` | "从您的自我介绍中，我们知道您的名字是bigchui……" | ✅ 正常回复 |
| ② 同会话追问 | `GET /react-agent/call-memory?conversationId=123&question=我的名字是什么？` | "您的名字是bigchui。" | ✅ 记忆生效 |
| ③ 换会话追问 | `GET /react-agent/call-memory?conversationId=456&question=我的名字是什么？` | "……我无法获取这类私人信息" | ✅ 会话隔离正常 |

#### 测试三：强制收尾兜底 ——✅ 通过

启动时设 `GENERAL_AGENT_MAX_ROUNDS=1`（或临时改 `general-agent.max-rounds` 为 1），
再发测试一的默认请求。

实测结果：日志出现 `=== 达到 maxRounds（1），强制生成最终答案 ===`，
HTTP 200，**未出现 400 错误**（ensureToolCallsClosed 兜底生效），返回基于第 1 轮
已获取的天气/预警数据的"尽力而为"版报告（信息来源标注清楚）。符合预期。
测试完恢复默认值 15。

#### 附：单工具最小场景（开发期自测）——✅ 通过

请求 `GET /react-agent/call?question=北京今天天气怎么样`：第 1 轮模型决策调
weather 工具 → 结果回喂 → 第 2 轮输出基于 mock 数据的天气描述（两轮模型调用，
耗时 3.8 秒），全文与工具返回数据一致，无捏造。符合预期。

## 8. 已知限制

1. **非流式**：整个 ReAct 循环跑完才一次性返回，长任务体感等待时间长；
   流式版（教程"实战一：手搓 ReactAgent（流式）"）不在本模块范围；
2. **记忆是对话级短记忆**：`MessageWindowChatMemory` 只保留最近 20 条且存于内存，
   应用重启即失效；持久化记忆可参考 agent 模块的 MysqlSaver 方案；
3. **工具数据是模拟的**：天气/搜索工具返回写死的 mock 数据，专为稳定演示 ReAct
   多轮循环设计，不支持真实城市/关键词（但工具参数本身是 record 强类型、
   schema 合法，参数反序列化由 Spring AI 自动完成）；
4. **maxRounds 收尾依赖模型遵从**：收尾指令禁止再调工具，但极端情况下模型仍可能
   输出 tool_call（此时该轮响应不再进入循环，直接作为答案返回，不会死循环）；
5. **单 Agent 单轮次串行**：不支持并行工具调用调度、多智能体协作——
   这些在 agent 模块（框架版）与后续教程模块中展开；
6. **免费 7B 模型遵从性偏弱**：默认模型 Qwen/Qwen2.5-7B-Instruct 可跑通完整
   ReAct 循环（本模块与 agent 模块均已实测），但面对"多工具 + 长报告"类复杂任务时，
   工具编排的稳定性弱于 qwen-plus 等更强模型；如遇工具调用不符合预期，
   可在 `.env` 把 `SILICONFLOW_MODEL` 换成更强的模型再测。
