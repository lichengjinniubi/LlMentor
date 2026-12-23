# Simple React Agent 流式版（手搓 ReactAgent · 流式）

> 模块：`ai-framework/general-agent`（端口 8085）
> 上游文档：[Simple React Agent.md](./Simple%20React%20Agent.md)（非流式版，建议先读）
> 对应教程章节：《✅实战一：手搓 ReactAgent（流式）》

---

## 一、这一版解决什么问题

非流式 `/react-agent/call` 的体验问题：整个 ReAct 循环（可能十几轮、每轮一次模型调用）全部结束后才返回第一个字节，用户面对的是 30~70 秒的白屏等待。

流式版把「最终答案的生成过程」变成 token 级实时推送（SSE），用户在最终答案轮开始生成的瞬间就能看到内容。**注意：中间的工具调用轮不对外推送任何内容**——工具模式下模型只发 tool_calls 不发正文，真正有字可推的只有最终答案轮，这是由 OpenAI 协议决定的（content 与 tool_calls 字段分离），不是实现缺陷。

## 二、整体流程

```
streamInternal（入口）
  │  构建上下文 messages（与非流式 callInternal 完全一致：记忆 + 系统提示词 + 用户问题）
  │  创建 Sink 输出桥（unicast，订阅前的 token 会被缓冲）
  │  创建 StreamContext（全程共享状态收敛成一个对象）
  ▼
scheduleRound ──────────────────────────┐（递归调用 = 非流式 while(true) 的响应式翻译）
  │  每轮新建 RoundState                  │
  │  chatClient.prompt().messages(...)   │
  │    .stream().chatResponse()          │
  │    .publishOn(boundedElastic)        │
  │    订阅模型流，chunk 到达 → processChunk
  ▼                                      │
processChunk（模式判定延迟到第一个有效信号） │
  │  见到 tool_calls 分片 → TOOL_CALL 模式 │
  │  见到非空文本      → FINAL_ANSWER 模式 │
  │  本轮流结束          ▼                 │
finishRound               │              │
  ├─ FINAL_ANSWER：聚合答案写记忆，收流（唯一正常出口）
  ├─ TOOL_CALL：AssistantMessage 写回上下文 → executeToolCalls（串行）
  │    └─ 未达 maxRounds → scheduleRound ──┘
  └─ 达到 maxRounds → forceFinalStream（ensureToolCallsClosed + 收尾指令 + 流式作答）
```

对外出口是 `Flux<String>`，Controller 配合 `text/event-stream;charset=UTF-8` 变成 SSE。

## 三、核心设计理由

### 3.1 RoundState：每轮一个状态机

流式的难点不在「怎么把内容一点点吐出去」，而在「模型意图分片到达时如何管理状态」。非流式一次模型调用拿完整决策；流式下文本和 tool_calls 都是分段到达的。RoundState 只记三件事：

1. 本轮模式：`UNKNOWN / FINAL_ANSWER / TOOL_CALL`（模式一旦确定不再更改）；
2. 已累积的文本（工具模式下含 Qwen 泄漏进 content 的工具调用残片）；
3. 已累积的 ToolCall 列表（分片已合并）。

### 3.2 模式判定为什么不能「首块即判」（实测踩坑实录）

教程原版的写法是「第一个 chunk 携带 ToolCall → 工具模式，否则 → 答案模式」。照搬到硅基流动 + Qwen2.5-7B 上**直接翻车**，用原始 API 抓包看到的真实 chunk 序列是：

```
chunk 1: content=''            ← 空 chunk（角色声明），既无文本也无 tool_calls
chunk 2: tool_calls=[{id:'01a...', name:'weather', arguments:''}]
chunk 3: tool_calls=[{id:null,  name:'',       arguments:' {"'}]   ← 参数分片
chunk 4: tool_calls=[{id:null,  name:'',       arguments:'city'}]
...（参数逐段续接）
chunk N: content='}\n' + ''    ← Qwen 把工具调用尾部残片漏进 content
finish_reason=tool_calls
```

第一个 chunk 只是空的角色声明，真正的意图从第二个 chunk 开始表达。首块即判会被骗成 FINAL_ANSWER，随后到达的 tool_calls 全部丢弃（表现为：返回空事件 + 一个 `` 标签）。

**修正**：模式判定延迟到第一个有效信号——看到 tool_calls 分片 → 工具模式；看到非空文本 → 答案模式；空 chunk 一律跳过。这个坑也再次印证了启发式的脆弱：判定依据是「信号出现顺序」而非协议保证。

### 3.3 ToolCall 分片合并（增量式 + 快照式双兼容）

OpenAI 流式协议下 tool_calls 分段到达：首个分片带 id/name（arguments 为空），后续分片只续接 arguments 片段（id/name 均为空）。若直接 `addAll`，残缺的 argsJson 拿去执行工具必然失败。`collectToolCallFragments` 对两种形态都兼容：

- **增量式**（原始 delta 分片）：id/name 为空的续接片段 → arguments 拼到最后一个 ToolCall；
- **快照式**（框架已聚合）：同 id 的更完整片段 → 直接覆盖。

并行多工具调用（一轮同时调 weather×2 + search）实测合并正确。

### 3.4 Sink 桥接 + publishOn + 递归调度

- **`Sinks.many().unicast().onBackpressureBuffer()`**：解耦模型产生速度与下游消费速度，订阅前的 token 会被缓冲；
- **`publishOn(Schedulers.boundedElastic())`**：模型流持续快速吐 chunk，状态判断、参数拼接、（阻塞的）工具执行交给弹性线程池，避免 Agent 处理反压模型流；
- **递归 scheduleRound 替代 while(true)**：响应式语境下同步循环天然不存在，「上一轮 complete 触发下一轮」就是 while 的翻译。

## 四、与教程原版的差异（本实现的改进点）

| # | 教程原版 | 本实现 | 理由 |
|---|---|---|---|
| 1 | 取消只置标记位，模型流继续跑完 | `disposables` 登记 + `doOnCancel` 统一 `dispose()`，客户端断开立即中断模型生成 | 取消传播是流式相对非流式的核心红利，不补等于丢一半 |
| 2 | 7 个参数（messages/sink/roundCounter/hasSentFinalResult/finalAnswerBuffer/useMemory/conversationId）在回调链里手递手 | 收敛成 `StreamContext` 一个对象 | 可读性 + 每个字段的线程安全职责清晰 |
| 3 | 工具并发执行（boundedElastic + AtomicInteger 计数回调） | 串行执行（与非流式共用同一 `executeToolCalls`） | 工具执行通常不是瓶颈（瓶颈在模型生成），串行可读性最高；两套主链路共用一份 Act/Observation 实现 |
| 4 | `forceFinalStream` 不写记忆 | 强制收尾的答案同样写入 ChatMemory | 收尾答案也是会话历史的一部分（教程缺陷） |
| 5 | `roundCounter >= maxRounds` 时**不执行本轮工具**直接收尾（实际只允许 maxRounds-1 个完整工具轮） | 先执行本轮工具再判上限（允许 maxRounds 个完整工具轮，之后强制收尾） | 与本模块非流式版的 `round > maxRounds` 语义对齐 |
| 6 | 首块 chunk 即判模式 | 延迟到第一个有效信号（见 3.2 实测踩坑） | 首块常是空的角色声明 chunk，首块即判会误判 |
| 7 | 工具入参 `inputType(String.class)` | record 类型（`WeatherRequest(String city)` 等） | String 入参生成 `{"type":"string"}` 非法 schema，OpenAI 兼容端点直接空响应（非流式版已踩过的坑） |

## 五、涉及文件

| 文件 | 说明 |
|---|---|
| `src/main/java/com/ai/generalagent/agent/SimpleReactAgent.java` | `stream/streamInternal/scheduleRound/processChunk/collectToolCallFragments/finishRound/forceFinalStream/cancelStreaming/emit` + `StreamContext/RoundState/RoundMode`；非流式的工具执行抽取为 `executeToolCalls` 共用 |
| `src/main/java/com/ai/generalagent/controller/SimpleReactAgentController.java` | 新增 `/react-agent/call-stream`、`/react-agent/call-stream-memory`（`Flux<String>` + SSE） |

## 六、使用方法

```bash
# 1. 准备环境变量（模块 .env，已有则跳过）
#    SILICONFLOW_BASE_URL / SILICONFLOW_API_KEY / SILICONFLOW_MODEL

# 2. 启动（IDEA 直接跑 GeneralAgentApplication，或命令行）
./mvnw spring-boot:run -pl ai-framework/general-agent

# 3. 流式调用（-N 关闭 curl 缓冲才能看到逐条事件）
curl -N "http://localhost:8085/react-agent/call-stream?question=北京今天天气怎么样"

# 4. 带记忆的流式调用
curl -N "http://localhost:8085/react-agent/call-stream-memory?conversationId=123&question=我的名字叫 bigchui"
curl -N "http://localhost:8085/react-agent/call-stream-memory?conversationId=123&question=我的名字叫什么？"
```

浏览器直接打开同样地址可看到逐条 `data:` 事件（SSE 原始格式）；要打字机效果需前端 `EventSource` 拼接 `data` 字段。

## 七、验证步骤与实测结果（2026-12-16，硅基流动 Qwen2.5-7B）

测试实例跑在临时端口 8086（`SERVER_PORT=8086`），不影响 8085 正式实例。

| # | 测试 | 结果 | 符合预期 |
|---|---|---|---|
| 0 | 原始 API 抓包分析流式 chunk 序列 | 发现首块为空角色声明 + tool_calls 分片 + Qwen 尾部残片漏进 content | 定位到模式误判根因 |
| 1 | `call-stream?question=北京今天天气怎么样` | 122 个 SSE 事件，2.7 秒完成；round 1 判 TOOL_CALL（分片合并出完整 `{"city": "北京"}`）→ 执行 weather → round 2 FINAL_ANSWER 流式输出，中文无乱码 | ✅ |
| 2 | 记忆链路：`call-stream-memory` 先报名字再追问 | 第二问正确答出 "您的名字是 bigchui"；换 conversationId 后不知道（隔离正常）| ✅ 聚合答案写入记忆生效 |
| 3 | 默认 600 字报告任务（多工具编排） | 610 个事件、2213 字报告、23.7 秒；round 1 判 TOOL_CALL 且**并行三工具**（weather 北京/上海 + search 预警）分片各自合并正确 | ✅ |
| 4 | 取消传播：`curl --max-time 3` 掐断连接 | 客户端实收 697 字节后断开 → 服务端 2 秒内打出「下游已取消（客户端断开），模型流已中断，停止后续轮次」，之后再无任何轮次 | ✅ dispose 生效 |
| 5 | `GENERAL_AGENT_MAX_ROUNDS=1` 强制收尾 | round 1 TOOL_CALL → 执行工具 → 触发「流式达到 maxRounds（1），强制生成最终答案」→ 93 个事件流式收尾，无 400 错误 | ✅ ensureToolCallsClosed 保护生效 |

## 八、已知限制

1. **think 类推理模型不兼容**（如 deepseek）：思考文本出现在 tool_call 之前，会被「非空文本信号」抢先判成 FINAL_ANSWER 模式。本实现针对常规指令模型（qwen 系列），教程同样注明需特殊截断处理。
2. **静默轮期间无法感知断连**：工具轮不产生任何输出字节，Tomcat 只有在写 socket 失败时才能发现客户端已断开——取消检测实际发生在「下一个输出事件」时。本轮已在途的模型流靠 dispose 兜底，间隔最长约等于一次模型调用的时长。
3. **首 token 延迟取决于工具轮耗时**：工具轮（含模型决策）串行执行完毕才开始推送答案轮，工具越慢、轮次越多，首 token 越晚。教程原版的并发工具执行可缓解此问题（见差异表 #3 的取舍说明）。
4. **unicast Sink 单订阅者**：同一 Flux 只能订阅一次，重试/重放需重新发起请求。
5. **Qwen 工具调用残片**：工具轮的 AssistantMessage content 会包含 `}\n`、`` 等泄漏残片（被收进 textBuffer 写回上下文，不对外推送），对推理无实际影响，但上下文里有轻微噪声。
