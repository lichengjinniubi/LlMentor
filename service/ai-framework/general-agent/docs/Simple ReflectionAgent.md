# 手搓 ReflectionAgent（反思机制）—— general-agent 模块

> 对应 LLMentor 教程《实战二：手搓 ReflectionAgent》的代码落地。
> 在已有的手搓 SimpleReactAgent（非流式）之上，叠加「自我评估与修正」能力：
> 每个候选最终答案先过一道独立的质量评估，不达标就把反馈喂回上下文重新规划，
> 迭代出更高质量的结果。

## 1. 本章目标

- 不引入任何新框架，只用**已实现的 SimpleReactAgent + Spring AI 的 Advisor 机制**，
  手搓一个 ReflectionAgent；
- 理解反思机制的挂载点：**在「模型输出最终答案之后、返回用户之前」**插入质量检查——
  这是 Advisor（模型调用后介入）天然适合的位置；
- 看清三个组件的职责切分：
  1. `ReflectionAdvisor`（评估器）：判断答案达不达标、生成反馈（独立可替换）；
  2. `callInternalWithReflection`（循环）：读评估结论决定「重新规划 / 强制输出 / 放行」；
  3. `ReflectionAgent`（外壳）：组装 + 委托，本身无任何循环逻辑。

## 2. 整体流程

### 2.1 反思闭环全景

```
用户问题
      │
      ▼
ReflectionAgent.call(question)
      │ 委托
      ▼
SimpleReactAgent.callWithReflection(...)   ── ReAct while 循环（反思增强版）
      │  每轮 chatClient.prompt().messages(...).call()
      ▼
ChatClient 责任链 ──→ ReflectionAdvisor.adviseCall ──→ ChatModel（主对话）
      │                        │ 响应返回后介入：
      │                        ├─ 带 tool_calls → 放行（工具轮不是答案，不评估）
      │                        └─ 纯文本答案 → 反思评估（又一次 ChatModel 直调）
      │                             ├─ passed=true  → 原样放行
      │                             └─ passed=false → 写入 context：
      │                                  reflection.required=true + reflection.feedback
      ▼
ReAct 循环读到 reflection.required：
      ├─ 未达反思上限 → 本轮答案 +【Reflection Feedback】写回上下文 → continue
      │   （模型重新推理，可再次调用工具 → 新答案又过一遍评估……迭代）
      ├─ 已达反思上限（maxReflectionRounds）→ 强制输出本轮答案
      └─ 无标记（通过/未启用）→ 写记忆，正常返回
```

### 2.2 一次真实请求的执行轨迹（实测日志还原）

默认请求「北京天气 + 七天趋势 + 预警，生成 200 字报告」的实际执行过程：

```
round 1：模型决策 → 2 个 tool_calls 并行发起（weather 北京 + search 北京天气预警）
         → 工具执行 → 结果回喂上下文                【原版 ReAct 行为】
round 2：模型输出报告初稿（无 tool_call）
         → ReflectionAdvisor 评估：未通过
           feedback="缺少未来七天的具体天气情况描述…建议补充完整"
         → 注入【Reflection Feedback】→ continue     【反思迭代开始】
round 3：模型重新规划 → 再次调用 weather 工具补数据
round 4：输出改进版报告
         → ReflectionAdvisor 再评估：仍未通过
           feedback="缺少大气压、湿度变化趋势、紫外线强度…"（mock 工具没有这些数据）
         → 反思第 2 轮 = maxReflectionRounds(2) → 强制输出
HTTP 200 返回改进版报告（34.6 秒，含 2 次评估 + 1 次重新规划）
```

这个轨迹正是教程强调的「mock 工具与反思机制是天生一对」：工具数据写死必然
信息有限，反思大概率判不达标，一条请求就能完整观察闭环的每个阶段。

### 2.3 与 SimpleReactAgent（原版）的关系对照

| 维度 | SimpleReactAgent（原版） | ReflectionAgent（本篇） |
|---|---|---|
| 核心循环 | callInternal（无反思） | 委托 → callInternalWithReflection |
| 出口判定 | 无 tool_call 即最终答案 | 无 tool_call 还要过反思评估 |
| Advisor | 外部可选注入 | 自动追加 ReflectionAdvisor |
| 模型调用次数 | N 轮推理 | N 轮推理 + 每答案轮一次评估调用 |
| 响应时间 | 短 | 显著变长（质量换时间） |
| 适合场景 | 交互式对话、流式体验 | 报告生成、代码评审等质量优先/可异步任务 |

## 3. 代码结构

```
ai-framework/general-agent/
├── docs/
│   ├── Simple React Agent.md            # 前作：非流式手搓文档
│   ├── Simple React Agent 流式.md       # 前作：流式手搓文档
│   └── Simple ReflectionAgent.md        # 本文档
└── src/main/java/com/ai/generalagent/
    ├── agent/
    │   ├── SimpleReactAgent.java       # ★ 新增：REFLECTION_SYSTEM_PROMPT、
    │   │                                 #   maxReflectionRounds 字段/Builder 方法、
    │   │                                 #   callWithReflection → callInternalWithReflection
    │   │                                 #   （callInternal 原方法一行未动）
    │   ├── ReflectionAdvisor.java      # ★ 新增：反思评估核心（CallAdvisor 实现）
    │   └── ReflectionAgent.java         # ★ 新增：外壳封装（组装 + 委托）
    ├── config/
    │   └── GeneralAgentConfig.java     # 新增 reflectionAgent Bean
    └── controller/
        ├── SimpleReactAgentController.java  # 原有 /react-agent/* 端点（未动）
        └── ReflectionAgentController.java   # ★ 新增 /reflection-agent/* 端点
```

## 4. 为什么这样写（设计理由）

### 4.1 ★ 实现方式：复制一份方法，而不是修改原方法

教程原版的做法是**直接在 callInternal 里插入反思逻辑**；本项目刻意改成
**完整复制 callInternal 为 callInternalWithReflection，原方法一行未动**：

- 两条链路可并排对照阅读，反思机制「改了哪几处」一目了然——
  差异只有三点：多注入一份反思提示词、分支 A 从「直接返回」拆成「三岔路」、
  其余（maxRounds 收尾、工具执行、错误回喂）逐行一致；
- 原有 `/react-agent/*` 端点行为零风险（回归测试实锤：改完后原端点输出正常）；
- 学习价值更大：反思机制本质上不是「新代码」，而是「ReAct 出口处多了一道闸门」，
  copy 对照比 diff 式改动更能看清这一点。

代价是两份方法存在约 60 行重复骨架（工具执行、收尾保护段），这是刻意的教学取舍；
若在生产复用，可抽公共模板方法（把「出口判定」做成可覆盖的钩子）。

### 4.2 反思为什么用 Advisor 实现？

Spring AI 的 Advisor 是「模型调用前后插入特殊处理」的责任链。反思的挂载点
天然是**模型调用之后**——与 CallAdvisor 的 Post 语义严丝合缝。把评估放进
Advisor 的两个工程红利：

1. **与 ReAct 循环解耦**：循环只读结论（reflection.required / reflection.feedback
   两个上下文键），评估本身完全独立，换评估策略（换模型、换评估标准、
   甚至换成人审）不动循环一行代码；
2. **自动生效**：注册进 ChatClient 后，循环里**每一次**模型调用（工具轮、
   反思重试轮、强制收尾轮）都会被自动评估，无需在循环里手工埋点。

### 4.3 ReflectionAdvisor 的关键设计

- **工具轮甄别**：带 tool_calls 的响应是「行动意图」不是最终答案，直接放行——
  否则对着空 content 评估只会得到"答案为空不达标"的误判；
- **评估直调 ChatModel**：`reflectionModel.call(prompt)` 绕开 ChatClient 责任链。
  若走 ChatClient，评估调用又会穿过本 Advisor 自己，形成「评估自己的评估」死循环；
- **结构化输出**：评估结论要被**代码**消费（分支判断），必须是确定性结构化数据。
  `BeanOutputConverter<ReflectionJudgement>` 把 JSON Schema 拼进评估 prompt 并
  反序列化，评估模型偶发输出围栏（```json```）时其内置清洗也能兜住；
- **只判定不重试**：Advisor 只负责把 `passed`/`feedback` 写进响应上下文
  （`mutate().context(k, v)`），是否重新规划、何时停止迭代由循环决定——
  「评估器」与「决策者」职责分离。

### 4.4 反思迭代的控制语义

两个计数器相互独立：`round` 数「模型推理轮」，`reflectionRound` 数
「答案被否决重来的次数」。判定用教程语义 `reflectionRound >= maxReflectionRounds`：

| maxReflectionRounds | 行为 |
|---|---|
| 0 | 未启用反思（ReflectionAgent 构建时不会传 0） |
| 1 | 只评估不重试：首次不达标即直接强制输出（"至少反思一次"=评估发生但不重答） |
| 2 | 首次不达标 → 带反馈重答一轮 → 仍不达标 → 强制输出（本模块默认，对应教程演示） |

另有 `maxRounds`（默认 15）做总闸：反思迭代与工具轮共用同一个 ReAct 循环骨架，
连续「不达标 → 重规划 → 调工具」的失控场景由它兜底。

### 4.5 相对教程原版的三处修正

1. **用户问题只写一次记忆**：教程在反思分支里重复 `chatMemory.add(UserMessage(question))`
   （问题被记两次）；本实现维持"链路开始写一次"，与原版 callInternal 一致；
2. **被否决的答案写回上下文**：教程注入反馈时不写本轮答案，模型重规划时看不到
   自己上一版长什么样、被否决在哪（推理链断裂、改进变盲改）；本实现先写回答案
   （`messages.add(new AssistantMessage(aiText))`）再注入反馈；
3. **共用 ChatMemory Bean**：教程在 ReflectionAgent.Builder 里无条件 new 一个独立
   记忆，与 SimpleReactAgent 会话隔离；本实现让两个 Agent 共用同一个记忆 Bean，
   `/react-agent/call-memory` 与 `/reflection-agent/call-memory` 的同
   conversationId 会话互通。

另外补齐了教程没写的细节：反思场景专属系统提示词（`REFLECTION_SYSTEM_PROMPT`）
——约束模型在「反思不通过/达最大轮次」时也必须尽力作答，防止把"被否决"误解成
"任务失败无可奉告"而拒答或输出空内容。

## 5. 涉及的代码文件

| 文件 | 说明 |
|---|---|
| [SimpleReactAgent.java](../src/main/java/com/ai/generalagent/agent/SimpleReactAgent.java) | ★ 增量修改：反思提示词常量、maxReflectionRounds 字段与 Builder 方法、callWithReflection / callInternalWithReflection 反思链路（原方法未动） |
| [ReflectionAdvisor.java](../src/main/java/com/ai/generalagent/agent/ReflectionAdvisor.java) | ★ 新增：反思评估核心（CallAdvisor + BeanOutputConverter 结构化判定 + 上下文标记） |
| [ReflectionAgent.java](../src/main/java/com/ai/generalagent/agent/ReflectionAgent.java) | ★ 新增：外壳封装（Builder 组装 ReflectionAdvisor + 反思配置，委托 SimpleReactAgent） |
| [GeneralAgentConfig.java](../src/main/java/com/ai/generalagent/config/GeneralAgentConfig.java) | 新增 reflectionAgent Bean（共用 ChatModel / 工具 / ChatMemory） |
| [ReflectionAgentController.java](../src/main/java/com/ai/generalagent/controller/ReflectionAgentController.java) | 新增端点：/reflection-agent/call、/reflection-agent/call-memory |
| [application.yml](../src/main/resources/application.yml) | 新增 general-agent.reflection.max-rounds 参数（默认 2） |

## 6. 大模型配置说明（硅基流动）

与 SimpleReactAgent 完全同款（spring-ai-starter-model-openai → 硅基流动，
默认 Qwen/Qwen2.5-7B-Instruct，Key 走 `.env` 的 `SILICONFLOW_API_KEY` 注入，
禁止硬编码），主对话与反思评估**共用同一个 ChatModel**。

注意反思链路的模型调用量成倍增加：每个候选答案一次评估 + 不达标时重答，
默认 200 字报告任务实测 34.6 秒（原版非反思链路约 28 秒）。

## 7. 怎么使用

### 7.1 前置条件

1. `service/.env` 或 `ai-framework/general-agent/.env` 中配置了有效的
   `SILICONFLOW_API_KEY`；
2. JDK 17+（实测用 JDK 21 编译运行）。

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
| `/reflection-agent/call` | GET | `question`（可选，有默认值） | 无记忆反思调用 |
| `/reflection-agent/call-memory` | GET | `conversationId`（必填）、`question`（有默认值） | 带记忆反思调用，与 /react-agent/call-memory 会话互通 |

### 7.4 验证步骤与实测结果（2026-12-17，全部通过）

#### 测试〇：原有链路回归 —— ✅ 通过（反思代码零侵入的实锤）

请求：

```bash
curl -s --max-time 150 -G "http://localhost:8085/react-agent/call" \
  --data-urlencode "question=北京今天天气怎么样"
```

实测结果：HTTP 200，两轮模型调用，正常输出基于 mock 数据的天气描述
（与改动前行为一致），确认原有 callInternal 链路未受任何影响。

#### 测试一：反思闭环全流程（无记忆，默认任务）—— ✅ 通过

请求（即端点默认值）：

```bash
curl -s --max-time 300 -G "http://localhost:8085/reflection-agent/call" \
  --data-urlencode "question=请你根据北京今天的天气、未来七天的天气趋势，并搜索北京天气的预警情况，生成一份不少于 200 字的综合分析报告。"
```

实测过程（服务端日志，对照 2.2 节轨迹图逐段命中）：

```
round 1：hasToolCalls=true → weather(北京) + search(北京天气预警) 并行执行
round 2：text=(报告初稿)，ReflectionAdvisor：
         =======Reflection 反思未通过, feedback: 缺少未来七天的具体天气情况描述…=======
         ===== [Reflection] 反思第 1 轮未通过 → 注入反馈 → continue
round 3：模型重新规划 → 再次调用 weather(北京)
round 4：text=(改进版报告)，ReflectionAdvisor 再评估仍未通过（mock 数据没有气压/紫外线）
         ===== [Reflection] 反思已达最大轮次（2），直接输出本轮结论 =====
```

实测结果：HTTP 200，耗时 34.6 秒，返回 982 字节改进版报告（含预警与趋势内容）。
反思闭环四个阶段（评估不通过 → 注入反馈 → 重新规划调工具 → 达上限强制输出）
全部按设计命中。符合预期。

#### 测试二：记忆链路 + 会话互通 —— ✅ 通过

| 步骤 | 请求 | 实测返回 | 是否符合预期 |
|---|---|---|---|
| ① 反思链路告知名字 | `GET /reflection-agent/call-memory?conversationId=999&question=我的名字叫bigchui` | 模型第一轮直接答"你的名字叫bigchui…"，反思评估判不达标 → 重新规划后围绕昵称展开回复 | ✅ 反思链路正常（评估过于严格见已知限制 3） |
| ② 同会话追问 | `GET /reflection-agent/call-memory?conversationId=999&question=我的名字是什么` | round 1 模型即答出 **"你的名字是bigchui"** | ✅ 记忆生效，答案正确 |

#### 测试三：反思轮次参数切换（可自行验证）

启动前设 `GENERAL_AGENT_REFLECTION_MAX_ROUNDS=1`（或改 yml 的
`general-agent.reflection.max-rounds` 为 1），再发测试一请求：预期日志只出现
一次「反思第 1 轮未通过」后立即「已达最大轮次，直接输出本轮结论」，
不再出现重新调工具的 round 3（只评估、不重试的语义验证）。

## 8. 已知限制

1. **仅非流式**：反思评估必须拿到完整答案才能判定，与 token 边生成边推送天然
   冲突；流式 + 反思的组合（先攒完答案再评估、只对流式"放行版"答案）属后续
   进阶主题，本篇按教程范围不实现；
2. **响应时间显著变长**：默认任务 34.6 秒（原版 28 秒）；每个候选答案一次评估
   调用 + 不达标重答。教程原话即取舍依据：质量优先、可异步的任务才适合
   ReflectionAgent，交互式对话用 SimpleReactAgent 流式链路；
3. **免费 7B 评估器过于严格**：实测对"你的名字叫bigchui"这类简单事实回复也会
   挑刺（反馈"建议增加确认性回复使回答更完整"），导致简单问题也走满反思轮次；
   换更强的评估模型（.env 改 `SILICONFLOW_MODEL`）或收紧评估提示词可缓解；
4. **反思不保证单调变好**：重新规划轮由模型自主决策（可能再次调工具、可能直接
   重答），mock 数据下"越改越啰嗦/偏题"的情况在测试二①里真实出现过——反思的
   价值依赖评估标准与工具质量，不是银弹；
5. **评估与主对话共用模型**：教程与本实现同款设计（ReflectionAdvisor 直接复用
   ChatModel）。需要独立评估模型（如用小模型评估省成本）时，给
   ReflectionAdvisor 构造器传不同的 ChatModel 即可，一行改动；
6. **两份方法存在重复骨架**：callInternal 与 callInternalWithReflection 约 60 行
   重复（教学取舍，见 4.1；生产化可抽模板方法）。
