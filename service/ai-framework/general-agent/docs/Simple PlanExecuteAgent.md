# 手搓 PlanExecuteAgent（Plan & Execute 架构）—— general-agent 模块

> 对应 LLMentor 教程《实战三：手搓 PlanExecuteAgent（上/下）》的代码落地。
> 与 ReAct「边想边做」相对，Plan & Execute 是「先想清楚，再做」：模型先把任务
> 拆解成结构化的工具执行计划，系统按计划串行/并行执行，再由批判环节校验目标
> 是否真正达成，未达成就带着反馈重新规划——围绕全局状态多轮迭代收敛，
> 最终生成完整的分析报告。

## 1. 本章目标

- 不引入任何新框架，只用**原生 Spring AI + 已实现的 SimpleReactAgent**，手搓一个
  PlanExecuteAgent；
- 理解 Plan & Execute 与 ReAct 的本质区别：ReAct 是「一步一决策」（适合短链路即时
  决策），Plan & Execute 是「围绕全局状态的多轮迭代与收敛」（适合目标复杂、
  步骤可并行/串行、产出完整报告的任务）；
- 看清六阶段流水线的职责切分：
  1. `generatePlan`（规划）：结构化拆解工具调用任务，order 编码并行/串行关系；
  2. `executePlan`（执行）：同 order 并行、跨 order 串行，子任务复用 SimpleReactAgent；
  3. `critique`（批判）：基于完整上下文判断目标是否真正满足；
  4. `compressIfNeeded`（压缩）：超阈值时做「状态裁剪」式工作记忆压缩；
  5. `callInternal` 的 while 循环（迭代）：规划→执行→批判→（压缩）反复收敛；
  6. `summarize`（总结）：基于已收敛的执行上下文生成最终回答；
- 掌握**全局状态**这一核心设计：一切决策、判断与状态演进都围绕
  `OverAllState` 展开，而不是靠 message 列表堆叠。

## 2. 整体流程

### 2.1 六阶段流水线全景

```
用户问题
      │
      ▼
构建全局状态 OverAllState（历史记忆 + 用户问题）
      │
      ▼
┌─ while (round < maxRounds) ─────────────────────────────┐
│  ① 规划 generatePlan：渲染工具描述 + 第 N 轮次 + 完整上下文  │
│     → 严格 JSON 数组 [PlanTask(id, instruction, order)]    │
│     → 计划为空 / 全部 id=null ⇒ 已可作答，break（跳到 ⑤）   │
│                                                           │
│  ② 执行 executePlan：按 order 分组                         │
│     ├─ 同 order：CompletableFuture 并行（toolSemaphore 限流）│
│     └─ 跨 order：TreeSet 升序串行，执行前对累积结果做快照    │
│        每个子任务 = new 一个 SimpleReactAgent（依赖快照+指令， │
│        上下文隔离）+ maxToolRetries 重试 → 结果写回全局状态    │
│                                                           │
│  ③ 批判 critique：基于完整上下文判断目标是否满足              │
│     ├─ passed=true  ⇒ 收敛完成，break（跳到 ⑤）            │
│     └─ passed=false ⇒ 【Critique Feedback】写回全局状态     │
│                                                           │
│  ④ 压缩 compressIfNeeded：字符数 > contextCharLimit 才触发  │
│     → 状态裁剪（保目标/事实/批判结论，删冗余推理）             │
│     → clearMessages + 重建【Compressed Agent State】       │
└───────────────── 回到 ①（下一轮迭代）──────────────────┘
      │（round == maxRounds：Max rounds reached, force finish）
      ▼
⑤ 总结 summarize：完整执行上下文 → 直接回应用户的最终报告（追加记忆）
```

### 2.2 一轮迭代的执行轨迹（对照教程日志）

以教程同款任务「查北京今天天气 + 搜本周末北京天气预警 + 搜北京本周末打卡景点，
生成 600 字报告」为例，SearchService 刻意返回**哈尔滨**的错误 mock 数据：

```
Round 1：计划 = [task-1(getWeather 北京, order=1), task-2(search 本周末北京天气预警, order=1)]
         → order 相同 → ForkJoinPool 两个 worker 并行执行
         → 批判：未通过（没查到北京预警，也没规划景点任务）
Round 2：基于批判反馈重新规划 = [task-3(重搜北京天气预警, order=1),
                                  task-4(依据 task-3 结果搜景点推荐, order=2)]
         → order 不同 → 单线程串行执行（依赖快照可见 task-3 结果）
         → 批判：仍未通过 → 压缩日志（Context too large → 1486 字符压到 802）
Round 3：继续迭代…… 达 maxRounds=3 → force finish
         → 总结输出报告（如实说明搜索数据存在错位，仍保证报告完整性）
```

教程的两个观察点在本实现中同样成立：

- **并行证据**：同 order 任务的工具日志出现在不同 ForkJoinPool worker 线程上；
- **自我修正证据**：Round 2 的计划补上了 Round 1 丢掉的任务（景点查询）和执行
  失败的任务（预警重搜），且依赖任务 order 更大、指令中显式引用前序 task 结果。

### 2.3 与 SimpleReactAgent / ReflectionAgent 的关系对照

| 维度 | SimpleReactAgent | ReflectionAgent | PlanExecuteAgent（本篇） |
|---|---|---|---|
| 决策模式 | 一步一决策（边想边做） | 一步一决策 + 答案级反思 | 先全局规划，再按计划执行 |
| 状态容器 | messages 列表 | messages + 反思标记 | **结构化全局状态 OverAllState** |
| 工具调度 | 循环内串行 | 循环内串行 | **同 order 并行 + 跨 order 串行** |
| 自我校验 | 无 | 答案不达标 → 重答 | **目标不达标 → 带反馈重新规划** |
| 上下文管理 | 无压缩 | 无压缩 | **按需状态裁剪压缩** |
| 子任务执行 | 直接调工具 | 直接调工具 | **每个子任务 new 一个 SimpleReactAgent** |
| 响应时间 | 短 | 较长 | 最长（每轮 = 规划+多子任务 ReAct+批判+压缩） |
| 适合场景 | 交互式对话、流式 | 质量优先的问答 | 复杂多步任务、完整报告生成 |

## 3. 代码结构

```
ai-framework/general-agent/
├── docs/
│   ├── Simple React Agent.md            # 前作：非流式手搓文档
│   ├── Simple React Agent 流式.md       # 前作：流式手搓文档
│   ├── Simple ReflectionAgent.md        # 前作：反思机制文档
│   └── Simple PlanExecuteAgent.md       # 本文档
└── src/main/java/com/ai/generalagent/
    ├── PlanExecuteAgentDemo.java        # ★ 新增：main 方法触发入口（教程同款触发方式）
    ├── agent/
    │   ├── SimpleReactAgent.java        # 前作：被 executePlan 复用为子任务执行器（未改动）
    │   └── PlanExecuteAgent.java       # ★ 新增：Plan & Execute 核心
    │                                    #   （全局状态 + 六阶段流水线 + Builder）
    ├── config/
    │   └── GeneralAgentConfig.java     # 新增 planExecuteAgent Bean（教程同款 @Tool 工具）
    ├── controller/
    │   └── PlanExecuteAgentController.java  # ★ 新增 /plan-agent/* 端点
    └── tools/
        ├── WeatherQueryTool.java        # 前作：Function 风格天气工具（归 ReAct/反思链路）
        ├── SearchTool.java              # 前作：Function 风格搜索工具（归 ReAct/反思链路）
        ├── WeatherService.java          # ★ 新增：教程同款 @Tool 天气工具
        └── SearchService.java           # ★ 新增：教程同款 @Tool 搜索工具（mock 返回哈尔滨）
```

## 4. 为什么这样写（设计理由）

### 4.1 先建全局状态，再编排执行逻辑

Plan & Execute 天生是**多轮、非线性**的执行过程。若只靠 message 列表堆叠，
很容易出现上下文漂移、关键信息丢失、执行结果被后续推理无意覆盖。因此
`OverAllState` 显式承载用户原始问题、执行历史上下文、每轮的结构化结果
（`PlanRoundState`：计划 + 执行结果 + 批判结论）与轮次计数，贯穿 Agent
整个生命周期——后续的批判判断、上下文压缩、最终总结都以它为事实基础。

教程未展示但被调用的 `OverAllState` 方法（`add` / `getMessages` / `nextRound` /
`addRound` / `currentChars` / `clearMessages` / `getQuestion`）与 `TaskResult`
record 定义，本实现按调用处使用方式补齐，语义与教程一致。

### 4.2 order 分组：把依赖关系变成可调度的执行顺序

规划阶段只给每个 task 一个 `order` 整数，执行阶段据此分组：

- **同 order** → `CompletableFuture.runAsync` 并行执行（工具日志出现在不同
  ForkJoinPool worker 上即为证据）；
- **跨 order** → `TreeSet` 升序串行推进，且**每个 order 组执行前先对已累积
  结果做一次依赖快照**（`dependencySnapshot`），保证后置任务能看到前置结果、
  而前置结果在快照之后的变化不会破坏本次调度的一致性。

这套设计把模型「隐式的思考过程」前移固化为「系统可调度的执行结构」：
依赖关系不再依赖模型自由发挥，而是显式落在 order 编码里。

### 4.3 子任务为什么复用 SimpleReactAgent + 重试

每个 `PlanTask` 的 instruction 只是自然语言（如「根据 task-3 的结果，调用
search 工具查询……」），把它变成真正的工具调用需要一个能执行 ReAct 循环的
组件——正是之前手搓的 SimpleReactAgent：

- **上下文隔离**：每次尝试 new 一个独立实例，子任务上下文 =「依赖快照 +
  当前任务指令」，与其他并行任务互不污染；
- **叠加重试**：`executeWithRetry` 最多尝试 `maxToolRetries` 次，单次失败
  不中断整轮执行，最终以失败 `TaskResult` 落入全局状态；
- **限流兜底**：`toolSemaphore`（按工具数量发放许可）防止并行任务把工具
  调用打爆——教程正文说明了该机制但未给出初始化代码，此处为补齐实现。

无论成功失败，结果都会以 `【Completed Task Result】` 块写回全局状态，
成为批判与总结的事实依据。

### 4.4 批判：自我校验与自我修复的来源

批判阶段判断的不是「工具是否调用成功」，而是「**用户最初的目标是否被真正
满足**」。未通过时给出明确、可执行的改进反馈写回状态，下一轮规划以此为
输入——所以 Round 1 丢掉的景点任务、搜索错位的预警任务，会在 Round 2 被
补上。这正是 PlanExecuteAgent 的核心能力：**基于事实状态的自我校验与
自我修复**，而不是依赖预设流程或固定轮次结束任务。

### 4.5 按需压缩：状态裁剪，不是摘要

压缩只在 `currentChars() > contextCharLimit` 时触发（按需，避免过早丢信息）。
压缩提示词把输出定位为「Agent 下一轮的工作记忆」而非人类阅读的摘要：
用户最终目标、已执行任务结论、工具结果事实、最近一次批判结论、未解决
问题五类信息必须保留，冗余对话、重复推理、中间思考全部裁掉，且受字符数
硬上限约束。压缩后 `clearMessages()` 重建为单条
`【Compressed Agent State】`——把膨胀的对话历史收敛为「最小但充分」的状态。

### 4.6 相对教程原版的差异（均为工程约束或补齐，逻辑与提示词逐字一致）

| 差异点 | 教程原版 | 本实现 | 原因 |
|---|---|---|---|
| 大模型端点 | 百炼 DashScope 兼容模式 | 硅基流动（模块统一配置） | 模块既有约定；协议同为 OpenAI 兼容 |
| API Key | 硬编码在 main 里 | 环境变量 `SILICONFLOW_API_KEY` 优先，其次解析 `.env` | 项目硬约束：敏感配置禁止进源码 |
| 工具类 | `@Tool` 注解 WeatherService/SearchService | 同款逐字实现 | 保持一致；既有 weatherTool/searchTool 不动 |
| 工具方法判空 | commons-lang3 `StringUtils.isBlank` | Spring 同语义 `!hasText` | 模块未引 commons-lang3，不为两个一行工具加依赖 |
| 记忆判空 | commons-collections4 `CollectionUtils.isNotEmpty` | Spring 同语义 `!isEmpty` | 同上 |
| messages 集合 | `ArrayList` | `Collections.synchronizedList` | 执行阶段并行线程会写回任务结果，裸 ArrayList 有并发丢消息风险（同步列表不改变单线程行为） |
| `toolSemaphore` 初始化 | 未给出代码 | `new Semaphore(tools.size())` | 教程只说明了机制 |
| `OverAllState` 方法 / `TaskResult` 定义 | 未展示 | 按调用处补齐 | 教程正文有引用、无定义 |
| 触发方式 | 仅 main 方法 | **main 方法（PlanExecuteAgentDemo，与教程一致）** + HTTP 端点（模块惯例） | 两路共用同一个 PlanExecuteAgent 实现 |
| 报告字数（HTTP 端点默认值） | 600 字 | 200 字 | 免费 7B 模型下端到端耗时考量；main 方法仍用教程原版 600 字 |

其余全部核心逻辑——`callInternal` 主循环、四段系统提示词（规划器/批判器/
压缩器/总结专家）、执行调度与重试、依赖快照——与教程**逐字一致**，
运行日志的关键锚点（`===== Plan-Execute Round N =====`、
`【Execution Plan】`、`critique Goal not satisfied`、
`Context too large, compressing`、`Max rounds reached, force finish`）
也与教程完全相同，方便逐段对比。

## 5. 涉及的代码文件

| 文件 | 说明 |
|---|---|
| [PlanExecuteAgent.java](../src/main/java/com/ai/generalagent/agent/PlanExecuteAgent.java) | ★ 新增：Plan & Execute 核心（OverAllState/PlanRoundState/PlanTask/CritiqueResult/TaskResult 状态实体 + 规划/执行/批判/压缩/总结五方法 + callInternal 迭代主流程 + Builder）；生产化改造：固定 tools 字段 → ToolResolver 每请求解析 |
| [AgentToolRegistry.java](../src/main/java/com/ai/generalagent/tools/registry/AgentToolRegistry.java) | ★ 新增（生产化改造）：模块级工具注册中心（注册/发现/场景+角色过滤，工具名唯一性校验） |
| [ToolResolver.java](../src/main/java/com/ai/generalagent/tools/registry/ToolResolver.java) | ★ 新增（生产化改造）：工具解析器函数式接口（Agent 只依赖它，解析实现可替换） |
| [ToolQuery.java](../src/main/java/com/ai/generalagent/tools/registry/ToolQuery.java) | ★ 新增（生产化改造）：一次请求的工具查询条件（scenario + roles） |
| [WeatherService.java](../src/main/java/com/ai/generalagent/tools/WeatherService.java) | ★ 新增：教程同款 @Tool 天气工具（mock：北京 晴 5°C） |
| [SearchService.java](../src/main/java/com/ai/generalagent/tools/SearchService.java) | ★ 新增：教程同款 @Tool 搜索工具（mock 刻意返回哈尔滨数据，用于演示自我修正） |
| [PlanExecuteAgentDemo.java](../src/main/java/com/ai/generalagent/PlanExecuteAgentDemo.java) | ★ 新增：main 方法触发入口（教程同款触发方式，Key 走环境变量/.env） |
| [GeneralAgentConfig.java](../src/main/java/com/ai/generalagent/config/GeneralAgentConfig.java) | 新增 planExecuteAgent Bean（教程同款工具，共用 ChatModel / ChatMemory） |
| [PlanExecuteAgentController.java](../src/main/java/com/ai/generalagent/controller/PlanExecuteAgentController.java) | ★ 新增端点：/plan-agent/call、/plan-agent/call-memory |
| [application.yml](../src/main/resources/application.yml) | 新增 general-agent.plan.* 参数（max-rounds=3 / max-tool-retries=2 / context-char-limit=1000） |
| [SimpleReactAgent.java](../src/main/java/com/ai/generalagent/agent/SimpleReactAgent.java) | 未改动：被 executePlan 复用为子任务执行器 |

## 6. 大模型配置说明（硅基流动）

- HTTP 端点链路：与 SimpleReactAgent 完全同款（spring-ai-starter-model-openai →
  硅基流动，默认 Qwen/Qwen2.5-7B-Instruct，Key 走 `.env` 的 `SILICONFLOW_API_KEY`
  注入，禁止硬编码）。规划、批判、压缩、总结与子任务执行**共用同一个 ChatModel**。
- main 方法链路：`PlanExecuteAgentDemo` 手动 new OpenAiChatModel（教程同款组装方式），
  Key 解析顺序：环境变量 `SILICONFLOW_API_KEY` → 模块目录 `.env` → 上级目录 `.env`。
- **调用量警示**：一次完整调用的模型请求数 ≈ 每轮（1 次规划 + Σ 每个子任务
  的 ReAct 轮数 + 1 次批判 + 0~1 次压缩）× 轮数 + 1 次总结，远高于 ReAct 链路，
  默认任务耗时按分钟计。

## 7. 怎么使用

### 7.1 前置条件

1. `service/.env` 或 `ai-framework/general-agent/.env` 中配置了有效的
   `SILICONFLOW_API_KEY`；
2. JDK 17+（实测用 JDK 21 编译运行）。

### 7.2 触发方式一：main 方法（与教程完全一致）

IDEA 中直接运行 [PlanExecuteAgentDemo](../src/main/java/com/ai/generalagent/PlanExecuteAgentDemo.java)
的 main 方法（工作目录在模块目录或项目根目录时 .env 都能被自动解析），
或命令行：

```bash
cd /Users/momo/AILearn/LLMentor/LlMentor/service
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./mvnw -pl ai-framework/general-agent exec:java \
  -Dexec.mainClass=com.ai.generalagent.PlanExecuteAgentDemo
```

控制台按教程格式输出全过程：每轮 `===== Plan-Execute Round N =====` →
`【Execution Plan】` → 子任务的 `####Tool####` 日志（并行轮会出现在不同
ForkJoinPool worker 线程）→ `critique Goal not satisfied` →
`Context too large, compressing` → `Max rounds reached, force finish` →
`===== FINAL ANSWER =====`。

### 7.3 触发方式二：HTTP 端点

```bash
cd /Users/momo/AILearn/LLMentor/LlMentor/service
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./mvnw -pl ai-framework/general-agent spring-boot:run
```

启动成功后服务监听 **8085** 端口。

| 端点 | 方法 | 参数 | 说明 |
|---|---|---|---|
| `/plan-agent/call` | GET | `question`（可选，默认 200 字报告任务） | 无记忆 Plan & Execute 调用 |
| `/plan-agent/call-memory` | GET | `conversationId`（必填）、`question`（有默认值） | 带记忆调用，与 /react-agent、/reflection-agent 的会话互通 |

### 7.4 验证步骤与实测结果

（测试环境：SERVER_PORT=8086 临时实例，避免与 IDEA 常驻的 8085 冲突）

#### 测试〇：原有链路回归 + Bean 装配 —— ✅ 通过（2026-12-20 实测）

- 启动日志无报错，`planExecuteAgent`、`weatherService`、`searchService` Bean
  装配成功，服务正常监听；
- 既有 `/react-agent/call` 端点回归请求「北京今天天气怎么样」正常返回（本篇
  全部为新增类，既有代码仅 GeneralAgentConfig 增量装配）。

#### 测试一：多轮迭代闭环（无记忆，默认任务）—— ✅ 通过（2026-12-20 实测）

请求：

```bash
curl -s --max-time 600 -G "http://localhost:8086/plan-agent/call" \
  --data-urlencode "question=请你先查询北京今天的天气，搜索本周末北京天气的预警情况，并基于本周末北京的天气预警情况，搜索北京本周末适合旅游打卡的景点有哪些，最终生成一份不少于 200 字的综合分析报告。"
```

实测过程（服务端日志，六阶段全部命中，99.5 秒）：

```
===== Plan-Execute Round 1 =====
【Execution Plan】[task-1(getWeather 查北京今天天气, order=1),
                   task-2(search 搜北京周末天气预警, order=2),
                   task-3(根据task-2的结果搜北京周末打卡景点, order=3),
                   id=null(无需调用任何工具, order=4)]
→ task-2 子任务执行后，子 Agent 明确反馈"提供的信息是关于哈尔滨的天气预警，而不是北京的"
→ 批判：未通过 —— reason: "任务中要求查询的是北京本周末的天气预警情况，
  但实际执行的是哈尔滨的天气预警情况……建议重新查询"   ← ★ 批判环节识破 mock 数据错位
→ 压缩：1543 字符 → 714 字符
===== Plan-Execute Round 2 =====（基于批判反馈重新规划：补查预警 → 再搜景点）
【Execution Plan】[task-1(getWeather 查周末预警, order=1),
                   task-2(根据task-1的结果搜景点, order=2)]
→ 批判：仍未通过（未准确查到北京预警信息）→ 压缩：1685 → 743
===== Plan-Execute Round 3 =====
【Execution Plan】[task-3, task-4]（继续重试预警查询）
→ 子 Agent 5 轮 ReAct 尝试后达 maxRounds(5) 强制收尾
→ 批判：仍未通过 → 压缩：1449 → 384
===== Max rounds reached, force finish =====
```

实测结果：HTTP 200，耗时 99.5 秒，返回结构完整的综合分析报告——如实说明
「本周末北京暂无特别的天气预警信息」，并给出故宫、颐和园、北京动物园等
景点推荐。规划、执行、批判、压缩、迭代、总结六个阶段全部按设计命中，
批判环节**精准识别出搜索工具返回的哈尔滨数据与目标（北京）不符**，
与教程「自我校验、自我修复」的演示观察点完全一致。符合预期。

说明：本次实测 Round 1 生成的计划是全串行的（order=1,2,3），因此工具都在
同一个 ForkJoinPool worker 上执行；并行分支（同 order）是否触发取决于模型
当次生成的计划结构（教程原话：执行计划具有一定随机性），调度代码对
两种结构都已支持。

#### 测试二：记忆链路 + 会话互通 —— ✅ 通过（2026-12-20 实测）

| 步骤 | 请求 | 实测返回 | 耗时 | 是否符合预期 |
|---|---|---|---|---|
| ① 告知名字 | `GET /plan-agent/call-memory?conversationId=888&question=我的名字叫bigchui` | "您好，bigchui。……" | 3.9s | ✅ 规划判 id=null → 走「No execution needed, direct answer」快速路径，直接总结 |
| ② 同会话追问 | `GET /plan-agent/call-memory?conversationId=888&question=我的名字是什么` | **"您的名字是bigchui。"** | 5.3s | ✅ 记忆生效，答案正确 |

两次请求的服务端日志均出现 `PlanTask[id=null, ...]` →
`===== No execution needed, direct answer =====`，验证了规划阶段
「已可作答则跳过执行、直接总结」的设计分支。

## 8. 已知限制

1. **仅非流式**：迭代是否继续取决于批判结论，中途推流推的是「可能被推翻的
   中间状态」，流式与 Plan & Execute 天然冲突；
2. **响应时间为三种 Agent 之最**：每轮 = 1 次规划 + 每个子任务一个完整 ReAct
   循环 + 1 次批判 + 0~1 次压缩，教程场景（qwen-plus）单次约 1 分钟，
   免费 7B 模型下显著更长，适合可异步任务；
3. **规划 JSON 的解析无兜底**：教程原版 `converter.convert(json)` 无 try-catch，
   模型输出的 JSON 不合法会直接抛异常中断该次调用（本实现保持一致以对齐
   教程行为）；免费 7B 生成长 JSON 的稳定性弱于 qwen-plus，遇到解析报错
   属模型能力问题而非代码缺陷，重试即可；
4. **计划可能丢任务（教程承认的随机性）**：执行计划的质量依赖模型能力，
   某轮丢任务不影响最终完成——批判环节会驱动下一轮补齐，这正是该架构
   「自我修复」的设计意图，也是教程演示的核心观察点；
   另外免费 7B 实测出现过「真实任务与 id=null 项混在同一份计划里」的情况
   （教程语义里 id=null 应表示整轮无需执行）——现有代码可优雅兜住：
   `allMatch(t -> t.id() == null)` 只在全部为 null 时跳过执行，
   混合计划会正常执行真实任务，executePlan 内的 `!hasText(task.id())`
   守卫会跳过空 id 项，不会误调工具；
5. **压缩是有损的**：由 LLM 执行的状态裁剪仍可能丢失关键信息，contextCharLimit
   设置过小会放大该风险（1000 为教程演示值，生产环境应按模型上下文能力调大）；
6. **达 maxRounds 后不保证目标达成**：强制收口只保证「基于已有信息给出
   完整回答」（教程语义 force finish），未满足的子目标会如实体现在报告的
   局限性说明里。

## 9. 生产化改造：动态工具加载（2026-12-20 增量）

### 9.1 改了什么、为什么

教程写法在 Bean 装配期把固定工具数组塞给 Agent（编译期决定）；生产级语义是
**「工具的存在」放注册中心、「工具的选用」每次请求现场过滤**。本次改造把
PlanExecuteAgent 的工具来源从固定数组换成解析器：

```
装配期（原写法）：  Bean 持有 ToolCallback[] 写死
生产化（现写法）：  Bean 持有 ToolResolver（函数式接口）
                    每次请求 callInternal 先 resolve(ToolQuery) → 本次可见子集
                    规划阶段的工具描述、执行阶段的子 Agent 都以该子集为准
```

| 组件 | 职责 |
|---|---|
| `AgentToolRegistry` | 全量工具注册中心：注册（name/scenarios/requiredRoles 元数据）+ 按请求过滤 + 工具名唯一性校验（重名注册直接抛异常） |
| `ToolResolver` | 函数式接口，Agent 只依赖它——解析实现（内存 Map / 数据库 / MCP Server 发现）可随时替换 |
| `ToolQuery(scenario, roles)` | 一次请求的查询条件：场景圈定工具大类，角色即权限边界 |

### 9.2 过滤语义与 demo 参数

工具可见 = 场景命中 **且** requiredRoles 为空（所有人可见）或与请求角色有交集：

| 工具 | scenarios | requiredRoles | 效果 |
|---|---|---|---|
| getWeather（教程 @Tool） | plan-demo, general | 无 | 所有角色可见 |
| search（教程 @Tool，哈尔滨 mock） | plan-demo, general | user, admin | guest 角色不可见 |

- `/plan-agent/call` 新增 `role` 参数（默认 user）：默认查到 2 个工具，
  教程行为不变；`role=guest` 只查到 getWeather；
- Builder 的 `.tools(...)` 静态写法**保留兼容**（内部包装为忽略查询的解析器），
  教程 main 方法 `PlanExecuteAgentDemo` 一行未动；
-既有 Function 式 weatherTool/searchTool 暂不进注册中心：searchTool 的
  callback 名与教程 SearchService 的 @Tool 方法名同为 "search"，注册中心按
  工具名唯一索引会拒绝重名注册（这正是生产语义）——并存需先改名。

### 9.3 实测验证（2026-12-20，8086 临时实例）——✅ 通过

启动日志（注册期，2 个工具）：

```
[ToolRegistry] 注册工具: name=getWeather, scenarios=[general, plan-demo], requiredRoles=[]
[ToolRegistry] 注册工具: name=search, scenarios=[general, plan-demo], requiredRoles=[admin, user]
[ToolRegistry] 解析默认查询: scenario=plan-demo, roles=[admin, user] → 可见工具=[search, getWeather]（全量 2 个中筛出 2 个）
```

**测试：role=guest 的权限过滤**（请求「查北京今天天气 + 搜本周末预警，100 字报告」）：

```
[ToolRegistry] 解析本次请求工具: scenario=plan-demo, roles=[guest] → 可见工具=[getWeather]（全量 2 个中筛出 1 个）
===== Plan-Execute Round 1 =====
【Execution Plan】[task-1(getWeather 查今天天气, order=1), task-2(getWeather 查周末预警, order=2)]
→ 三轮计划里全部只有 getWeather 任务（模型根本没尝试调 search——它没"看见"这个工具）
→ 批判连续不通过（getWeather 查不到预警）→ 压缩 1109→438 → force finish
HTTP 200，40.5 秒，输出基于 getWeather 数据的完整报告
```

实测证明了「可见性即权限边界」：被过滤的工具连幻觉的机会都没有——
不是「调了被拒绝」，而是从规划源头就不可达。符合预期。

### 9.4 与后续演进的关系

- SimpleReactAgent / ReflectionAgent 仍走静态装配，接入时注入同一个
  AgentToolRegistry 即可（Agent 消费的都是 ToolCallback 列表）；
- 解析器实现换成 MCP Client（`spring-ai-starter-mcp-client`）后，
  register/resolve 语义不变，只是工具来源变成运行时发现；
- 与「配置中心热切换模型」是同一套依赖倒置思路：装配层持有 Provider/Resolver，
  Agent 主流程零改动。
