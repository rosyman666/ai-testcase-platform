# 04 · 关键设计决策：四大难点的取舍与量化

> 这份文档回答一个问题：**这个项目里哪四件事真的难，以及每一件是怎么被解决、怎么被证明解决了的。**
>
> 每一节都按同一个结构写：**问题 → 方案 → 取舍 → 量化结果**。取舍一节是重点——只说"我用了 X"没有信息量，说清"为什么不用 Y、以及选 X 付出了什么代价"才有。
>
> 所有数字都可在仓库里复核，出处标在每节末尾。**没有估算值，没有"大概"。**

| # | 难点 | 一句话 |
|---|---|---|
| 1 | 编排层可靠性 | 我把 LLM 当成一个**会失败的 RPC** 来治理，而不是当成一个函数来调用 |
| 2 | 上下文组织 | 模型的上下文不是越多越好，我先把文档编译成测试点，再让模型做它最擅长的扩写 |
| 3 | 长耗时异步 | 我不引 MQ，用数据库当队列，靠 `SKIP LOCKED` 保证单机多线程安全认领 |
| 4 | 效果与成本可量化 | 我的采纳率分母只算已评审的用例，否则生成量越大指标越假 |

---

## 1. 编排层可靠性：把 LLM 当成会失败的 RPC

### 1.1 问题

LLM 的输出是**概率性文本**，不是函数返回值。同一个提示词、同一个模型，今天返回合法 JSON，明天返回带 ` ```json ` 围栏的、带前后解释的、字段名拼错的、`priority` 写成中文的。如果代码里写的是

```java
CaseList cases = objectMapper.readValue(llmResponse, CaseList.class);
```

那么它在生产环境的失败率**不是零**，而是"取决于模型心情"。更糟的是失败形态：`JsonProcessingException` 会把整条链路打断，用户看到的是一个 500，而真正的原因（模型少写了一个逗号）在日志第 800 行。

**这里的关键认知是：失败是常态，不是异常。** 一旦接受这一点，"重试"就不是兜底手段，而是主路径的一部分。

### 1.2 方案

一条调用要穿过五道关卡，每道都有明确的失败语义：

| 关卡 | 做什么 | 失败时 |
|---|---|---|
| 1. 模板渲染 | `prompt_template` 按 `scene` 取**当前活跃版本**，`{{var}}` 逐个替换 | 变量缺失 → 渲染期报错，不发请求（**不花钱**） |
| 2. 调用 | OkHttp，按次设 read timeout | 超时 → `50002`；上游 5xx → `50001`；429 → `50003` |
| 3. 解析 | 先剥围栏、再 `JsonRepairer` 修补（补括号、去尾逗号、单引号转双引号） | 修不好 → `50004` |
| 4. 校验 | `networknt` JSON Schema（Draft 2020-12），schema 文件与代码解耦 | 不通过 → `50005`，`message` 带字段路径如 `[2].priority` |
| 5. 修复式重试 | 把 `original_output` + `validation_error` + `schema` 装进**返修提示词**再调一次 | 主调用 1 次 + **最多 2 轮返修**（`MAX_REPAIR_ROUNDS=2`，合计 3 次调用）仍失败 → 该 item 记 `FAILED`，任务降级为 `PARTIAL` |

配套的三条治理规则：

1. **重试有上限，但"3"有两个含义，别混**：
   - **item 级** `attempts` 上限 3（`GenTaskWorker.MAX_ATTEMPTS`）——一个 item 最多被 worker 认领 3 次；失败靠后移 `next_run_at` 退避（`min(60, 1 << attempts)` 秒），**不 `sleep`**（sleep 会占住线程池里的线程）。
   - **调用级**返修最多 2 轮（`CaseGenerateOrchestrator.MAX_REPAIR_ROUNDS = 2`）——主调用 + 2 轮返修 = 合计 3 次模型调用。

   两处都是 3，但不是同一件事：前者是"这个 item 试几次"，后者是"这一次 item 里模型被纠正几次"。
2. **不可重试的错误要短路**：`LlmException.isRetryable()` 为 `false`（如鉴权失败、参数错误）时**直接放弃**，不浪费后面两次调用。这条一开始只在 `CASE_GENERATE` 链路上生效，抽点链路漏了（`D-45`/`D-65`），后来用 `Boolean` 三态沿链路透传补齐。
3. **错误码要穿透**：码在传递中丢失是最隐蔽的退化——抽点链路曾把 `E_LLM_PARSE_EXHAUSTED` / `E_SCHEMA_INVALID` 统一压成 `E_LLM_UPSTREAM`（`D-66`），于是"模型输出结构不对"和"模型服务挂了"在监控里长得一模一样。已改为内部载体透传，零契约变更。

### 1.3 取舍

**① 为什么不用 provider 的"结构化输出"能力（function calling / JSON mode）？**

因为它把可靠性绑死在单一厂商上。本项目要能在 `mock` / `openai-compatible`（DeepSeek、通义、本地 vLLM）之间切换，而这些 provider 对 JSON mode 的支持程度、约束强度、报错形态各不相同。**自己在应用层做校验，是唯一能在换 provider 时行为不变的做法**——代价是每次调用多一次解析 + 可能的返修调用。

**② 为什么返修提示词里不装 few-shot 素材？**

返修时只需要三样东西：模型上次输出了什么、哪里不合法、应该长什么样。**再塞一遍 few-shot 会把上下文重新拉长，而且素材本身可能正是误导源。** 这个决定有个可验证的副产品：`FewShotWiringTest` 依赖"标记只在主调用出现一次"来做二值判别——如果返修模板也带素材，那条断言就得改成 `>= 1`。

**③ 为什么"修复"和"重试"是两件事？**

`JsonRepairer` 是**本地字符串修补**（零成本、确定性强、能修 90% 的围栏和尾逗号问题）；修复式重试是**再花一次钱让模型重写**。先修再重试，能把返修次数压到最低。反过来（先重试再修）会让简单问题也付出一次完整调用。

**④ 三档降级，但只有一档算"降级"**

| 档 | 何时 | `degraded` | `confidence` |
|---|---|---|---|
| `NORMAL` | 一次通过。**本地 `JsonRepairer` 修过的仍算 `NORMAL`** | `0` | 1.000 |
| `REPAIRED` | 本地修不好、schema 仍不合规 → 模型返修后通过 | **`0`** | 1.000 |
| `LENIENT` | 返修用完仍不合规，但**部分元素合规** → 逐元素筛选后落库 | `1` | 0.500 |

**`REPAIRED` 不算 `degraded` 是刻意的**：返修成功意味着输出**已经合规**，把它计入降级率会让"降级率"变成一个吓人的假数——而它实际衡量的是"模型第一次没写对"，那是另一个指标（首次通过率）。`degraded=1` 专指"落库的东西是筛出来的、可信度打折"。

同理，本地 `JsonRepairer` 去围栏、去尾逗号**不改语义**，也不算降级。判据是"**语义有没有被削弱**"，不是"有没有动过"。

**⑤ 截断不返修，这是最反直觉的一条**

输出被 `max_tokens` 截断时，"丢掉半个元素、闭合数组"是**确定性**动作，本地就能做对。此时再发一轮返修请求有两个问题：白花钱，而且**给模型一次编造的机会**（`case_repair` 提示词第 4 条明令模型不许凭空补元素）。

所以截断**直接进 `LENIENT`**，不返修。这条的正确性依赖一个前提：**丢掉的是"半个"元素而不是"关键"元素**——所以必须记 `truncated=true`，让人能看到"这条是被截断的"，而不是静默当成正常产出。

**⑥ 一条都不合规则判失败，不是"落 0 条成功"**

`LENIENT` 的前提是"部分元素合规"。如果一个都不合规，硬落库就是造垃圾数据，必须由 handler 判 `FAILED`。这是"降级"和"放弃"的分界线。

**⑦ `LlmRequest.degraded` 与 `GenTaskItemVO.degraded` 不是同一个东西**

前者是**请求侧**的标记（这个请求本身是降级产物），后者是**产出侧**的标记（这条 item 的用例是筛出来的）。混用会让按 `degraded` 统计时对不上，所以 `LlmRequest.degraded` 恒为 `false`。

### 1.4 量化结果

| 指标 | 值 | 怎么来的 |
|---|---|---|
| 返修触发确定性 | **有/没有，不依赖阈值** | `FewShotWiringTest`：给已采纳用例的标题打上 `[[MOCK:schema-invalid]]` 标记，若 few-shot 真的进了提示词，主调用必然拿到不合规输出 → 必然返修 → `llm_call_log` 出现 `scene=CASE_REPAIR`。断言是 `CASE_REPAIR == 1`，不是"增量 token 超过某个数" |
| 负控 | `CASE_REPAIR == 0` | 同标记但素材是 `DRAFT` 状态 → `selectFewShot` 的状态过滤是唯一闸门，证明"没进提示词" |
| 重试上限 | item 级 `attempts <= 3`；调用级返修 `<= 2` 轮（合计 3 次调用） | `gen_task_item.attempts`、`CaseGenerateOrchestrator.MAX_REPAIR_ROUNDS` |
| 变异验证 | 2 格全红 | 把 `fewShotOf` 置空 → 实验组红（`expected: 1`）；把 `selectFewShot` 的状态过滤加上 `DRAFT` → 负控红（`expected: 0`）。md5 均还原 |
| 全量回归 | **43 个测试类 / 363 例 / 0 失败** | `mvn test` |

> **为什么强调"不依赖阈值"**：上一版的 few-shot 探针靠"增量 token 是否超过 116"判别，实测增量只有 36 token，判 `INCONCLUSIVE`——**这是验收资产缺陷，不是产品缺陷**（`D-46`）。它意味着"few-shot 是否接线"这条能力**长期未被真正验收**，而 `SUMMARY` 里的 `fail=0` 很容易被读成"这条也过了"。改成二值判别后，结论不再有中间态。

**出处**：`backend/src/test/java/com/aittest/generation/service/FewShotWiringTest.java`、`docs/01-architecture.md` §11.1 `D-44`/`D-45`/`D-46`/`D-65`/`D-66`。

---

## 2. 上下文组织：先把文档编译成测试点

### 2.1 问题

一份真实的需求文档（OpenAPI 或 3000 行 Markdown）如果整篇塞进 prompt，会同时踩三个坑：

1. **超窗**：模型有上下文上限，超了直接报错或被静默截断。
2. **注意力稀释**：上下文越长，模型对其中某一段的遵循度越低。"请针对第 3 章的登录接口生成用例"在一篇 3000 行文档里，模型很可能去写第 1 章的注册。
3. **成本失控**：token 是按量计费的。整篇塞进去意味着**每生成一条用例都要为整篇文档付一次输入费**。

第三条最容易被忽略：它不是"贵一点"，而是**成本随文档长度线性增长、与产出量无关**。一篇 5 万 token 的文档，生成 30 条用例和生成 1 条用例的输入成本完全一样。

### 2.2 方案

**两级切分，把"读文档"和"写用例"拆成两个独立的调用阶段。**

```
文档 (doc_source)
  ├── 结构化解析 → doc_section（章节）/ api_operation（接口）
  │     · OpenAPI：按 operation 切（一个 method+path 就是一个单元）
  │     · 纯文本/Markdown：按 section 切（按标题层级）
  │
  └── 抽点阶段（TESTPOINT_EXTRACT，一次调用一个单元）
        └── test_point（测试点：title / category / riskLevel / description）
              │
              └── 生成阶段（CASE_GENERATE，一次调用一个测试点）
                    └── test_case（用例：steps / expected / priority）
```

关键点：**生成阶段完全不需要原始文档**。模型拿到的上下文是"这一个测试点 + few-shot 素材 + schema"，长度是**常数级**，与文档多大无关。

**去重靠内容哈希，不靠字符串比对**：`content_hash` 由 `title + category + description` 算出（**不含 `riskLevel` 和人工可改字段**），所以人工调整风险等级、补充描述不会导致"重抽后变成两个点"。反过来，改了标题或分类**会**重算哈希——这是刻意的：那等于换了一个测试点。

### 2.3 取舍

**① 单元粒度越细，调用次数越多。**

一篇 6 个 operation 的文档 = 6 次抽点调用 + N 次生成调用。这是显式的成本交换：**用更多次小调用换更低的单次成本和更稳的遵循度**。粒度再细下去（比如按段落切）会让模型失去接口级上下文，产出的测试点开始重复——所以切到 `operation` / `section` 这一级就停了。

**② 跨单元一致性靠"取代"而不是"一次看全"。**

细粒度切分的代价是模型看不到全局，可能在不同单元里产出重复的测试点。解法不是"再调一次让模型去重"，而是**两阶段 + 内容哈希**：

- `mergeExtraction` 按**单元**做去重/插入/复活（`ACTIVE` 不动、`DISABLED` 不动、`SUPERSEDED` 复活）
- `supersedeMissing(docId, keptHashes)` 在**全部单元完成后恰好调用一次**，把本轮没再产出的 `ACTIVE` 置 `SUPERSEDED`

**这两件事的时间尺度必须分开**（`D-26`）。写在同一个按单元调用的方法里时，文档有 N 个单元则第 1 个单元处理完就把后面 N-1 个单元的产出标成 `SUPERSEDED`，第 2 个单元再把它们救回来并反手标掉第 1 个的——互相踩，**最终 `ACTIVE` 数随机**。这类 bug 不抛异常、不报错，只是数字悄悄变，而且只在 N≥2 时出现。

**③ 抽取失败的单元，它已有的点必须算进 `kept`。**

"取代"的语义是"原文里已经没有这个点了"。而一次模型超时**给不出这个确认**。漏掉这条，一次上游抖动就会把该单元的测试点整批静默废掉。

反过来，"任一单元失败就整篇跳过取代"也被否决了——一个永久抽挂的接口会让整篇文档永远无法清理。

**④ 长度校验在解析器里做，不交给数据库。**

`VARCHAR(500)` 的 `path` 列，遇到 612 字符的 OpenAPI path 时，MySQL 会抛 `1406` 并**拒绝整行**。如果不管，一条坏 path 就能让整份文档解析失败。所以在 `OpenApiParser` 里先校验、**拒绝该 operation 并记入 `failedSections`**，其余照常解析。这是"单条超长不该拖垮整份文档"的直接落地。

### 2.4 量化结果

| 指标 | 值 | 怎么来的 |
|---|---|---|
| 单次生成调用的上下文 | **常数级**（一个测试点 + few-shot + schema），与文档大小无关 | 生成阶段不读 `doc_source`，只读 `test_point` |
| demo 链路规模 | 1 份 OpenAPI → **6 个 operation** → **10 个测试点** → **30 条用例** | `V100__demo_data.sql`：`api_operation=6`、`test_point=10`、`test_case=30` |
| 超长 path 的隔离 | 该 operation 被拒、**整份文档仍 `PARSED`** | `parse_error` 记 `failedSections: [3,7]` 形式的机器可读摘要 |
| 重抽幂等 | 第二轮 `insertedCount=0`、总量不变、`ACTIVE` 不掉 | 端到端实测（多单元文档） |
| 取代正确性 | 造一个幽灵点 → 下一轮被置 `SUPERSEDED` 且**行仍在**（`COUNT(*)=1`） | 同上 |
| 人工修订保护 | 重抽后 `description` / `riskLevel` **原样保住** | 它们不进 `content_hash` |
| 单测锁定 | 2 例 | `mergeNeverSupersedesAcrossUnits`（后面的单元不得标掉前面单元的产出）、`supersedesOnceAfterAllUnits`（取代只在全部单元完成后统一判定） |

**出处**：`backend/src/main/java/com/aittest/doc/service/parser/`、`testpoint/service/{TestPointService,TestPointExtractService}.java`、`docs/01-architecture.md` §11.1 `D-26`/`D-27`。

---

## 3. 长耗时异步：用数据库当队列

### 3.1 问题

一次模型调用 5~30 秒，一个任务可能有 200 个 item。如果走 HTTP 同步：

- **连接池被打爆**：每个请求占一个 Tomcat 线程 30 秒，50 个并发就把线程池吃光，整个服务对**其他**请求也不再响应。
- **用户体验不可用**：浏览器等 5 分钟，任何网络抖动都前功尽弃，刷新就重来。
- **无法取消、无法观测、无法重试**。

### 3.2 方案

**双表任务机 + 定时轮询认领 + 有界线程池 + SSE 推流。**

```
POST /api/tasks  →  建 gen_task + N 条 gen_task_item（PENDING）→ 立即返回 {taskId, taskNo}
                              │
        @Scheduled(500ms) GenTaskDispatcher.poll()
                              │
                   SELECT ... FOR UPDATE SKIP LOCKED   ← 认领
                              │
                   有界线程池执行（一次一个 item）
                              │
                   UPDATE item SET status=SUCCESS/FAILED, next_run_at=...
                              │
                   SSE: snapshot / progress / item / done
```

三个关键设计：

1. **`FOR UPDATE SKIP LOCKED` 是认领的唯一手段。** 不用"先查再更新"（有竞态）、不用内存队列（重启丢任务）、不用分布式锁（单机没必要）。它的语义正好是"跳过已被别人锁住的行、继续返回其余行"——天然就是多 worker 安全认领。
2. **`next_run_at` + `attempts` 承担退避与重试。** 失败的 item 不立即重试，而是把 `next_run_at` 推后，轮询时自然跳过。这样重试逻辑不需要单独的调度器。
3. **SSE 只是"通知"，不是"数据源"。** 事件是有损的（`send` 失败只清理连接、**不重投**），所以前端必须"先拉 `GET /api/tasks/{id}/items` 全量，再叠 SSE 增量"。服务端也从不发 `id:` 行，所以不存在 `Last-Event-ID` 补增量这条路。

### 3.3 取舍

**① 为什么不引 MQ（RabbitMQ / Kafka / RocketMQ）？**

引 MQ 能解决的问题：削峰、多实例、消息持久化、投递保证。

本项目的实际形态是：**单机部署、任务量级几十到几百、需要"任务进度可查询"**。在这个形态下 MQ 带来的是**净负担**：

- 多一个必须运维的组件（新克隆的仓库跑不起来了，违背"三步跑通"）
- 任务状态要在 MQ 和 DB 之间**双写**，一致性成了新问题
- 排查时要同时看两个系统的日志

而数据库本来就是任务状态的**唯一真源**——把它同时当队列用，等于省掉一次双写。代价是轮询有 500ms 延迟、吞吐上限受 DB 限制。**这两条在本项目的量级下都不是问题**，所以这个交换是划算的。

**② `SKIP LOCKED` 的代价：多实例不可用。**

`SseEmitterRegistry` 是**进程内** `ConcurrentHashMap`。多实例部署下，连到实例 A 的客户端收不到实例 B 的进度。这是**明确列为已知限制**的，不是缺陷——因为改造成本（Redis Pub/Sub 或网关广播）在单机场景下没有收益。

**③ 为什么 SSE 而不是 WebSocket？**

需求是**单向**的（服务端推进度，客户端不发消息）。SSE 在这个场景下全面胜出：原生 `EventSource`、自动重连、走 HTTP 不需要协议升级、经过反向代理更简单。代价是 `EventSource` **不能自定义请求头**，所以 token 只能放 `?token=`——这也是 `/api/tasks/*/stream` 必须在鉴权白名单里、改由 controller 自己验签的原因。

**④ 终态必须 `close()`。**

服务端推完 `done` 就 `complete()`，浏览器 `EventSource` 在 EOF 后会**自动重连**——不 `close()` 就是无限循环。这个坑的隐蔽之处是它不报错，只是浏览器 Network 面板里不断出现新请求。

### 3.4 量化结果

| 指标 | 值 | 怎么来的 |
|---|---|---|
| 并发认领安全性 | **8 线程不重复消费同一 item** | 真库并发测试（H2 测不出来——见 §3.3 的说明和 `03-runbook.md` §6） |
| 建任务死锁 | 修复前 **30 次建任务 2 次失败** → 修复后 **0** | `D-34`，InnoDB 死锁，已压测验证 |
| 轮询间隔 | 500ms | `GenTaskDispatcher.poll()` |
| SSE 心跳 | 20s（`@Scheduled(fixedDelay = 20_000)`） | `SseEmitterRegistry#heartbeat()` |
| SSE 超时 | 30 min | `SseEmitter` timeout |
| 前端静默阈值 | **40s = 2 × 心跳** | 取 1 倍会在正常连接上误杀（心跳与订阅起点不对齐） |
| 重连退避 | 1s → 2s → 4s → 8s → 8s → 8s → 放弃（6 次） | `sse.ts` 的 `BACKOFF_SEQUENCE_S` |
| demo 任务形态 | 1 个 `SUCCESS` + 3 个 `PARTIAL`，9 个 item（含 3 个 `FAILED`） | `V100__demo_data.sql` |

**出处**：`generation/service/{GenTaskDispatcher,ProgressPublisher,SseEmitterRegistry}.java`、`frontend/src/api/sse.ts`、`docs/01-architecture.md` §4.3、§11.1 `D-34`/`D-43`/`D-47`/`D-48`。

---

## 4. 效果与成本可量化：采纳率的分母

### 4.1 问题

"AI 生成测试用例"这个能力，如果只能回答"能生成"，那它和一个随机文本生成器没有区别。要证明它有用，至少得回答三个问题：

1. **生成的东西有人用吗？**（效果）
2. **生成一条要多少钱？**（成本）
3. **系统本身稳不稳？**（质量）

而这三个问题都有"看起来能算、其实算错了"的陷阱。最典型的是采纳率：

```
错误算法：acceptRate = accepted / generated
```

这个算法有个致命特性：**生成量越大，指标越假**。因为 `DRAFT`（生成了但没人看）被算进了分母，所以只要一直生成不评审，指标就会持续下滑——但下滑的原因是"没人评审"，不是"生成得差"。反过来，如果只评审表现好的那几条，指标会虚高。

### 4.2 方案

**① 评审动作即标注，分母只算已评审的。**

| 状态 | 含义 | 进分母？ |
|---|---|---|
| `DRAFT` | 生成了，还没人看 | **否** |
| `ACCEPTED` | 原样采纳 | 是 |
| `EDITED` | 改了之后采纳 | 是（同时单列编辑率） |
| `REJECTED` | 驳回 | 是 |

```
reviewedCount = ACCEPTED + EDITED + REJECTED
acceptRate    = accepted / reviewedCount
```

**同时保留第二个口径** `strictAcceptRate = accepted / generatedCount`，把 `DRAFT` 算进分母。两个数字并列展示，差值本身就是信息：

- `acceptRate` 回答"**已评审的里面有多少真的好**"（质量）
- `strictAcceptRate` 回答"**生成出来的整体有多少直接被采纳**"（质量 × 评审覆盖率）
- 两者差距大 → 有大量 `DRAFT` 积压，该催评审而不是改模型

**② 驳回原因走字典码，自由文本永不进 `GROUP BY`。**

12 个码：`EXPECT_UNCLEAR` / `EXPECT_WRONG` / `STEP_INCOMPLETE` / `PRECONDITION_MISSING` / `NOT_ALIGNED` / `SCENE_MISSING` / `DUPLICATE` / `OUT_OF_SCOPE` / `DATA_UNREALISTIC` / `PRIORITY_WRONG` / `FORMAT_INVALID` / `OTHER`。

`reason_text` 允许自由填写，但**只做展示、不参与聚合**。否则"预期不清晰"会被写成"预期不清"、"预期写得不清楚"、"expect unclear"三种，统计出来是三行。

**③ 成本逐次记账，不在读取侧现算。**

每次模型调用落一条 `llm_call_log`，含 `prompt_tokens` / `completion_tokens` / `cost_micro`（微元，整数）。指标接口严格 `SUM(cost_micro)`，**不按 `model_price` 在查询时重算**。

理由：`model_price` 会变（调价、换模型）。如果读取时现算，那么**历史成本会随着价格表变化而变**——去年的账单今天看是另一个数，这不可接受。写入时定格，才是账。

**④ 分位数，不用平均值。**

延迟用 `p50` / `p95`，不用 `avg`。平均值会被极端值绑架：demo 的 9 个 item 里，8 个落在 2.6~9.1 秒、1 个是 60 秒超时，**平均值 11.1 秒**——它既不接近"正常情况"（中位 4.4 秒），也不接近"最坏情况"（60 秒），是一个谁都不代表的数。

**⑤ 分母为 0 时返回 0 并置标记，不返回 `NaN`。**

`hasReviewData=false` 时前端显示「暂无评审数据」，**不渲染 0%**。0% 会被读成"一条都没采纳"，与"没人评审"是两件完全不同的事。

### 4.3 取舍

**① 双口径而不是单口径，代价是"要解释两个数"。**

只用 `acceptRate` 会掩盖 `DRAFT` 积压；只用 `strictAcceptRate` 会把"没人评审"误判成"质量差"。两个都留，代价是看板上多一个数字、多一句解释。**这个代价必须付**——单口径一定会在一周内被误读一次。

**② `EDITED` 算进分子，但单列编辑率。**

"改了之后采纳"说明用例的**骨架是对的、细节不对**，这仍然是有价值的产出（比从零写好得多）。但如果编辑率很高（比如 60%），说明提示词对细节的约束不够——所以 `editedRate` 必须单独可见，不能被 `acceptRate` 吸收。

**③ 成本 0 必须带成因标注。**

成本为 0 有至少三种原因，含义完全不同：

| 成因 | 含义 | 该怎么办 |
|---|---|---|
| `model_price` 是 0/0 | 该模型没登记价格（如 `mock-model`） | 补价格表 |
| token 确实是 0 | 没真正调用（缓存命中 / 降级路径） | 正常 |
| provider 是 mock | 演示模式 | 正常 |

只显示"0 元"会让人以为"这个系统不花钱"——所以 `costZeroReasons` 必须一起返回。

**④ 不按 `degraded` 拆分指标。**

`degraded=true` 的样本量通常很小（几十条里的几条），拆开算成功率会得到剧烈波动的数字，反而误导。所以 `degraded` 只作为**逐条可见的观测项**，不参与指标拆分。

### 4.4 量化结果

用 demo 数据（`V100__demo_data.sql`）实测，全部可通过接口复核：

| 指标 | 值 |
|---|---|
| `generatedCount` | 30 |
| `draftCount` | 8 |
| `reviewedCount` | **22**（= 12 + 4 + 6） |
| `acceptedCount` / `editedCount` / `rejectedCount` | 12 / 4 / 6 |
| `acceptRate` | **0.727**（12/22） |
| `strictAcceptRate` | **0.545**（12/30） |
| `totalCostMicro` | 41383（≈ ¥0.041） |
| `unitCostMicro` | 41383 / 12 ≈ 3449（≈ ¥0.0034 / 条已采纳用例） |
| `p50Ms` | 4380 |
| `p95Ms` | 60000 |
| 采纳率趋势点数 | **7 个**（跨 7 个自然日） |
| 驳回原因分布 | 5 个码（`EXPECT_WRONG=2` 等） |

> **两个数字要一起看**：`acceptRate=0.727` 与 `strictAcceptRate=0.545` 差 18 个百分点，差的就是那 8 条 `DRAFT`。这个差值不是噪声，它就是"评审覆盖率"的量化。
>
> **`p95=60000` 是样本量造成的**：9 个 item 里 p95 必然落在最大值上，而最大值是那个 60 秒超时样本。`p50=4380` 才代表正常路径。这也正是不用 `avg` 的理由——平均值会给出 11.1 秒这个"谁都不代表"的数：它比中位数高 2.5 倍，比最大值低 5 倍。

**出处**：`GET /api/metrics/{overview,acceptance,reject-reasons,cost,quality}`、`backend/src/main/resources/db/demo/V100__demo_data.sql`、`docs/01-architecture.md` §8.3、`docs/07-incremental-design-t09-t11.md` §4.3–§4.7。

---

## 5. 四条主线之外的两个教训

这两条不属于四大难点，但它们比任何一条技术方案都更能说明这个项目是怎么被做出来的。

### 5.1 「验收在开发机上永远绿」是一类缺陷

有三条验收曾经**永远通过**，而在真实环境里必然失败：

| 验收 | 为什么永远绿 | 怎么修的 |
|---|---|---|
| prod 缺 `DB_PASSWORD` 必须启动失败（`D-68`） | `application.yml` 的 `spring.config.import: optional:file:./.env` 会给占位符兜底，开发机上 `.env` 一定存在 | 改用 `EnvironmentPostProcessor`，只认 OS 环境变量与 `-D` 系统属性，不读 `.env` |
| few-shot 是否真的进提示词（`D-46`） | 靠"增量 token > 116"判别，实测增量 36，判 `INCONCLUSIVE` 而非 `FAIL` | 改成二值判别：标记进素材 → 主调用必返修 |
| H2 上跑并发认领（`D-18`） | H2 的 `SKIP LOCKED` 语义不同，测试"只能测出没有报错，测不出没有重复"，结果永远绿 | 加 `@Tag("mysql")` + `@EnabledIf`，无 MySQL 时**跳过并打 WARN**，不静默 skip |

共同特征是：**它们不是"写错了代码"，而是"测了一件测不出来的事"**。假绿灯比红灯贵得多，因为它会被写进验收结论，然后没人再回头看。

判据：一条验收如果**在开发机上不可能红**，它就不是验收，是装饰。

### 5.2 「类型对得上」不等于「契约对得上」

`D-47`~`D-51` 五条偏差的共同特征是：**`tsc` 不报错、现有测试也不红，表象在网络层、根因在契约层**。

- `done` 帧设计写 `{taskId, status, summary:{...}}`，实现推的是完整 snapshot（无 `summary`）→ 读 `payload.summary` 拿到 `undefined`
- `error` 帧有**两种形状**，靠有无 `code` 判别 → 判错会把"任务失败"当"token 失效"，把用户踢回登录页
- 用例列表设计写 6 个筛选，实现只有 3 个 → 3 个控件永远不生效，接口 200、列表正常
- 编辑设计写 `PATCH`，实现是 `PUT` → `PATCH` 直接 405
- 任务详情设计写含 tokens/cost，实现没有 → 渲染空值，被误判成"后端没算成本"

`D-58` 更极端：后端改异步了，前端类型和渲染还是同步结构，点按钮即 `undefined.map` 整页崩。`tsc` 通过（`post<T>` 的泛型是**断言**不是契约）、101 例测试全绿（没有一条真的点过那个按钮）。

**由此定下的验收纪律**：

| 层次 | 管什么 | 工具 |
|---|---|---|
| 类型 | 编译期形状 | `tsc` |
| 逻辑 | 单元行为 | `mvn test` / `vitest` |
| 装配 | Bean 能不能起来 | **起一次容器** |
| 契约 | HTTP 实际返回什么 | **真打一次接口** |

**四者互不替代。** `D-63` 就是第三层抓出来的：两个各自合法的类撞了 MyBatis 别名，编译通过、325 条单测全绿，**服务起不来**。

**出处**：`docs/01-architecture.md` §11.1、`docs/02-api.md` §0、`docs/03-runbook.md` §4。

---

## 6. 一页速记

```
难点 1 编排层
  问题：LLM 输出是概率性文本，失败是常态
  方案：模板版本化 → Schema 强校验 → 本地修补 → 最多 2 轮返修 → 降级，配 isRetryable 短路 + 错误码穿透
  取舍：不用厂商 JSON mode（绑死 provider）；返修不装 few-shot（避免二次污染）
  量化：CASE_REPAIR 二值判别（有/无），attempts≤3，43 类 363 例全绿

难点 2 上下文
  问题：整篇塞进 prompt 会超窗、稀释注意力、成本随文档长度线性涨
  方案：两级切分（文档→section/operation→test_point），生成阶段不读原文
  取舍：调用次数变多换稳定；取代必须与去重分两个时间尺度
  量化：6 operation → 10 测试点 → 30 用例；重抽 insertedCount=0；幽灵点被 SUPERSEDED 且行仍在

难点 3 异步
  问题：单次 5~30s，同步会打爆线程池
  方案：双表任务机 + 500ms 轮询 + FOR UPDATE SKIP LOCKED + 有界线程池 + SSE
  取舍：不引 MQ（省双写、保三步跑通），代价是多实例不可用（已列已知限制）
  量化：8 线程不重复消费；建任务死锁 2/30 → 0/30；退避 1→2→4→8→8→8

难点 4 可量化
  问题：采纳率算错就失去意义
  方案：分母只算已评审 + 字典码归一化 + 逐次记账 + 分位数 + 零值带成因
  取舍：双口径要解释；EDITED 进分子但单列编辑率；成本不在读取侧现算
  量化：acceptRate 0.727 vs strictAcceptRate 0.545；unitCost ≈ ¥0.0034/条；p50 4380ms
```

---

## 7. 偏差登记：`D-71`

编号沿用 `docs/01-architecture.md` §11.1 的 `D-xx` 序列（该表当前登记到 `D-70`），格式照该表的六列。**登记在此处的理由**：这条偏差改写的不是"一条记录插不插得进"，而是本文件 §2「测试点身份由 `content_hash` 决定」这条结论的边界——两个不同接口的同名同分类点会被判成同一个点。

| 编号 | 涉及文件 | 现状 | 处置 | 取舍与理由 | 验证 |
|---|---|---|---|---|---|
| **D-71** | `backend/src/main/java/com/aittest/testpoint/service/TestPointService.java`（`mergeExtraction`）<br/>`backend/src/main/java/com/aittest/testpoint/domain/TestPointHasher.java`<br/>`backend/src/main/resources/db/migration/V1__schema.sql:125`（`uk_test_point_doc_hash`） | `content_hash = sha256(docId \0 title \0 category)`，唯一键 `uk_test_point_doc_hash (doc_id, content_hash)`，**不含 `source_ref` / `description`** | **已止血（`9dff5ce`）**：并发撞键不再整单元回滚，改为只跳过该条、继续处理剩余 draft | 改哈希组成要配 Flyway 迁移 + 重建唯一索引 + 全量数据回填，属**产品口径变更**而非缺陷修复；给 mock 标题加接口标识绕开碰撞，只会让测试看不见这个缺陷 | 止血由确定性 A/B 探针（真 MySQL 未提交插入 → 行锁 → `commit()` → 真 1062）验证；**语义修复未做、未验证** |

**测试点 `content_hash` 不含 `source_ref`，不同接口抽出的同名同分类测试点会被判成同一个点。**

- **现状**：`content_hash = sha256(docId \0 title \0 category)`，唯一键 `uk_test_point_doc_hash (doc_id, content_hash)`。真实模型输出里"参数校验失败""创建成功"这类同名同分类标题极常见，跨接口碰撞不是理论问题。
- **已止血（`9dff5ce`）**：并发撞键不再整单元回滚，改为跳过该条继续。
- **仍未解决的语义问题**：撞键时该行的归属由**先提交的单元**决定，后到单元对同一逻辑点的描述不会覆盖它；也就是说"两个接口的同名点该不该合并"这个产品决定还没做。
- **为什么本轮不做**：改 `content_hash` 组成要配 Flyway 迁移 + 重建唯一索引 + 全量数据回填，属于产品口径变更而非缺陷修复；且给 mock 标题加接口标识绕开碰撞会让测试看不见这个缺陷。
- **触发条件**：当真实模型开始产出跨接口同名同分类的测试点、且抽取数明显偏小时，这条就要升级为待办。

