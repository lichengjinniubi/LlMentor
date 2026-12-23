# Simple HumanInTheLoop Agent（实战四：手搓 Human in the Loop）

> 来源教程：《LLMentor》Agent 篇《✅实战四：手搓 Human in the Loop》
> 落点模块：`ai-framework/general-agent`（端口 8085）
> 配套测试文档：[Simple HumanInTheLoop Agent 测试.md](./Simple%20HumanInTheLoop%20Agent%20测试.md)
> 完成日期：2026-12-22

## 1. 一句话概括

在 SimpleReactAgent 的 ReAct 循环之上，通过一个 `CallAdvisor` 拦截模型的工具调用，
把「需要审批的工具」挂起为**中断**，由人类审批（同意/拒绝）后从检查点恢复执行——
实现 Human-in-the-Loop（HITL）闭环。

## 2. 整体流程

```
call(question)
   │ 构建 messages + HITLState（会话审批状态）→ run()
   ▼
┌─────────────── run() while 轮次循环 ───────────────┐
│  ChatClient 调用（Advisor 链上挂 HITLAdvisor）        │
│      │                                             │
│      ▼                                             │
│  HITLAdvisor.adviseCall 审查 tool_calls：            │
│   ① 不在拦截名单           → nonInterceptTools 放行  │
│   ② 名单内但会话已审批过     → nonInterceptTools 放行  │
│   ③ 其余                   → pending 挂起            │
│      │                                             │
│      ▼                                             │
│  pending 非空 → context 写入 HITL_REQUIRED           │
│   run() 识别 → 先立即执行放行工具 → 返回               │
│   AgentInterrupted(pending, 检查点messages, context) │
└────────────────────────────────────────────────────┘
   │                                      │
   ▼ 无拦截                                ▼ 被拦截（中断）
模型不再调工具 → AgentFinished        人类审批（approve/reject）
                                        │
                                        ▼
                              resume(feedbacks)
                              回填审批结果 → 继续主循环 run()
                              （同名工具已审批 → 后续自动放行）
```

与官方 `InterruptionMetadata` 流程的对应关系：`AgentInterrupted` 是手写的简化版
中断元数据，职责等价（待审批工具 + 恢复现场），区别是不做持久化（进程内存活）。

## 3. 设计理由

| 设计点 | 理由 |
|---|---|
| 审批逻辑做成 `CallAdvisor` | Advisor 由框架在 ChatClient 调用链上自动回调（控制反转），审批与 ReAct 循环解耦；换 Agent 实现也能复用同一套审批（与 ReflectionAdvisor 同哲学） |
| `HITLState` 双维度去重 | toolCallId 防同一次中断重复消费；工具名级「会话内一次审批」避免每次调用都打断用户 |
| `AgentResult` sealed 接口 | 编译器保证结果只有 Finished/Interrupted 两种形态，调用方 pattern match 穷尽处理 |
| `internalToolExecutionEnabled(false)` | 工具执行控制权交给手写循环，HITL「先拦截后执行」才成立（SimpleReactAgent 同款前提） |
| 中断携带完整检查点 | checkpointMessages + context 回传，resume 无缝续接上下文，不丢任何一轮信息 |
| 非拦截工具立即执行 | 一次中断里只有部分工具需审批时，其余工具不必陪等（教程同款细节） |
| record 不可变的 PendingToolCall | 审批决策返回新实例而非改原对象，「中断态」与「决策态」是两个值对象 |

## 4. 涉及文件

| 文件 | 说明 |
|---|---|
| [HITLState.java](../src/main/java/com/ai/generalagent/agent/hitl/HITLState.java) | ★ 新增：会话审批状态（consumedToolCallIds + approvedToolNames 双去重集合） |
| [PendingToolCall.java](../src/main/java/com/ai/generalagent/agent/hitl/PendingToolCall.java) | ★ 新增：一次待审批的工具调用（record + approve()/reject() 决策副本） |
| [HITLAdvisor.java](../src/main/java/com/ai/generalagent/agent/hitl/HITLAdvisor.java) | ★ 新增：HITL 核心拦截器（CallAdvisor，三规则分流 tool_calls） |
| [AgentResult.java](../src/main/java/com/ai/generalagent/agent/hitl/AgentResult.java) | ★ 新增：sealed 接口（permits AgentFinished, AgentInterrupted） |
| [AgentFinished.java](../src/main/java/com/ai/generalagent/agent/hitl/AgentFinished.java) | ★ 新增：完成结果（content） |
| [AgentInterrupted.java](../src/main/java/com/ai/generalagent/agent/hitl/AgentInterrupted.java) | ★ 新增：中断结果（pendingToolCalls + checkpointMessages + context） |
| [HITLReactAgent.java](../src/main/java/com/ai/generalagent/agent/hitl/HITLReactAgent.java) | ★ 新增：支持 HITL 的 ReAct Agent（call/run/resume/findTool + Builder） |
| [HITLReactAgentDemo.java](../src/main/java/com/ai/generalagent/HITLReactAgentDemo.java) | ★ 新增：main 方法触发入口（教程同款 Scanner 交互式审批） |
| [HitlAgentController.java](../src/main/java/com/ai/generalagent/controller/HitlAgentController.java) | ★ 新增：HTTP 端点（/hitl-agent/call、/hitl-agent/resume GET+POST） |
| [GeneralAgentConfig.java](../src/main/java/com/ai/generalagent/config/GeneralAgentConfig.java) | 修改：新增 hitlReactAgent Bean 装配 |

工具复用既有教程同款 @Tool 工具对（WeatherService / SearchService，search 为
哈尔滨 mock 数据），未新增工具代码。

## 5. 与教程的差异

| 项 | 教程 | 本工程 | 说明 |
|---|---|---|---|
| 大模型 | 百炼 qwen-plus（baseUrl/Key 硬编码在 main） | 硅基流动（env/.env 注入） | Key 硬编码违反项目硬约束 |
| 代码组织 | 方法片段（call/run/resume 分散在正文） | 完整类 HITLReactAgent + Builder | 补齐可编译的类骨架，方法体逐字保留 |
| AgentResult 组织 | 三类型写在同一代码块 | 三个独立文件（sealed + 2 record） | Java 一文件一 public 类的工程规范 |
| 触发方式 | main + Scanner 人工审批 | 双轨：main（同款 Scanner）+ HTTP 端点 | HTTP 需要服务端保存中断现场 |
| REACT_AGENT_SYSTEM_PROMPT | 未展示内容 | 复用 SimpleReactAgent 的同名提示词 | 保持模块内 ReAct 契约一致 |
| findTool/maxRounds 等辅助 | 未展示 | 按实战一惯例补齐 | maxRounds 默认 10（HITL 场景轮次要留足） |

## 6. 使用方法

### 6.1 main 方法触发（教程同款，交互式）

IDEA 运行 `HITLReactAgentDemo`（或 `./mvnw -pl ai-framework/general-agent exec:java -Dexec.mainClass=com.ai.generalagent.HITLReactAgentDemo`）。
控制台在每次中断时打印待审批工具与参数，输入「同意」/「拒绝」回车继续，直到输出最终结果。

### 6.2 HTTP 触发（测试推荐）

```
# 1. 发起调用（被拦截返回 sessionId + 待审批工具）
curl -G "http://localhost:8085/hitl-agent/call" \
     --data-urlencode "question=北京今天的天气如何？并搜索下北京有什么好吃的饭店"

# 2a. 统一决策恢复
curl -G "http://localhost:8085/hitl-agent/resume" \
     --data-urlencode "sessionId=<上一步返回>" \
     --data-urlencode "decision=approve"

# 2b. 逐工具决策恢复
curl -X POST "http://localhost:8085/hitl-agent/resume?sessionId=<上一步返回>" \
     -H "Content-Type: application/json" \
     -d '[{"toolCallId":"...","decision":"approve"},{"toolCallId":"...","decision":"reject","reason":"不需要"}]'
```

`decision=reject` 时 reason 会作为「工具执行结果」回传给模型——模型据此放弃该工具
直接作答，而不是报错。

## 7. 测试设计（详细用例见测试文档）

4 条端到端用例覆盖 HITL 全部分支：

| 用例 | 请求 | 预期 | 判定要点 |
|---|---|---|---|
| T1 中断 | GET /hitl-agent/call | status=INTERRUPTED，pendingToolCalls 含 getWeather+search | 服务端日志出现 `[HITLAdvisor] 拦截 2 个` |
| T2 同意恢复 | GET /resume decision=approve | FINISHED，且恢复轮里模型再次调 search 时**不再中断** | 日志出现 `审批结果回填: getWeather(APPROVED)`；后续 `执行工具: search(...)` 无二次中断（会话内一次审批生效） |
| T3 拒绝恢复 | GET /resume decision=reject | FINISHED，模型基于"用户拒绝"放弃工具直接作答 | 回答含"您没有执行搜索命令"类表述；工具结果为拒绝文案 |
| T4 混合决策 | POST /resume（approve getWeather + reject search） | FINISHED，天气数据来自真实工具、饭店部分来自模型直答 | 日志同时出现 APPROVED 回填与 REJECTED 回填 |

## 8. 已知限制

1. **中断现场不持久化**：AgentInterrupted 存在 Controller 的 ConcurrentHashMap，
   重启即丢（生产应落库/Redis，语义对应官方 MysqlSaver 持久化中断）；
2. **审批界面是 HTTP JSON**：无 UI，用 curl/接口工具模拟人类决策；
3. **EDIT 决策未实现**：教程对「同意和编辑简单处理」，本工程 EDIT 视同 APPROVE；
4. **拒绝后的重试**：被拒工具名不标记已审批，模型若坚持重试会再次中断
   （每次重试占一轮，maxRounds=10 兜底强制收尾）——实测 7B 模型接受拒绝后直接作答；
5. **免费 7B 模型的工具遵从性**：偶发把工具调用写成普通文本（伪 ToolCall），
   需换更强模型或加提示词约束；工具 schema 必须通过
   `options.toolCallbacks + defaultToolCallbacks` 双重注册下发，漏挂时模型
   看不到任何工具（本次开发实测踩坑，见测试文档 T0）。
