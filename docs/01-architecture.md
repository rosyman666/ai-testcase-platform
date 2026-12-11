# AI 测试用例生成与评审平台 — 系统架构设计与任务分解

> 版本：v1.0 ｜ 架构：高见远 ｜ 技术栈基线：Java 17 + Spring Boot 3.3 + MyBatis-Plus + MySQL 8 ｜ Vite + React 18 + MUI + Tailwind + TypeScript
>
> 本文档同时承担两个职责：（1）作为可执行的工程蓝图交付给开发工程师；（2）作为项目的"设计说明"，每条设计决策都给出可追问的论证。

---

## 0. 一页速览

| 维度 | 结论 |
|---|---|
| 系统形态 | 前后端分离的单体应用（单机可跑，无 Redis / MQ / K8s） |
| 后端分层 | controller → service → domain / ai / infra 五层，模块按业务垂直切分（package by feature） |
| 核心难点 1：编排层 | `CaseGenerateOrchestrator` = 模板渲染 + JSON Schema 校验 + `JsonRepairer` + 三次修复重试 + 三级降级 |
| 核心难点 2：数据层 | 两级切分：文档 → 「测试点来源」（OpenAPI 按 operation 切、纯文本文档按 section 切），再按测试点逐条调模型 |
| 核心难点 3：异步流式 | `gen_task` + `gen_task_item` 双表任务机 + `@Scheduled` 轮询认领（`FOR UPDATE SKIP LOCKED`）+ 有界线程池 + SSE 推送 |
| 核心难点 4：评估可观测 | 采纳率分母 = **已评审数**（不含 DRAFT）；驳回原因走**字典码**归一化；成本按 `llm_call_log → task_item → task → doc` 四级归集 |
| 表数量 | 17 张（15 张业务表 + 2 张字典表） |
| REST 接口 | 47 个 + 1 个 SSE 端点 |
| 任务分解 | 14 个任务，最长依赖链 11 个节点，无环（见 §6.1） |

---

## 1. 实现方案与框架选型

### 1.1 技术难点拆解

| # | 难点 | 本质问题 | 本项目的解法 | 一句话总结 |
|---|---|---|---|---|
| 1 | 编排层可靠性 | LLM 输出是**概率性文本**，不是函数返回值 | 提示词模板版本化 + JSON Schema 强校验 + `JsonRepairer` 修补 + 修复式重试 + 三级降级 | "我把 LLM 当成一个**会失败的 RPC**来治理，而不是当成一个函数来调用。" |
| 2 | 上下文组织 | 一份 3000 行 OpenAPI 塞进 prompt 会超窗、会稀释注意力、会让成本失控 | 先做**结构化切分**（文档 → section / operation → test_point），一次调用只处理一个测试点粒度 | "模型的上下文不是越多越好，我先把文档编译成测试点，再让模型做它最擅长的扩写。" |
| 3 | 长耗时异步 | 单次调用 5~30s，HTTP 同步会打爆连接池与用户体验 | 任务表状态机 + 定时轮询认领 + 有界线程池 + 超时重试 + SSE 推流 | "我不引 MQ，用数据库当队列，靠 `SKIP LOCKED` 保证单机多线程安全认领。" |
| 4 | 效果与成本可量化 | 没有标注数据就没有指标，没有指标就不算 AI 工程 | 评审动作即标注；驳回原因字典化；`llm_call_log` 逐次记账 | "我的采纳率分母只算已评审的用例，否则生成量越大指标越假。" |

### 1.2 框架与依赖选型理由

| 能力 | 选型 | 理由 / 替代方案否决原因 |
|---|---|---|
| Web 框架 | Spring Boot 3.3.5 | 基线栈；`RestClient`、`@Scheduled`、`SseEmitter` 原生够用 |
| ORM | MyBatis-Plus 3.5.9 | 单表 CRUD 零 SQL；复杂聚合指标走 XML 手写 SQL，可控可优化。否决 JPA：指标看板的多表聚合用 JPA 很别扭 |
| 建表迁移 | Flyway 10（`flyway-mysql`） | 版本化 DDL 可回放，配合 `V100__demo_data.sql` 一键造演示数据。否决 `schema.sql` 自动执行：无版本、不可增量 |
| 文档解析 | Apache POI `poi-ooxml` 5.4.1（docx）+ 自研 Markdown/TXT/OpenAPI 解析 | 只抽纯文本 + 表格，不做版式还原。否决 mammoth：引入 Node 依赖链 |
| JSON Schema | `networknt:json-schema-validator` 1.5.2 | 支持 Draft 2020-12，能对模型输出做**声明式**校验，schema 文件与代码解耦 |
| Excel 导出 | 阿里 EasyExcel 4.0.3 | 注解式映射、低内存。否决 POI 裸写：样板代码多 |
| JUnit 代码生成 | Square `javapoet` 1.13.0 | 用 AST 生成而不是字符串拼接，天然规避转义/缩进问题 |
| HTTP 客户端（调模型） | OkHttp 4.12.0 | 需要按次设置 read timeout、连接池复用、可选流式。否决 RestClient：超时粒度控制不如 OkHttp 直观 |
| API 文档 | springdoc-openapi 2.6.0 | 自动产出 OpenAPI 3，顺带成为"自带样例输入" |
| 可观测 | Actuator + 自研 `llm_call_log` | 业务级可观测必须自己记账，通用 APM 看不到 token |
| 前端请求 | axios + @tanstack/react-query | query 层天然解决 loading/error/重试/失效，避免手写一堆 `useEffect` |
| 前端状态 | zustand | 只有 auth + 少量 UI 状态，Redux 过重 |
| 图表 | recharts | 与 React 亲和，够画折线/饼图/柱状 |
| 提示通知 | notistack | 与 MUI 同源，`enqueueSnackbar` 一行 |

### 1.3 分层结构

```mermaid
flowchart TB
    subgraph FE["前端 Vite + React 18 + TS"]
        F1["pages / components（MUI + Tailwind）"]
        F2["api 层（axios 封装 + SSE 客户端）"]
        F3["types / hooks / store"]
    end

    subgraph BE["后端 Spring Boot 3.3"]
        C["controller 层<br/>协议适配 · 参数校验 · 统一响应包装"]
        S["service 层<br/>业务编排 · 事务边界 · 跨模块协调"]
        D["domain 层<br/>实体 · 枚举 · 状态机 · 领域规则"]
        A["ai 层<br/>provider 抽象 · 结构化输出 · 提示词模板"]
        I["infra 层<br/>mapper · parser · exporter · scheduler"]
    end

    subgraph EXT["外部依赖"]
        DB[("MySQL 8")]
        LLM["LLM 网关（openai-compatible）<br/>或 MockLlmProvider"]
    end

    F1 --> F2 --> F3
    F2 -->|"REST / SSE"| C
    C --> S
    S --> D
    S --> A
    S --> I
    A --> LLM
    I --> DB
    S --> DB
```

**为什么这样分层（三条硬理由）**

1. **ai 层必须独立成层**，因为它是唯一"不可靠"的依赖。把 provider 抽象、schema 校验、模板渲染全部收在这一层，上层 service 拿到的永远是"已经校验过的 DTO 或明确异常"。这样**换模型供应商只改一个实现类**，业务代码零改动——这就是"可插拔"的物理证据。
2. **domain 与 infra 分离**，是为了让**状态机与指标口径**这类"最容易写散"的逻辑有唯一归属。状态枚举（`common.enums.TaskStatus` / `CaseStatus`）与转移规则（`TaskStateMachine`、`CaseReviewService`）分工明确：**枚举是数据，转移规则是行为**，任何 service 都不能绕过规则直接 UPDATE 状态。枚举本身收敛在 `common/enums`（见 §11.1 D-14），转移规则留在 domain/service 层。
3. **service 层只做编排，不做解析/不做 SQL**。例如 `GenTaskService` 负责"建任务 + 拆 item + 唤醒调度"，具体怎么调模型在 `ai` 层，怎么落库在 `mapper`。这样单测可以只测 `CaseGenerateOrchestrator`，用 Mock provider 完全离线。

**模块边界（package by feature，7 个业务包）**

| 模块 | 职责边界 | 不允许做的事 |
|---|---|---|
| `doc` | 文件接收、格式识别、解析为 section / api_operation | 不允许调用 LLM |
| `testpoint` | 测试点抽取、去重、启停 | 不允许直接生成用例 |
| `generation` | 任务创建、调度、进度、SSE | 不允许写 business 用例内容逻辑（交给 orchestrator） |
| `aicore` | provider、结构化输出、模板、**调用记账** | 不允许访问**业务**表；仅可访问 `prompt_template`（读模板）与 `llm_call_log`（写台账，见 §11.1 D-10）。这两张是"基础设施表"而非业务实体，因此不破坏单向依赖 |
| `case` | 用例存储、评审、标注 | 不允许发起 LLM 调用 |
| `export` | Excel / JUnit 导出 | 不允许改数据状态 |
| `execution` | 结果导入、归因、统计 | 不允许改用例评审状态 |
| `metrics` | 指标与成本聚合（只读） | 不允许写业务表 |

依赖方向严格单向：`controller → service → (domain | aicore | infra)`。`aicore` 不反向依赖任何业务模块，靠 `LlmRequest/LlmResponse` 这组 POJO 通信——这是整个架构里最重要的一条约束。

---

## 2. 文件列表

### 2.1 仓库根目录

```
ai-testcase-platform/
├── README.md                       # 三步启动指南 + 架构图 + 指标口径说明
├── CHANGELOG.md                    # 任务级变更记录（每个任务验收后追加一段）
├── LICENSE                         # MIT
├── .editorconfig                   # 跨编辑器编码/缩进/换行统一（UTF-8 + LF）
├── .env.example                    # 本机环境变量清单（入库）；新增配置项必须先加到这里
├── .gitignore                      # 忽略 target/ node_modules/ 以及 .env（本地真实值，禁止入库）
├── docs/
│   ├── 01-architecture.md          # 本文档（架构 + 任务分解 + §11 实施偏差记录）
│   ├── diagrams/
│   │   ├── class-diagram.mermaid              # 类图（可直接粘到 mermaid live / IDE 插件）
│   │   ├── sequence-doc-to-testpoint.mermaid  # 流程一：上传→解析→抽点
│   │   └── sequence-generate-sse.mermaid      # 流程二：异步生成 + SSE + 降级
│   ├── 02-api.md                   # 接口契约落地版（T14 产出）
│   ├── 03-runbook.md               # 排障手册：常见失败码与处置（T14 产出）
│   └── 04-design-notes.md          # 四大难点的取舍与量化（T14 产出，见 D-69）
├── scripts/
│   ├── init-demo.sh                # 建库 + 跑 Flyway + 灌演示数据
│   └── reset-db.sh                 # 清库重来（演示前必用）
├── backend/
└── frontend/

# ⚠️ 目录树中不存在、但本机会有的文件：
#   .env   —— 本地真实密钥/密码，被 .gitignore 忽略，**永不入库**。
#            由开发者从 .env.example 复制后填值；加载机制见 §8.8。
```

### 2.2 后端目录树

```
backend/
├── pom.xml
└── src/
    ├── main/
    │   ├── java/com/aittest/
    │   │   ├── AiTestApplication.java              # 启动类，@EnableScheduling + @EnableAsync
    │   │   ├── common/
    │   │   │   ├── ApiResponse.java                # 统一响应体 {code,message,data,traceId} ★T01 已交付最小可用版本，T02 在其上扩展，禁止另建同名类
    │   │   │   ├── ErrorCode.java                  # 错误码枚举（唯一真源）
    │   │   │   ├── BizException.java               # 业务异常，携带 ErrorCode + 可读上下文
    │   │   │   ├── GlobalExceptionHandler.java     # @RestControllerAdvice，兜住所有异常映射为 ErrorCode
    │   │   │   ├── PageQuery.java                  # 分页入参基类（page/size/sort，size 上限 100）
    │   │   │   ├── PageResult.java                 # 分页出参 {list,total,page,size}
    │   │   │   ├── IdGen.java                      # 雪花 ID + 业务单号生成（T+yyyyMMdd+6位）
    │   │   │   ├── JsonUtils.java                  # 统一 ObjectMapper（UTC、忽略未知字段、Long→String）
    │   │   │   ├── CodeLabel.java                  # 通用「码+文案」轻量 DTO（code/label），字典接口与所有枚举下拉共用
    │   │   │   └── enums/                          # **全项目枚举唯一真源**（T02 交付）。业务包里禁止另建同义枚举
    │   │   │       ├── CodedEnum.java              # 接口：code() + label() + sortNo()；禁止用 ordinal() 存库
    │   │   │       ├── DocType.java                # MD / TXT / DOCX / OPENAPI_JSON（含扩展名白名单，42002 的唯一判据）
    │   │   │       ├── ParseStatus.java            # PENDING / PARSED / FAILED
    │   │   │       ├── TestPointStatus.java        # ACTIVE / DISABLED / SUPERSEDED
    │   │   │       ├── CaseType.java               # FUNCTIONAL / BOUNDARY / EXCEPTION / SECURITY / PERFORMANCE / COMPATIBILITY
    │   │   │       │                               # 注：测试点分类与用例类型**共用**本枚举（同名字段 category / case_type）
    │   │   │       ├── RiskLevel.java              # HIGH / MEDIUM / LOW
    │   │   │       ├── CaseStatus.java             # DRAFT / ACCEPTED / EDITED / REJECTED（采纳率分母只认后三者，见 §3.2 / §8.3）
    │   │   │       ├── CasePriority.java           # P0 / P1 / P2 / P3
    │   │   │       ├── TaskScene.java              # TESTPOINT_EXTRACT / CASE_GENERATE
    │   │   │       ├── TaskStatus.java             # PENDING / RUNNING / SUCCESS / PARTIAL / FAILED / CANCELED
    │   │   │       ├── ExecutionStatus.java        # PASSED / FAILED / SKIPPED
    │   │   │       └── TriageSource.java           # RULE / LLM / MANUAL
    │   │   ├── config/
    │   │   │   ├── MybatisPlusConfig.java          # 分页插件、乐观锁插件、字段自动填充
    │   │   │   ├── JacksonConfig.java              # Long 序列化为 String；LocalDateTime 为 ISO-8601 UTC ★T01 已交付最小可用版本，T02 在其上扩展，禁止另建同名类
    │   │   │   ├── WebMvcConfig.java               # 注册 AuthInterceptor、CORS、静态资源
    │   │   │   ├── AuthInterceptor.java            # 校验 Bearer Token / SSE 的 ?token=
    │   │   │   ├── AsyncConfig.java                # 生成线程池 + 调度线程池（有界队列 + 拒绝策略）
    │   │   │   ├── AiProperties.java               # @ConfigurationProperties("ai")：provider 链、超时、重试
    │   │   │   ├── ExportProperties.java           # 导出包名、类名规则、Excel 模板路径
    │   │   │   ├── StorageProperties.java          # @ConfigurationProperties("storage")：上传落盘根目录（T03 交付，见 §8.8）
    │   │   │   ├── TimezoneGuard.java              # ApplicationRunner：会话时区非 +00:00 时打 [TZ-GUARD] WARN，不阻断开机（T03）
    │   │   │   └── OpenApiConfig.java              # springdoc 分组与鉴权 scheme
    │   │   ├── auth/
    │   │   │   ├── AuthController.java             # POST /api/auth/login, GET /api/auth/me
    │   │   │   ├── AuthService.java                # 单用户校验（配置化账号 + BCrypt）
    │   │   │   ├── TokenService.java               # HMAC-SHA256 无状态 token 签发/验签
    │   │   │   └── AuthContext.java                # ThreadLocal 持有当前用户
    │   │   ├── doc/
    │   │   │   ├── controller/DocController.java   # 上传/列表/详情/重新解析/删除
    │   │   │   ├── service/DocService.java         # 落盘、格式判定、事务内解析入库
    │   │   │   ├── service/parser/DocumentParser.java      # 接口：supports(type) + parse(bytes)
    │   │   │   ├── service/parser/ParserRegistry.java      # 按 type 路由到具体 parser
    │   │   │   ├── service/parser/MarkdownParser.java      # 按 #/## 切成 section，保留标题层级
    │   │   │   ├── service/parser/TxtParser.java           # 按空行/章节关键字切分
    │   │   │   ├── service/parser/DocxParser.java          # POI 抽段落 + 表格，输出 section
    │   │   │   ├── service/parser/OpenApiParser.java       # 展开 paths → api_operation，$ref 浅解析(≤3层)
    │   │   │   ├── domain/DocSource.java           # 文档主表实体
    │   │   │   ├── domain/DocSection.java          # 文档章节（纯文本文档的切分结果）
    │   │   │   ├── domain/ApiOperation.java        # 接口操作（OpenAPI 的切分结果）
    │   │   │   └── mapper/{DocSourceMapper,DocSectionMapper,ApiOperationMapper}.java
    │   │   │                                          # 注：**不建 doc/domain/DocType.java**，直接复用 common/enums/DocType（见 §11.1 D-14）
    │   │   ├── testpoint/
    │   │   │   ├── controller/TestPointController.java     # POST /extract、GET /、GET /{id}、POST /、PATCH /{id}、POST /batch-status
    │   │   │   ├── service/TestPointService.java           # mergeExtraction（单元级去重合并）+ supersedeMissing（文档级取代）+ CRUD
    │   │   │   │                                          # 注：两者刻意分开——去重跟单元走、取代跟"一整轮抽取"走，时间尺度不同（见 §11.1 D-26）
    │   │   │   ├── service/TestPointExtractService.java    # 抽取内核：渲染→chat→修复→schema 校验→落库；safeExtract 是失败隔离边界（§11.1 D-27）
    │   │   │   ├── service/ExtractPlanner.java             # 把一篇文档切成 N 个待分析单元（OpenAPI 按 operation / 纯文本按 section，不混合）
    │   │   │   ├── domain/TestPoint.java                   # 14 字段实体
    │   │   │   ├── domain/TestPointHasher.java             # content_hash = sha256(doc_id \0 title \0 category)，纯工具
    │   │   │   ├── dto/{TestPointDraft,ExtractUnit,TestPointExtractResult,TestPointExtractReport}.java
    │   │   │   ├── dto/{TestPointVO,TestPointCreateReq,TestPointUpdateReq,BatchStatusReq}.java
    │   │   │   ├── mapper/TestPointMapper.java
    │   │   │   └── # 注：分类与状态**不建本地枚举**，直接用 common/enums/{CaseType,TestPointStatus,RiskLevel}
    │   │   ├── aicore/
    │   │   │   ├── LlmProvider.java                # 接口：name() + supports(model) + chat(LlmRequest)
    │   │   │   ├── LlmRequest.java                 # systemPrompt/messages/temperature/maxTokens/schema/timeoutMs/traceId
    │   │   │   ├── LlmResponse.java                # content/usage/finishReason/latencyMs/rawBody
    │   │   │   ├── LlmMessage.java                 # role + content
    │   │   │   ├── LlmUsage.java                   # promptTokens/completionTokens/totalTokens
    │   │   │   ├── LlmException.java               # 携带 ErrorCode + retryable 标记
    │   │   │   ├── LlmExceptionHandler.java        # @RestControllerAdvice：把 LlmException 的码原样映射（否则静默降级成 50000，见 §11.1 D-25）
    │   │   │   ├── provider/MockLlmProvider.java   # 无 Key 可跑：确定性返回合法 JSON，按输入 hash 选模板
    │   │   │   ├── provider/OpenAiCompatibleProvider.java  # /v1/chat/completions，支持 response_format
    │   │   │   ├── provider/LlmProviderRouter.java # 按 provider 名 + fallback 链选择实现
    │   │   │   ├── provider/LoggingLlmProvider.java # 装饰器：包住真实 provider，成功与异常都写 llm_call_log（见 §11.1 D-10）
    │   │   │   ├── log/LlmCallLog.java             # 调用台账实体（成本与质量真源，由 aicore 记账、metrics 只读聚合）
    │   │   │   ├── log/LlmCallLogMapper.java
    │   │   │   ├── log/{ModelPrice,ModelPriceMapper,ModelPriceCache}.java
    │   │   │   │                                    # 单价表 + 5 分钟 TTL 缓存；costMicro = tokens × 微元/1M
    │   │   │   ├── structured/StructuredOutputParser.java # 去 fence → 截取平衡括号 → 修复 → 校验 → 反序列化
    │   │   │   ├── structured/JsonRepairer.java    # 尾逗号、单引号、缺引号 key、截断补全（**仅对不配平文本**）
    │   │   │   ├── structured/JsonSchemaValidator.java     # networknt，加载 classpath:schema/*.json
    │   │   │   ├── prompt/PromptTemplateController.java    # GET 列表/详情、POST 新建版本、PUT 激活、POST /{id}/preview 试跑
    │   │   │   ├── prompt/dto/{PromptTemplateVO,PromptTemplateDetailVO,PromptTemplateCreateReq,PromptPreviewReq,PromptPreviewVO}.java
    │   │   │   └── prompt/{PromptTemplateService,PromptRenderer,PromptTemplateLoader,PromptTemplate}.java
    │   │   │                                          # Service 查库取活跃版本；Renderer 做 {{var}} 替换；Loader 启动时 seed
    │   │   ├── generation/                             # **T06 已交付 15 个文件**；**T07-1 追加 `service/CaseGenerateHandler`**；T07-2 的 orchestrator 仍待交付
    │   │   │   ├── controller/GenTaskController.java   # POST /api/tasks、GET /{id}、POST /{id}/cancel、GET /{id}/stream（自验 ?token=）
    │   │   │   ├── domain/{GenTask,GenTaskItem}.java   # 任务主表 + 队列表；状态复用 common/enums/{TaskStatus,TaskScene}（D-14）
    │   │   │   ├── dto/{GenTaskCreateReq,GenTaskVO}.java # 显式 VO：实体 LocalDateTime(UTC) → VO Instant（§4.4）
    │   │   │   ├── mapper/{GenTaskMapper,GenTaskItemMapper}.java
    │   │   │   ├── service/GenTaskService.java         # 建任务（刻意不走大事务，D-17）/ claimBatch @Transactional / cancel
    │   │   │   ├── service/GenTaskDispatcher.java      # @Scheduled(fixedDelay=500)，按线程池空闲槽位认领、兜底 catch 只记不抛
    │   │   │   ├── service/GenTaskWorker.java          # 单 item 执行壳：attempts≤3、退避后移 next_run_at、条件更新抢占收尾
    │   │   │   ├── service/ProgressPublisher.java      # 原子 bumpCounters + SSE snapshot/progress/item/done（进度节流 200ms、终态不节流）
    │   │   │   ├── service/SseEmitterRegistry.java     # taskId → emitters，心跳、断线清理、complete
    │   │   │   ├── service/TaskStateMachine.java       # 唯一状态流转判定，非法流转抛 40901；terminalOf 推导 PARTIAL
    │   │   │   ├── service/TaskItemHandler.java        # 场景处理器接口：scene() / execute() / onTaskFinalize()
    │   │   │   ├── service/TestPointExtractHandler.java # T05↔T06 接缝：按 unitRef 抽单元、写 kept_hashes、收尾取代（D-30/D-31）
    │   │   │   ├── service/CaseGenerateHandler.java     # **T07-1**：CASE_GENERATE 场景（测试点 → 用例落库）；幂等 upsert + 有损 steps 映射 + 空产出 E_LLM_EMPTY（契约见 §4.5）
    │   │   │   └── orchestrator/{CaseGenerateOrchestrator,RetryPolicy,DegradePolicy,GenerationContext}.java
    │   │   │                                           # **T07-2 待交付**：三档降级 + 幂等编排 + few-shot 素材库；以上 4 个编排类本次未落地
    │   │   ├── testcase/                                   # **包名是 testcase 不是 case**（`case` 是 Java 保留字，编译期报「需要<标识符>」，见 §11.1 D-38）
    │   │   │   ├── controller/CaseController.java          # **待 T08**：列表/详情/编辑/评审/批量评审
    │   │   │   ├── service/CaseService.java                # **待 T08**：查询与编辑，维护 status
    │   │   │   ├── service/CaseReviewService.java          # **待 T08**：采纳/驳回/编辑三分支 + old/new 快照
    │   │   │   ├── domain/TestCase.java                    # **T07-1**：19 列与 V1 的 test_case 一一对应
    │   │   │   ├── domain/{CaseReview,ReviewAction}.java   # **待 T08**
    │   │   │   │                                       # status/priority/case_type 用 common/enums；RejectReason 字典实体在 system/domain
    │   │   │   ├── dto/CaseDraft.java                      # **T07-1**：模型解析产物，6 字段与 testcase.schema.json 严格对应（**刻意无 confidence**，D-39）
    │   │   │   ├── dto/{TestCaseVO,CaseUpdateReq,ReviewReq}.java # **待 T08**
    │   │   │   └── mapper/{TestCaseMapper.java,CaseReviewMapper.java}
    │   │   │                                               # TestCaseMapper（T07-1）：upsertBatch（ON DUPLICATE KEY UPDATE）+ deleteStaleSeqNo
    │   │   ├── export/
    │   │   │   ├── controller/ExportController.java        # /api/export/cases.xlsx, /api/export/junit.zip
    │   │   │   ├── service/CaseSnapshotBuilder.java        # 组装导出模型（含任务/文档元信息）
    │   │   │   ├── service/ExcelExportService.java         # EasyExcel 双 sheet
    │   │   │   ├── service/JUnitExportService.java         # JavaPoet 生成 @Test 骨架，打包 zip
    │   │   │   ├── support/JUnitNaming.java                # 类名/方法名/包名规则与非法字符转义
    │   │   │   └── support/ExcelColumnDef.java             # 表头常量与样式
    │   │   ├── execution/
    │   │   │   ├── controller/ExecutionController.java     # import/list/detail/failures/remap
    │   │   │   ├── service/ExecutionImportService.java     # 文件识别 → 解析 → 批量入库 → 统计
    │   │   │   ├── service/FailureTriageService.java       # 规则 + 可选 LLM 归因
    │   │   │   ├── service/FailureStatsService.java        # 分类分布、模块分布、Top 失败
    │   │   │   ├── parser/ResultParser.java                # 接口
    │   │   │   ├── parser/JUnitXmlParser.java              # StAX 流式解析 testsuite/testcase/failure
    │   │   │   ├── parser/CsvResultParser.java             # 列名容错（class/name/status/时间）
    │   │   │   ├── domain/{ExecutionRun,ExecutionResult}.java
    │   │   │   │                                       # status 用 common/enums/ExecutionStatus；FailureCategory 字典实体在 system/domain
    │   │   │   └── mapper/{ExecutionRunMapper,ExecutionResultMapper}.java
    │   │   ├── metrics/
    │   │   │   ├── controller/MetricsController.java       # overview/acceptance/cost/quality
    │   │   │   ├── service/MetricsService.java             # 采纳率、编辑率、失败率、耗时 p50/p95
    │   │   │   ├── service/CostService.java                # token 与成本按 task/day/model 归集
    │   │   │   ├── service/ModelPriceService.java          # 单价表读取 + 本地缓存（TTL 5min）
    │   │   │   ├── domain/{ModelPrice,MetricSnapshot}.java
    │   │   │   ├── dto/{OverviewVO,AcceptancePointVO,CostPointVO,QualityVO}.java
    │   │   │   └── mapper/{ModelPriceMapper,MetricSnapshotMapper}.java
    │   │   │                                               # 注：LlmCallLog 实体与 mapper 已移至 aicore/log（见 §11.1 D-10）
    │   │   │                                               # 注：T11 按**实时聚合**实现——未建 ModelPriceService（单价缓存已在 aicore/log/ModelPriceCache）
    │   │   │                                               #     、未建 ModelPrice / MetricSnapshot 实体与 mapper（metric_snapshot 表已建但 MVP 不物化）
    │   │   │                                               #     §6 T11 行文件清单里的 ModelPriceService.java 同属早期规划，T11 未建该类
    │   │   ├── system/                             # 系统与字典：**只读字典的唯一归属地**（T02 交付）
    │   │   │   ├── HealthController.java           # GET /api/health（不鉴权）★T01 新增（不在 T02 范围内）。
    │   │   │   │                                   # 后续扩展只加 dbOk/provider 探测，禁止重写路由
    │   │   │   ├── ConfigController.java           # GET /api/config/public（前端需要的枚举字典与开关）
    │   │   │   ├── DictController.java             # GET /api/dict/reject-reasons, /api/dict/failure-categories
    │   │   │   ├── domain/{RejectReason,FailureCategory}.java   # 两张字典表的实体（code/label/category|severity/sortNo/enabled）
    │   │   │   ├── mapper/{RejectReasonMapper,FailureCategoryMapper}.java  # 仅被 system 内部与 metrics 只读引用
    │   │   │   ├── service/ConfigService.java      # 白名单化输出公开配置（禁止整包 dump）
    │   │   │   ├── service/DictService.java        # 字典全量查询 + 本地缓存（TTL 5min）
    │   │   │   └── dto/PublicConfigVO.java         # /api/config/public 的出参契约
    │   │   │                                       # 注：testcase / execution 包**不要**再建 RejectReason/FailureCategory/Mapper（见 §11.1 D-15）
    │   │   └── logging/TraceFilter.java            # 生成 traceId 注入 MDC，响应头 X-Trace-Id
    │   │                                           # ★T01 已交付最小可用版本，T02 在其上扩展，禁止另建同名类
    │   └── resources/
    │       ├── application.yml                     # 公共配置（不含密钥）
    │       ├── application-dev.yml                 # 本地 MySQL + mock provider
    │       ├── application-prod.yml                # T14 交付：生产 profile，密钥全部走环境变量，禁止任何默认值兜底（见 §11.1 D-09）
    │       ├── prompts/
    │       │   ├── testpoint_extract.v1.md         # 测试点抽取模板（含 few-shot）
    │       │   ├── case_generate.v1.md             # 用例生成模板（含 JSON 输出约束 + few-shot）
    │       │   ├── case_repair.v1.md              # 修复式重试模板（贴错误 + 原输出，要求只回正确 JSON）
    │       │   └── failure_triage.v1.md            # 失败归因模板（可选能力，规则兜底）
    │       ├── schema/
    │       │   ├── testpoint.schema.json           # 测试点数组的 JSON Schema
    │       │   └── testcase.schema.json            # 用例数组的 JSON Schema
    │       ├── mapper/{GenTaskMapper.xml,GenTaskItemMapper.xml,TestCaseMapper.xml,LlmCallLogMapper.xml,MetricsMapper.xml}
    │       │                                       # 复杂聚合 SQL；**T06 已交付前两个**：GenTaskItemMapper.xml 的
    │       │                                       # FOR UPDATE SKIP LOCKED 认领（nowUtc 参数化）、GenTaskMapper.xml 的
    │       │                                       # 原子 bumpCounters 与带状态守卫的 markTerminal
    │       └── db/
    │           ├── migration/
    │           │   ├── V1__schema.sql              # 15 张业务表 DDL + 索引
    │           │   ├── V2__dict_and_config.sql     # 驳回原因、失败分类、模型单价、默认模板、默认账号
    │           │   ├── V3__seed_admin_user.sql     # 种子账号（时间列省略 INSERT，由 DDL 默认值填）
    │           │   ├── V4__fix_storage_path_comment.sql  # 覆盖 storage_path 列注释；**已应用的迁移文件一个字符都不许改**（Flyway CRC32 校验）
    │           │   └── V5__gen_task_item_unit_ref.sql    # **T06**：unit_ref / kept_hashes / uk_gen_task_item_task_unit（D-31）
    │           │   └── V6__gen_task_unit_ref_and_produced.sql # **T06 收尾**：gen_task 补 produced_items（D-34 相关，产出≠采纳）；unit_ref 64→200（D-31 补丁，防无 operationId 时 1406）
    │           └── demo/
    │               └── V100__demo_data.sql         # 1 份 OpenAPI + 1 个已完成任务 + 30 条用例 + 1 次执行结果
    └── test/
        ├── java/com/aittest/
        │   ├── doc/DocxParserTest.java
        │   ├── doc/OpenApiParserTest.java
        │   ├── aicore/StructuredOutputParserTest.java      # 坏 JSON 全家桶（fence/尾逗号/截断/单引号）
        │   ├── aicore/MockProviderTest.java
        │   ├── generation/CaseGenerateOrchestratorTest.java # 三档降级分支
        │   ├── generation/service/{GenTaskServiceTest,GenTaskWorkerTest,TaskCreateDeadlockRetryTest,CancelInFlightRaceTest}.java # T06 验收：状态机/退避/NPE 兜底/建任务死锁重试/取消竞态
        │   ├── generation/controller/GenTaskControllerStreamAuthTest.java # T06：SSE 无 token/owner 鉴权（覆盖 D-35 的服务端部分）
        │   ├── generation/service/CaseGenerateHandlerTest.java # **T07-1**：6 例（正常落库 / 测试点不存在 / unit_ref 缺失 / 空产出 E_LLM_EMPTY / attemptNo=attempts+1 / 重跑裁尾）
        │   ├── metrics/MetricsServiceTest.java             # 采纳率口径（含 EDITED 场景）
        │   ├── export/JUnitExportServiceTest.java          # 生成代码可编译
        │   └── api/ApiSmokeIT.java                         # mock 全链路：上传→抽点→生成→评审→导出→导入
        └── resources/
            ├── application-test.yml         # H2(MySQL 模式) + mock provider
            └── fixtures/{sample-openapi.json, sample.docx, junit-result.xml, result.csv}
```

### 2.3 前端目录树

```
frontend/
├── package.json
├── vite.config.ts                    # alias @、dev proxy → localhost:8080、SSE 不缓冲
├── tsconfig.json
├── tsconfig.node.json
├── tailwind.config.js                # corePlugins.preflight = false（与 MUI 共存的关键）
├── postcss.config.js
├── vitest.config.ts
├── index.html
├── .env.example                      # VITE_API_BASE
└── src/
    ├── main.tsx                      # QueryClientProvider + SnackbarProvider + ThemeProvider + Router
    ├── App.tsx                       # AppShell 挂载 + 路由出口
    ├── theme.ts                      # MUI 主题（中文字体栈、紧凑密度、Chip 色板）
    ├── index.css                     # Tailwind 三件套 + 少量全局变量
    ├── vite-env.d.ts
    ├── api/
    │   ├── http.ts                   # axios 实例：baseURL、token 注入、{code,data} 解包、401 跳登录、错误归一化
    │   ├── sse.ts                    # EventSource 封装：token query、事件分发、断线退避重连、快照回放
    │   ├── auth.ts
    │   ├── doc.ts
    │   ├── testpoint.ts
    │   ├── task.ts
    │   ├── cases.ts
    │   ├── exportApi.ts
    │   ├── execution.ts
    │   ├── metrics.ts
    │   └── prompt.ts
    ├── types/
    │   ├── common.ts                 # ApiResponse、PageResult、枚举字典类型
    │   ├── doc.ts
    │   ├── task.ts
    │   ├── cases.ts
    │   ├── execution.ts
    │   └── metrics.ts
    ├── store/
    │   └── authStore.ts              # zustand：token 持久化 localStorage、登录态、登出
    ├── hooks/
    │   ├── useTaskStream.ts          # SSE 订阅 + 进度状态 + 完成回调
    │   ├── usePagedQuery.ts          # 统一分页/筛选 → react-query
    │   └── useDict.ts                # 字典拉取与缓存
    ├── components/
    │   ├── layout/
    │   │   ├── AppShell.tsx          # SideNav + TopBar + 内容区
    │   │   ├── SideNav.tsx           # 6 个模块导航
    │   │   └── TopBar.tsx            # 面包屑 + 环境标识 + 登出
    │   ├── common/
    │   │   ├── DataTable.tsx         # 泛型表格：列定义 + 分页 + 空态 + 骨架屏
    │   │   ├── StatusChip.tsx        # 任务/用例/结果状态统一色板与文案
    │   │   ├── EmptyState.tsx
    │   │   ├── ErrorBoundary.tsx
    │   │   ├── ConfirmDialog.tsx
    │   │   ├── JsonViewer.tsx        # 用例步骤/模型原始输出查看
    │   │   └── PageHeader.tsx
    │   └── charts/ChartCard.tsx      # 统一图表容器（标题/单位/加载/空态）
    ├── pages/
    │   ├── Login.tsx
    │   ├── docs/{DocList.tsx, DocUploadDialog.tsx, DocDetail.tsx}
    │   ├── testpoints/TestPointReviewPage.tsx      # 表格内启停 + 分类筛选 + 手动补点
    │   ├── tasks/{TaskList.tsx, TaskCreateDialog.tsx, TaskDetail.tsx, ProgressTimeline.tsx}
    │   ├── cases/{CaseBoard.tsx, CaseReviewDrawer.tsx, RejectReasonPicker.tsx, CaseExportDialog.tsx}
    │   ├── execution/{ExecutionList.tsx, ExecutionDetail.tsx, FailurePie.tsx}
    │   ├── metrics/{OverviewDashboard.tsx, AcceptanceChart.tsx, CostChart.tsx}
    │   └── prompts/PromptTemplateList.tsx          # 模板查看/编辑/切版本
    └── routes/index.tsx                            # 路由守卫与懒加载注册的**唯一入口**，page 组件不得自建路由
                                                    # 路由是应用级基础设施，不属于 pages（pages 下全部是页面组件）
                                                    # **新增页面的固定动作**：在本文件加一条路由 + 在 pages/ 下建组件，两步缺一不可
                                                    # **T12 重排路由时只能搬运、不得改变已有路径**——路径是文档、快捷方式、
                                                    # 已导出报告里的外部契约，一改全失效
```

---

## 3. 数据结构设计

### 3.1 ER 图

```mermaid
erDiagram
    APP_USER ||--o{ DOC_SOURCE : uploads
    APP_USER ||--o{ CASE_REVIEW : performs
    DOC_SOURCE ||--o{ DOC_SECTION : contains
    DOC_SOURCE ||--o{ API_OPERATION : contains
    DOC_SOURCE ||--o{ TEST_POINT : produces
    API_OPERATION ||--o{ TEST_POINT : scopes
    DOC_SECTION ||--o{ TEST_POINT : scopes
    DOC_SOURCE ||--o{ GEN_TASK : triggers
    PROMPT_TEMPLATE ||--o{ GEN_TASK : applied
    GEN_TASK ||--o{ GEN_TASK_ITEM : splits
    TEST_POINT ||--o{ GEN_TASK_ITEM : per_point
    GEN_TASK_ITEM ||--o{ TEST_CASE : generates
    GEN_TASK ||--o{ TEST_CASE : aggregates
    TEST_CASE ||--o{ CASE_REVIEW : reviewed
    REJECT_REASON ||--o{ CASE_REVIEW : categorized
    GEN_TASK_ITEM ||--o{ LLM_CALL_LOG : emits
    GEN_TASK ||--o{ LLM_CALL_LOG : rolls_up
    MODEL_PRICE ||--o{ LLM_CALL_LOG : prices
    EXECUTION_RUN ||--o{ EXECUTION_RESULT : contains
    TEST_CASE |o--o| EXECUTION_RESULT : mapped_by
    FAILURE_CATEGORY ||--o{ EXECUTION_RESULT : triaged
    GEN_TASK |o--o| METRIC_SNAPSHOT : materialized

    APP_USER {
        bigint id PK
        varchar username
        varchar password_hash
        varchar display_name
        tinyint enabled
        datetime created_at
    }

    DOC_SOURCE {
        bigint id PK
        varchar doc_no
        varchar name
        varchar doc_type
        bigint file_size
        varchar file_hash
        varchar storage_path
        varchar parse_status
        varchar parse_error
        int section_count
        int operation_count
        bigint created_by FK
        tinyint deleted
        datetime created_at
    }

    DOC_SECTION {
        bigint id PK
        bigint doc_id FK
        varchar heading
        int level
        int seq_no
        mediumtext content
    }

    API_OPERATION {
        bigint id PK
        bigint doc_id FK
        varchar method
        varchar path
        varchar operation_id
        varchar summary
        varchar tags
        mediumtext request_schema
        mediumtext response_schema
        mediumtext param_schema
        int seq_no
    }

    TEST_POINT {
        bigint id PK
        bigint doc_id FK
        bigint operation_id FK
        bigint section_id FK
        varchar title
        varchar category
        varchar risk_level
        mediumtext description
        varchar source_ref
        varchar status
        varchar prompt_version
        varchar content_hash
        datetime created_at
    }

    PROMPT_TEMPLATE {
        bigint id PK
        varchar code
        int version
        varchar scene
        varchar name
        mediumtext content
        varchar output_schema
        varchar model_hint
        tinyint is_active
        datetime created_at
    }

    GEN_TASK {
        bigint id PK
        varchar task_no
        varchar scene
        bigint doc_id FK
        bigint template_id FK
        varchar provider
        varchar model
        varchar status
        int total_items
        int done_items
        int success_items
        int failed_items
        int accepted_cases
        int progress
        int retry_round
        varchar error_code
        varchar error_msg
        datetime deadline_at
        datetime started_at
        datetime finished_at
        bigint created_by FK
    }

    GEN_TASK_ITEM {
        bigint id PK
        bigint task_id FK
        bigint test_point_id FK
        varchar status
        int attempts
        int case_count
        tinyint degraded
        varchar error_code
        varchar error_msg
        int prompt_tokens
        int completion_tokens
        bigint cost_micro
        int latency_ms
        datetime next_run_at
        varchar worker_id
        datetime started_at
        datetime finished_at
    }

    TEST_CASE {
        bigint id PK
        bigint task_id FK
        bigint task_item_id FK
        bigint test_point_id FK
        bigint doc_id FK
        int seq_no
        varchar title
        mediumtext precondition
        mediumtext steps
        mediumtext expected
        varchar priority
        varchar case_type
        varchar status
        decimal confidence
        varchar prompt_version
        varchar model
        varchar content_hash
        datetime created_at
        datetime updated_at
    }

    CASE_REVIEW {
        bigint id PK
        bigint case_id FK
        varchar action
        varchar reject_reason_code FK
        varchar reason_text
        mediumtext old_content
        mediumtext new_content
        bigint reviewer_id FK
        datetime created_at
    }

    REJECT_REASON {
        varchar code PK
        varchar label
        varchar category
        int sort_no
        tinyint enabled
    }

    LLM_CALL_LOG {
        bigint id PK
        bigint task_id FK
        bigint task_item_id FK
        varchar trace_id
        varchar scene
        varchar provider
        varchar model
        int prompt_tokens
        int completion_tokens
        bigint cost_micro
        int latency_ms
        int attempt_no
        varchar status
        varchar error_code
        tinyint degraded
        datetime created_at
    }

    MODEL_PRICE {
        bigint id PK
        varchar model
        int input_price_micro
        int output_price_micro
        varchar currency
        date effective_from
        tinyint enabled
    }

    EXECUTION_RUN {
        bigint id PK
        varchar run_no
        varchar name
        varchar source_type
        varchar file_name
        int total_count
        int passed_count
        int failed_count
        int skipped_count
        int mapped_count
        bigint duration_ms
        datetime created_at
    }

    EXECUTION_RESULT {
        bigint id PK
        bigint run_id FK
        varchar class_name
        varchar case_name
        varchar status
        bigint duration_ms
        mediumtext failure_message
        mediumtext stack_trace
        bigint case_id FK
        varchar failure_category FK
        varchar triage_source
        datetime created_at
    }

    FAILURE_CATEGORY {
        varchar code PK
        varchar label
        varchar severity
        int sort_no
        tinyint enabled
    }

    METRIC_SNAPSHOT {
        bigint id PK
        date stat_date
        bigint doc_id FK
        bigint task_id FK
        int generated_cases
        int accepted_cases
        int edited_cases
        int rejected_cases
        bigint total_cost_micro
        int avg_latency_ms
        datetime created_at
    }
```

### 3.2 关键表字段与索引说明

| 表 | 关键字段 | 索引 | 设计要点 |
|---|---|---|---|
| `doc_source` | `file_hash`（SHA-256 前 32 位）、`storage_path`、`parse_status`、`deleted` | `uk(doc_no)`、`idx(created_at)`、`idx(file_hash)`、`idx(parse_status)` | `file_hash` 用于**重复上传秒回**（同内容直接复用解析结果，省一次 LLM 钱）；`storage_path` 记录落盘路径（原始文件可回溯，重解析不必让用户重传），**存的是相对 `storage.dir` 根的路径**（如 `docs/20260701/<uuid>.md`），读取时拼回；**不许存绝对路径**——绝对路径会把"根在当前机器上的取值"烧进每一行，于是"文件在哪"有了两个真源（配置 + 列值），换机器后全部失效，README 承诺的"新机器三步跑通"就不成立。早期版本写入的绝对路径行由双模式读取兼容（`Path.isAbsolute()` 则原样用），退役条件见 §9；`parse_status` = PENDING/PARSED/FAILED；`deleted` 为软删标记，由 MyBatis-Plus 逻辑删除接管（`logic-delete-field: deleted`），**手写 SQL 必须自己带 `deleted = 0`**，`DELETE` 端点只改标记不删行。<br/>**软删恢复（重要）**：`upload` 按 `file_hash` 查重时**必须绕过逻辑删过滤** —— 逻辑删除只注入到 `BaseMapper` 的内置方法，因此这里要用**手写 XML / `@Select` 自定义 SQL**（`WHERE file_hash = #{hash}`，**不带** `deleted` 条件），不能用 `LambdaQueryWrapper`。命中 `deleted=1` 的记录则**复用该记录并恢复**：置 `deleted=0`、重解析覆盖 `doc_section`/`api_operation`、不新建记录。理由见 §3.2.2 |
| `api_operation` | `method`+`path` 唯一确定一个接口 | `idx(doc_id, seq_no)`、`uk(doc_id, method, path)` | 这是"按接口维度切分调用"的物理载体；`request_schema` 存已裁剪的 JSON 片段（避免 $ref 循环） |
| `test_point` | `content_hash` = sha256(doc_id+title+category) | `idx(doc_id, status)`、`uk(doc_id, content_hash)` | **幂等去重**：重复抽取不产生重复点，老数据置 SUPERSEDED；`prompt_version` 记录是哪版模板抽出来的，便于回溯模板质量 |
| `prompt_template` | `code`+`version`、`is_active`、`model_hint` | `uk(code, version)`、`idx(code, is_active)`、`idx(scene)` | 同 code 只有一条 `is_active=1`（service 层保证，DB 不加唯一约束以便历史版本共存）；`model_hint` 来自模板 front-matter，仅作"推荐模型"提示，**不参与路由决策**（路由由任务参数或配置决定），避免模板改动意外改变成本模型 |
| `gen_task` | `scene`、`status`、`progress`、`deadline_at` | `idx(status, created_at)`、`idx(scene, status)`、`uk(task_no)` | `scene` = `TESTPOINT_EXTRACT` / `CASE_GENERATE`，让两类异步任务**复用同一套状态机、调度器与 SSE**；`progress` 是**冗余字段**（0-100），为了列表页不聚合子表；`deadline_at` 是任务级超时，防止僵尸任务 |
| `gen_task_item` | `status`、`next_run_at`、`worker_id`、`attempts`、`degraded` | `idx(status, next_run_at)` ← **认领索引，最重要**、`idx(task_id, status)`、`uk(task_id, test_point_id)` | 认领 SQL：`SELECT id FROM gen_task_item WHERE status='PENDING' AND next_run_at<=NOW() ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED`，靠 MySQL 8 行锁跳过，天然支持多线程/多实例；`degraded=1` 表示"宽松解析降级产出"，是**区分正常产出与兜底产出的开关**，指标可按它拆开看 |
| `test_case` | `status`、`seq_no`、`content_hash`、**`confidence`** | `idx(task_id, status)`、`idx(test_point_id)`、`uk(task_item_id, seq_no)` | `status` = DRAFT/ACCEPTED/EDITED/REJECTED。**统计分母只认后三者**。<br/>**`confidence` 是「解析保真度」，不是「模型自评置信度」**（§11.1 D-39）：`1.000` = 解析完整未截断、`0.500` = 降级解析（宽松兜底）、`NULL` = 未评估。**它不是内容质量分，任何人不得用它做用例排序或抽检依据**。注意 `V1__schema.sql` 里该列的注释仍写着"模型自评置信度"，**那处注释已过时**（改注释要新增 V7，不值当）。<br/>**`steps` 是有损映射**（D-40）：schema 定义为 `string[]`（一步一个动作），落库为 `[{"no":1,"action":"…","data":""}]`，**`data` 恒空串**——模型没有真实接口的字段定义，让它编请求体只会产出幻觉数据 |
| `case_review` | `action`、`reject_reason_code`、`old_content`/`new_content` | `idx(case_id, created_at)`、`idx(reject_reason_code)` | **只追加不更新**，是标注数据的唯一真源；用例当前状态是"最后一条 review 的投影" |
| `llm_call_log` | `cost_micro`、`prompt_tokens`、`attempt_no`、`trace_id`、`degraded` | `idx(task_id)`、`idx(created_at)`、`idx(model, created_at)`、`idx(trace_id)` | **每次 HTTP 调用一行**（含失败），失败也要记账（tokens 可能已消耗）；`cost_micro` 用整数存"百万分之一元"避免浮点误差；`degraded` 让成本台账能区分"正常调用"与"降级/兜底调用"的成本，否则降级率上去了也看不出来；`idx(trace_id)` 支持按 `X-Trace-Id` 反查一次请求的全部模型调用 |
| `model_price` | `input_price_micro`/`output_price_micro`（每 1M token 的微元） | `uk(model, effective_from)` | 单价可变 → 用生效日期做版本，历史成本不因调价而失真 |
| `execution_result` | `failure_category`、`case_id`、`triage_source` | `idx(run_id, status)`、`idx(run_id, failure_category)`、`idx(case_id)` | `case_id` 允许 NULL（映射不上就空着，逼着暴露映射率）；`triage_source` = RULE / LLM / MANUAL，归因可追溯来源 |
| `reject_reason` / `failure_category` | `code`（英文枚举，主键） | PK | **归一化的关键**：统计只按 `code` 聚合，自由文本永不进 GROUP BY |

#### 3.2.1 全局时间戳与软删约定（逐类表说明）

| 表类别 | `created_at` | `updated_at` | 说明 |
|---|---|---|---|
| 可变业务表（9 张）<br/>`app_user` `doc_source` `test_point` `prompt_template` `gen_task` `gen_task_item` `test_case` `model_price` `execution_run` | ✅ `DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` | ✅ `DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)` | `BaseMapper` 路径由 `MetaObjectHandler` 自动填充，**业务代码禁止手写**；**手写 XML（如 `TestCaseMapper.upsertBatch`）根本不经过 `MetaObjectHandler`，必须显式赋值 UTC**（应用连接已钉 `+00:00`，故写 `CURRENT_TIMESTAMP(3)` 即 UTC；连接池外的 CLI / 运维脚本必须写 `UTC_TIMESTAMP(3)`，见 §3.2.2 步骤 3 与 §3.2.1.2）。**这句话不是冗余，别顺手删**：`ON DUPLICATE KEY UPDATE` 里的 `updated_at = CURRENT_TIMESTAMP(3)` 一旦省掉，**值完全相同的 UPDATE 会被 MySQL 整行跳过、`ON UPDATE` 不触发**，于是"这条用例被重新生成过"这个事实在数据里彻底消失（`t07upsert.py` ⑥ 的唯一观测手段就是它）；删掉不会立刻报错，只会让重生成的痕迹静默消失——**"删了也不红"的护栏最危险** |
| 只追加表（6 张）<br/>`doc_section` `api_operation` `case_review` `llm_call_log` `execution_result` `metric_snapshot` | ✅ 同上 | ❌ **刻意不设** | 写入后语义上不可变；不设 `updated_at` 等于在表结构上承诺"这些行不会被改"，也让误改无处藏身 |
| 静态字典表（2 张）<br/>`reject_reason` `failure_category` | ❌ 无 | ❌ 无 | 字典随 Flyway 脚本发版，不随时间演化，加时间戳只是噪音 |
| 所有 `DATETIME(3)` 一律存 **UTC**。**注意 `DEFAULT CURRENT_TIMESTAMP(3)` 取的是「会话时区」时间，光配 `serverTimezone=UTC` 不管用**（它只告诉驱动「怎么解读 DATETIME」，不修改会话 `time_zone`）。必须**两处**同时锁死：① JDBC URL `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`（Connector/J 8.0.23+，本项目 8.4.0 满足）→ 强制会话 `time_zone='+00:00'`；② Jackson `spring.jackson.time-zone: UTC`。**DDL 默认值与写库 SQL 不需要、也不应该动**——它们用 `CURRENT_TIMESTAMP(3)` / `NOW(3)`，与会话同源，① 生效即为 UTC（用途分工见 §3.2.1.1）。两者缺一就会出现"DDL 默认值写本地 +08、应用按 UTC 读出"→ 数据看起来在**未来 8 小时**。**定稿（方案 A）：DDL 一律 `DEFAULT CURRENT_TIMESTAMP(3)` + `ON UPDATE CURRENT_TIMESTAMP(3)`，现状 25 处默认值 / 9 处 `ON UPDATE` 一个字都不要改；但 DDL 只是兜底，真正的护栏是两条——JVM 侧（`AuditMetaObjectHandler` 固定 `ZoneOffset.UTC`）与 DB 侧（连接层钉会话 UTC + `TimezoneIT` 断言），二者互不替代（详见 §3.2.1.1）。** 为什么不改成 `DEFAULT (UTC_TIMESTAMP(3))`：`ON UPDATE` 语法上换不动，只换 DEFAULT 必然变成"插入 UTC / 更新会话"的双轨，问题更难查 | | | |

**为什么这条值得单独记一笔**：MySQL 默认 `@@global.time_zone = SYSTEM`，开发机上是 +08。此时 `NOW(3)` = `11:31`、`UTC_TIMESTAMP(3)` = `03:31`，两者并存**不会报任何错**，只会让 `created_at` 全是"未来时间"。一旦上线到 UTC 机器，同一份代码行为又变了——所以这不是"本地环境问题"，是**口径没锁死**的问题。验证命令：`SELECT @@global.time_zone, @@session.time_zone, NOW(3), UTC_TIMESTAMP(3);`（会话应为 `+00:00`，两个时间应相同）。

#### 3.2.1.1 两个时间来源 + 两条护栏（"单轨"直觉为什么会骗人）

**先纠正本节早期版本的一处错误结论**：原来写的是「时区唯一真源 = 连接层钉会话 UTC，DDL 默认值随会话走所以自动正确」。这不完整——**它把 JVM 侧整个漏掉了**。

真实模型是**两个独立时间来源**：

| 来源 | 覆盖哪些写入 | 生效条件 | 失效后果 |
|---|---|---|---|
| **JVM 时钟**（`AuditMetaObjectHandler`，`MybatisPlusConfig` 内） | 走 MyBatis-Plus 的 insert / update —— **绝大多数业务写入** | 填充器里 `LocalDateTime.now(ZoneOffset.UTC)` | 机器 `TZ`、容器 `-Duser.timezone`、或有人写成无 Zone 的 `now()` → **业务数据整体偏** |
| **DB 会话时区** | ① 迁移脚本省略时间列的 INSERT（如 `V3__seed_admin_user.sql`）② 业务代码里的手写 `UPDATE` ③ 任何手写 SQL / 人工连库 | JDBC `forceConnectionTimeZoneToSession=true` 钉住会话 | 某条连接没钉住 → **只有这些路径偏，业务写入反而正常** |

**两条护栏互不替代**：连接层钉住了但 JVM 用了本地时区，业务数据照样偏；JVM 对了但手写 SQL 那条连接没钉住，种子数据与手写更新会偏。**必须两条都在。**

**"单轨"直觉为什么会骗人** —— 这句话是本节最该记住的：直觉假设「所有写入都走同一条路」，于是推出「会话漂了两处一起漂、断言一定抓得住」。实际是「MP 走 JVM 时钟、裸 SQL 走会话时区」两条路，**只有两者都对齐 UTC 时才收敛**；一旦会话漂了，只有后一条路漂 —— 这是**混合，不是单轨**。而断言若打在 MP 写的字段上（`created_at`），恰好测的是唯一不受影响的那条，于是"会话漂了它照样绿"。**断言必须打在非 MP 路径产出的值上，或者干脆直接问数据库。**

（本节模型改过三次，每次都是代码/实测推翻纸面推理：① "默认值由服务端求值、连接层管不到"——错；② "DDL 随会话走所以单轨"——不完整；③ 现版本"两个来源 + 两条护栏"。）

**判据只有一个：审计时间永远存 UTC 墙上时间。** 所以问题不是"跟着谁走"，而是"谁写都要写 UTC"：

| 写入路径 | 应该怎么写 |
|---|---|
| MP insert / update | 交给 `AuditMetaObjectHandler`（JVM 时钟 UTC），**业务代码禁止手写** |
| 业务代码里的手写 `UPDATE`（如 §3.2.2 步骤 3，**该示例运行在已钉 `+00:00` 的应用连接上，`NOW(3)` 与 `UTC_TIMESTAMP(3)` 等价**） | **必须显式 `updated_at = UTC_TIMESTAMP(3)`** —— 它绕过了填充器，不能依赖会话 |
| 迁移脚本省略时间列的 INSERT | 依赖 DDL 默认值（Flyway 与业务共用同一 DataSource，会话已钉住） |
| 人工连库 / 运维脚本 | 见 §3.2.1.2 |

**DDL 侧仍然一个字都不要改**：`DEFAULT CURRENT_TIMESTAMP(3)` + `ON UPDATE CURRENT_TIMESTAMP(3)`（现状 **25 处默认值 / 9 处 `ON UPDATE`**）。为什么不改成 `DEFAULT (UTC_TIMESTAMP(3))` 做"双重保险"——`ON UPDATE` 子句**只接受 `CURRENT_TIMESTAMP[(fsp)]`、不接受括号表达式**（实测 MySQL 8.0.45：`ON UPDATE (UTC_TIMESTAMP(3))` 与 `ON UPDATE UTC_TIMESTAMP(3)` 均 `ERROR 1064`），所以 DEFAULT 是**唯一换得动的一半**，换完就变成"插入 UTC / 更新会话"的双轨，比不改更糟。**9 处 `ON UPDATE` 列在会话已钉住的前提下是安全的，不要动。**

#### 3.2.1.2 缺口：绕过连接池的人工写库

方案 A 的前提是"写库的连接都来自我们的池"。**mysql CLI / Navicat / 运维脚本 / 数据修复 SQL 默认会话是 `SYSTEM(+08)`**，此时任何 `UPDATE` 都会让 `updated_at` 的 `ON UPDATE CURRENT_TIMESTAMP(3)` 写进**本地时间**，与表里其余行差整 8 小时。

**这不是理论风险，T03 实施时已经踩到并留下了数据**：工程师用默认 CLI 会话（`@@session.time_zone=SYSTEM`）执行了一句业务 `UPDATE doc_source SET file_hash='' ...`，结果是**同一行内 `created_at` 与 `updated_at` 差整 8 小时**：

```
doc_no             created_at            updated_at
D20261107-000009   2026-11-07 04:21:47   2026-11-07 12:23:03
D20261107-000008   2026-11-07 04:21:47   2026-11-07 12:23:03
```

`created_at` 是应用写的 UTC（04:21），`updated_at` 被 `ON UPDATE CURRENT_TIMESTAMP(3)` 按手工会话时区写成 +08（12:23）。**一行之内两个时间戳不同源** —— 这比"整表偏 8 小时"更难查，因为 `created_at` 看起来是对的。**而 T13 ⑤ 测不出来**：它断言的是应用连接，人工连接绕过它。

| 规范 | 做法 |
|---|---|
| **人工连库修数据，必须显式钉会话时区** | `mysql --init-command="SET time_zone='+00:00'" ...`；GUI 工具（Navicat/DBeaver）连上后先执行一次 `SET time_zone='+00:00'` 再动手 |
| **或：显式赋值而非依赖默认值** | 手写 `UPDATE` 里把时间列写全，用 `UTC_TIMESTAMP(3)` 显式赋值（**这是 `UTC_TIMESTAMP(3)` 的正确用法之一**——人工场景下没有"应用会话"可依赖，必须显式给 UTC） |
| **验收方式** | 修完数据跑一次 `SELECT id, updated_at, UTC_TIMESTAMP(3) FROM <表> ORDER BY updated_at DESC LIMIT 5;`，差值 > 2 秒即说明写歪了，立即回改 |
| **承接** | 写进 **T14 运行手册的排障章节**（"手工修数据"一节），并附上述自检 SQL |

**为什么不在应用侧"顺手修"**：应用无法替人工连接兜底。唯一能兜的是把"人工连接要设时区"变成运维规范 + 一次可复核的 SQL 自检；把它写成代码只会制造"以为已经免疫"的错觉。

**⚠️ `UTC_TIMESTAMP(3)` 的两个用法，必须区分清楚**：本文严禁的是「把 `UTC_TIMESTAMP(3)` 当**列 DEFAULT**」。它在另外三处**正确且必须用**：
- **读写手写 SQL 里的显式赋值**：绕过 `AuditMetaObjectHandler` 的 `UPDATE` 必须自己写 UTC（§3.2.2 步骤 3 属于此类）
- **人工/运维场景**：没有"应用会话"可依赖，只能显式给 UTC
- **读与断言的基准**：`CURRENT_TIMESTAMP(3)` vs `UTC_TIMESTAMP(3)` 是判断会话是否钉住的唯一手段

**反过来，MP 管理的写入不要手写时间**：那是 `AuditMetaObjectHandler` 的职责，手写会绕过 `strictInsertFill` 的存在性判断，也会让"只追加表不该有 `updated_at`"这条纪律失效。

一句话记忆：**审计时间的目标值永远是 UTC 墙上时间。谁写都要写 UTC —— MP 交给填充器，手写 SQL 自己写 `UTC_TIMESTAMP(3)`，DDL 默认值只在"会话已钉住"时作兜底。**

#### 3.2.2 软删后同文件重新上传：复用恢复，不新建

`doc_source` 是**唯一带软删**的表。当用户删掉文档后再次上传同一文件，`file_hash` 会命中那条 `deleted=1` 的记录。此处**唯一正确语义是「恢复原记录」**，不是「新建一份」。

**决策：复用并恢复**

| 步骤 | 动作 |
|---|---|
| 1 | `upload` 先算 `file_hash`，用**自定义 SQL** 查（见下方"查重 SQL 的三个必备条件"，不带 `deleted` 条件，绕过逻辑删注入） |
| 2 | 命中 `deleted=0` → 走"秒回"，直接复用，不解析、不花钱 |
| 3 | 命中 `deleted=1` → **复用该行**：`UPDATE ... SET deleted=0, parse_status='PENDING', parse_error='', updated_at=NOW(3)`，`doc_no` 保持不变 |
| 4 | 重新解析，**物理覆盖** `doc_section` / `api_operation`（先 `DELETE ... WHERE doc_id=?` 再批量插入），不残留旧章节 |
| 5 | **不新建** `doc_source` 行 |

**步骤 4 的两条实现约束（T03 会直接撞上，写清楚省一次返工）**

1. **这两张子表没有 `deleted` 列**（V1 里只有 `created_at`），所以全局 `logic-delete-field: deleted` 对它们**不生效** —— `DELETE FROM doc_section WHERE doc_id=?` 就是真物理删，**不需要**像查重 SQL 那样写自定义 XML 绕逻辑删注入。这是"只追加表不设 `deleted`"这个设计带来的直接便利。
2. **顺序必须是"先物理删子表、再解析插入"，不能反过来**：`api_operation` 上有 `uk_api_operation_doc_method_path (doc_id, method, path)`，同一文档重传时新旧 `(doc_id, method, path)` 完全相同 —— 先插会直接撞唯一键。`doc_section` 无此唯一键，但仍建议统一按"先删后插"写，避免两表两套逻辑。

**查重 SQL 的三个必备条件（少一个就出事故）**

```sql
SELECT * FROM doc_source
WHERE file_hash = #{fileHash}
  AND file_hash <> ''                                  -- ① 必须排除空串
ORDER BY deleted ASC, updated_at DESC                  -- ② 优先未删；同状态取最新
LIMIT 1
```

| # | 条件 | 漏了会怎样 |
|---|---|---|
| ① | **`file_hash <> ''`** | `file_hash` 是 `VARCHAR(64) NOT NULL DEFAULT ''`。凡 hash 为空串的行（算 hash 失败的历史数据、手工灌的演示数据）会**互相命中** → 恢复逻辑把 A 文档的内容覆盖到 B 文档上，且不报错。这是本路径**最危险**的一个坑 |
| ② | **`ORDER BY deleted ASC, updated_at DESC`** | `file_hash` 索引是 **`KEY idx_doc_source_file_hash`（非唯一）**，同一 hash 可能有多条 `deleted=1`（删过多次）。不排序就变成"随机捞一条恢复"，恢复出来的可能是最老的那份、`doc_no` 也对不上最近的导出记录 |
| ③ | **`LIMIT 1`** | 同 hash 多行时会取到多行，`selectOne` 直接抛 `TooManyResultsException` |

**刻意不加 `uk(file_hash)`，不要"顺手优化"**：① 物理上允许同一文件存在多条历史行，是"删→传→删→传"的自然结果，加唯一约束会让恢复路径报 `DuplicateKey`；② 并发上传同一文件时，唯一约束会把两个请求变成"一个成功一个 500"，而没有唯一约束时两个请求都能成功、只是多一条历史行——后者由 `ORDER BY ... LIMIT 1` 与步骤 3 的复用逻辑收敛，是可接受的；③ `DEFAULT ''` 与唯一索引天然冲突（多条空串直接撞键）。**代价**：并发上传可能短暂产生两条 `deleted=0` 的行，T03 不必为它加分布式锁，只要保证后续查询按上述 `ORDER BY` 取到稳定的那一条即可。

**边界约定**：若命中的记录 `deleted=1` **且** `parse_status='FAILED'`（当初就没解析成功），同样走恢复 + 重解析，不要分支处理——多一条分支就多一个没人测的路径。

**为什么不能新建（三条硬理由）**

1. **测试点会重复抽取**：`test_point` 的 `uk(doc_id, content_hash)` 只在**同 doc 内**去重。新 doc → 新 `doc_id` → 同一文件抽出两套测试点，后续按文档维度看就是"内容一样的两份文档"，指标无法解释。
2. **成本与采纳率会重复计数**：`test_case` 挂在 `doc_id` 上；`llm_call_log` **没有 `doc_id` 列**（只挂 `gen_task_id`），按 docId 归集成本须走 `llm_call_log → gen_task → doc_source` 两级 JOIN，同一文件两次解析 = 双倍 token、双倍用例数，`接受率` 的分母被无意义放大，`单用例成本` 被压低——**指标失真比功能缺失更危险**。
3. **`doc_no` 无法回收**：`uk(doc_no)` 用"日期 + 当日自增"生成，新建必然是新号；已导出的 Excel/JUnit 里若记录了旧 `doc_no`，恢复原记录才能保住这条追溯链。

**边界约定**：若命中的记录 `deleted=1` **且** `parse_status='FAILED'`（当初就没解析成功），同样走恢复 + 重解析，不要分支处理——多一条分支就多一个没人测的路径。

### 3.3 三个核心状态机

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING: Dispatcher 认领 item
    RUNNING --> SUCCESS: 全部 item 成功
    RUNNING --> PARTIAL: 部分 item 失败
    RUNNING --> FAILED: 全部失败 / 超 deadline
    PENDING --> CANCELED: 用户取消
    RUNNING --> CANCELED: 用户取消
    PARTIAL --> RUNNING: 重试失败项
    FAILED --> RUNNING: 重试失败项
    SUCCESS --> [*]
    PARTIAL --> [*]
    FAILED --> [*]
    CANCELED --> [*]
```

**item 级状态**：`PENDING → RUNNING → SUCCESS | FAILED | SKIPPED`，`attempts` 上限 3，失败后 `next_run_at = now + backoff`。`SKIPPED` 用于"测试点被人工禁用"或"上游文档已 superseded"。

**用例状态**：`DRAFT → (ACCEPTED | EDITED | REJECTED)`，`EDITED` 表示"改了之后采纳"，在指标里**同时算进分子，但单列编辑率**（见 §8.3）。

---

## 4. 接口契约

### 4.1 约定

- 统一前缀 `/api`，统一响应体 `{code, message, data, traceId}`，`code=0` 表示成功。
- 所有 `Long` 型 ID 在 JSON 中序列化为**字符串**（避免 JS `Number` 精度丢失，雪花 ID 会超 2^53）。
- 时间统一 ISO-8601 UTC（`2026-11-07T02:30:00.123Z`），前端用 dayjs 转本地时区展示。
- 分页入参：`page`（从 1 开始）、`size`（默认 20，上限 100）、`sort`（如 `createdAt,desc`）。
- **`sort` / `desc` 目前只在 4 个方法上生效**（`GenTaskService#applyTaskSort`、`CaseService#applySort`、`DocService#applySort`、`TestPointService#applySort`），另有 `DocService#operations` 只认**方向**不认列（`seq_no` 是文档自然顺序，见 `D-55`）。**其余分页端点收下 `sort` 但不生效、也不报错**（`DocService#sections` 恒 `seq_no ASC`、`ExecutionQueryService#results` 恒 `id ASC`、`ExecutionQueryService#runs` 恒 `created_at DESC`）——这是**已知行为**、已登记为 `D-64`，**不是「传了就会排」**。新增排序功能前必须先确认目标方法在不在上面这份清单里；不在就先实现、再接 UI，否则表现为「点了排序没反应」，而接口 200、返回体结构完全正常，最难查的一类。

### 4.2 接口清单

| # | 模块 | 方法 | 路径 | 入参要点 | 出参要点 |
|---|---|---|---|---|---|
| 1 | 鉴权 | POST | `/api/auth/login` | `{username, password}` | `{token, expiresAt, displayName}` |
| 2 | 鉴权 | GET | `/api/auth/me` | — | 当前用户信息 |
| 3 | 系统 | GET | `/api/health` | — | `{status, dbOk, provider}`（**不鉴权**） |
| 4 | 系统 | GET | `/api/config/public` | — | 枚举字典（docType/caseType/priority/status） |
| 5 | 系统 | GET | `/api/dict/reject-reasons` | `enabledOnly` | 驳回原因字典 |
| 6 | 系统 | GET | `/api/dict/failure-categories` | `enabledOnly` | 失败分类字典 |
| 7 | 文档 | POST | `/api/docs` | `multipart file` + `docType?` | `{docId, docNo, parseStatus, sectionCount, operationCount}` |
| 8 | 文档 | GET | `/api/docs` | `page,size,keyword,docType,parseStatus` | 分页列表 |
| 9 | 文档 | GET | `/api/docs/{id}` | — | 文档详情 + 解析摘要 |
| 10 | 文档 | GET | `/api/docs/{id}/sections` | `page,size` | 章节列表（含内容预览） |
| 11 | 文档 | GET | `/api/docs/{id}/operations` | `page,size` | 接口列表（method/path/summary） |
| 12 | 文档 | POST | `/api/docs/{id}/reparse` | — | 重新解析，返回统计；同 `file_hash` 命中缓存则跳过 |
| 13 | 文档 | DELETE | `/api/docs/{id}` | — | 软删（级联需显式 `force=true`） |
| 14 | 测试点 | POST | `/api/testpoints/extract` | `{docId, provider?, model?, operationIds?, sectionIds?}` | `{taskId}`（**走异步任务**，与用例生成共用引擎） |
| 15 | 测试点 | GET | `/api/testpoints` | `docId,status,category,page,size` | 分页列表 |
| 16 | 测试点 | PATCH | `/api/testpoints/{id}` | `{title?, category?, riskLevel?, status?}` | 更新后的测试点 |
| 17 | 测试点 | POST | `/api/testpoints/batch-status` | `{ids[], status}` | `{updated}` |
| 18 | 测试点 | POST | `/api/testpoints` | 手动补点 `{docId, title, category, description}` | 新建测试点 |
| 19 | 模板 | GET | `/api/prompt-templates` | `scene,activeOnly` | 模板列表（含版本） |
| 20 | 模板 | GET | `/api/prompt-templates/{id}` | — | 模板全文 |
| 21 | 模板 | POST | `/api/prompt-templates` | `{code,name,scene,content,outputSchema}` | 新版本；同 code 自动 `version+1` |
| 22 | 模板 | PUT | `/api/prompt-templates/{id}/activate` | — | 同 code 其他版本自动置 inactive |
| 23 | 任务 | POST | `/api/tasks` | `{scene, docId, provider?, model?, unitRefs?, testPointIds?}`——`scene` 必填（`TESTPOINT_EXTRACT` / `CASE_GENERATE`）；`unitRefs` 与 `testPointIds` **二选一**，都传或都不传 → `40001`；**没有 `templateCode` / `timeoutSec`**（模板由 `scene` 决定；多传的未知字段会被**静默忽略**，见 `D-49`） | `{taskId, taskNo}` |
| 24 | 任务 | GET | `/api/tasks` | `docId,status,page,size` | 分页列表（含进度、成功率、成本） |
| 25 | 任务 | GET | `/api/tasks/{id}` | — | 任务详情 `GenTaskVO`（18 字段：`taskId/taskNo/scene/status/progress/done/total/success/failed/produced/provider/model/docId/errorCode/errorMsg/startedAt/finishedAt/createdAt`；**不含 tokens / cost**，要成本请走 `llm_call_log` 聚合或 §4.2 #46，见 `D-51`） |
| 26 | 任务 | GET | `/api/tasks/{id}/items` | `status,page,size` | item 列表（含 attempts、errorCode、caseCount） |
| 27 | 任务 | **GET** | `/api/tasks/{id}/stream` | `?token=`（EventSource 不能带 header） | **SSE 流**，见 §4.3 |
| 28 | 任务 | POST | `/api/tasks/{id}/retry` | `{itemIds?, onlyFailed=true}`，**整个 body 可省略**（等价 `onlyFailed=true`）；`itemIds` 必须是本任务的 `FAILED`/`SKIPPED` 子项，`SUCCESS`/`RUNNING` 拒绝；**`itemIds` 与 `onlyFailed` 同时传时前者优先、不做交集** | `{requeued}`（**实际**重投条数）；仅 `PARTIAL`/`FAILED` 可用，否则 `43001`。原地重投，**不新建任务**：`deadline_at` 重置为 now+30min、`retry_round` +1、`finished_at`/`error_code` 清空；item 的 `attempts`/`next_run_at` 重置但**成本三列与 `case_count` 保留**。并发下后到的请求返回 `40001` 而非 0。不推 SSE，前端须重新订阅 |
| 29 | 任务 | POST | `/api/tasks/{id}/cancel` | — | `{status:CANCELED}`；RUNNING 中的 item 不中断当前调用，只不再认领新 item |
| 30 | 用例 | GET | `/api/cases` | `taskId,status,keyword,page,size,sort`（**仅这 3 个筛选**；`docId`/`priority`/`caseType` 未实现，见 `D-50`） | 分页列表（`steps` 已解析成 `[{no,action,data}]`；列表 `reviews` 恒为空数组） |
| 31 | 用例 | GET | `/api/cases/{id}` | — | 详情 + 评审历史 + 所属测试点上下文 |
| 32 | 用例 | **PUT** | `/api/cases/{id}` | `{title?,precondition?,steps[]?,expected?,priority?,caseType?}`（全部可选，`null` = 该项不改；`steps` 的 `no` 由服务端按数组顺序重排） | 更新后的 `TestCaseVO`；**状态置 `EDITED`** 并写 `old_content` / `new_content` 快照（"编辑后采纳"的唯一入口，见 `D-50`） |
| 33 | 用例 | POST | `/api/cases/{id}/review` | `{action, rejectReasonCode?, reasonText?}`——**只接受 `ACCEPT` / `REJECT`**；传 `EDIT` → `40001`（编辑必须带内容，走 #32）；`REJECT` 缺 `rejectReasonCode` → `40002`，码不存在/已停用 → `40001`；`ACCEPT` 时传了原因码 → **忽略并落 NULL**（见 `D-50`） | 评审后的 `TestCaseVO`；允许"改主意"重复评审，台账只追加不覆盖 |
| 34 | 用例 | POST | `/api/cases/batch-review` | `{ids[], action, rejectReasonCode?, reasonText?}`——字段名是 **`ids`** 不是 `caseIds`；上限 **200 条**；`ids` 为空 → `40002`（语义是"必填缺失"，不是 `40001`）；**不支持 `EDIT`** | `{updated:int, skipped:[{id, reason}]}`（`skipped` 永不 `null`）；**只处理 `DRAFT`**，非 DRAFT 计入 `skipped` 并带中文原因（见 `D-50`） |
| 35 | 导出 | GET | `/api/export/cases.xlsx` | `taskId`（必填）,`docId?`,`statuses?`（逗号分隔 + `CaseStatus` 白名单，默认 `ACCEPTED,EDITED`，非法值整单 `40001`） | 成功：`application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` 二进制流（「用例」「统计」双 sheet，`Content-Disposition` 带任务号+时间戳）；失败：`application/json` 的 `ApiResponse`（`40003` 空集/超限、`40001` 非法入参、**HTTP 200 + `code!=0`**）。**端点不声明固定二进制 `produces`**，见本节尾注 |
| 36 | 导出 | GET | `/api/export/junit.zip` | `taskId`（必填）,`packageName?`（默认 `export.junit-package`）,`statuses?`（**本批新增可选**，默认与 #35 同源，登记偏差 `D-52`） | 成功：`application/zip`（用例 `*.java` + zip 内自带 `Test`/`DisplayName` 注解桩与极简 runner + `README.txt`，中文 `@DisplayName` 转义）；失败同 #35。生成物 **must** 经 `javax.tools.JavaCompiler` 编译全部 `.java` 且诊断无 ERROR（classpath **方案 A：纯 JDK + 极简 runner，无外部 jar**，见 `docs/07-incremental-design-t09-t11.md` §1.5） |
| 37 | 执行 | POST | `/api/executions/import` | `multipart file` + `name?` | `{runId, total, passed, failed, skipped, mappedCount}` |
| 38 | 执行 | GET | `/api/executions` | `page,size,sourceType` | 分页列表 |
| 39 | 执行 | GET | `/api/executions/{id}` | — | 运行详情 + 分类分布 |
| 40 | 执行 | GET | `/api/executions/{id}/results` | `status,category,page,size` | 结果明细（含堆栈前 500 字） |
| 41 | 执行 | PATCH | `/api/executions/results/{id}` | `{failureCategory?}` | 人工纠正归因，`triage_source=MANUAL` |
| 42 | 执行 | POST | `/api/executions/{id}/remap` | — | 重跑用例映射，返回 `mappedCount` |
| 43 | 指标 | GET | `/api/metrics/overview` | `from,to`（默认近 7 天，Asia/Shanghai 民用日→UTC **固定 `+8` 偏移算术、不引入 `ZoneId`**，左闭右开 `[from, to+1day)`，`to<from`→`40001`）,`docId?`,`taskId?` | `OverviewVO`：生成用例数（含 DRAFT）/已评审数/采纳率/编辑率/**驳回率**（= `reject_rate`，中文标签「驳回率」，**不引入第三个失败率**）/总成本/单用例成本/平均耗时 `p50`·`p95`；分母 0 比率返回 `0`（不 `NaN`）；成本严格 `SUM(llm_call_log.cost_micro)`，`0` 值带三成因标注 |
| 44 | 指标 | GET | `/api/metrics/acceptance` | `from,to`,`groupBy=day`（P0 默认；`template/model/category` 为 P1）,`docId?`,`taskId?` | `AcceptancePointVO[]` 采纳率/编辑率/驳回率趋势，口径与 #43 同源；分母 0 的点比率返回 `0` 并置 `hasReviewData=false`，前端显示「暂无评审数据」**不渲染 0%** |
| 45 | 指标 | GET | `/api/metrics/reject-reasons` | `from,to`,`docId?`,`taskId?` | `RejectReasonPointVO[]` 驳回原因分布，**只按 `code` 聚合**、未知归 `OTHER`、`reason_text` 永不参与；`0` 行返回 `[]`，前端空态「暂无驳回记录」 |
| 46 | 指标 | GET | `/api/metrics/cost` | `from,to`,`groupBy=task/day/model`（**三视角全 P0**）,`docId?`（`llm_call_log` 无 `doc_id`，须 `JOIN gen_task`）,`taskId?` | `CostVO`：`CostPointVO[]` + 总计 + 单用例成本（`totalCostMicro / max(已采纳数, 1)`，分母 0 返回 `0`）；严格 `SUM(llm_call_log.cost_micro)`，**不在读取侧按 `model_price` 现算**；三视角求和与直接求和差值 `0`；成本 `0` 但 token≠`0` 时带三成因标注 |
| 47 | 指标 | GET | `/api/metrics/quality` | `from,to`,`groupBy=day`,`docId?`,`taskId?` | `QualityVO`：**三项必交付** = 首次通过率（`count(attempts=1 AND status='SUCCESS')/total_items`）/ 解析失败率（`count(error_code LIKE 'E_LLM_PARSE%')/count(llm_call_log)`，⑤-6 以 §8.3 为准、不擅改）/`p50`·`p95` of `item.latency_ms`（**不用 avg**）；另附生成成功率；不按 `degraded` 拆分（⑤-9，T11-P2-1 延后）；数据源仅 `gen_task_item` + `llm_call_log`，**不依赖 T10**（P1，本批仍交付） |
| 48 | 指标 | GET | `/api/metrics/execution` | `from,to` | **【本批跳过，待 T10】**通过率趋势 + 失败分类 Top；`execution_run` / `execution_result` 表在 V1 已建（`V1__schema.sql:353-400`，V2 补 `fk_execution_result_failure_category`）但 **0 行**、T10 导入链路未交付，端点交付即空态且不满足 §6 T11 验收 ①–⑦ 任何一条；不注册路由、不写占位实现；留痕见 `docs/06-incremental-prd-t09-t11.md` §4.1、`CHANGELOG.md` 与本节 #48 行。**§6 T11 依赖列不改** |

> 上表共 **48 个端点** = 47 个 REST + 1 个 SSE。其中导出类（#35、#36）返回二进制流，`Content-Disposition` 带文件名。**本批交付 7 个**：#35 / #36 / #43–#47；#48 标注「待 T10」。**导出端点的错误响应契约**：成功为二进制流，失败为 `application/json` 的 `ApiResponse`（HTTP 200 + `code!=0`，`40003` 空集/超限、`40001` 非法入参），因此这两个端点**不声明固定二进制 `produces`**（也不声明 `{json,binary}` 二选一），否则 `BizException` 经 `GlobalExceptionHandler.build()` 转 JSON 时内容协商失败 → 500 空 body（同 §11.1 D-35 的 SSE 陷阱）；前端按 `blob.type` / `Content-Type` 判别解包，见 §8.1 与 `docs/07-incremental-design-t09-t11.md` §4.0.3。指标类 `from/to` 一律按 Asia/Shanghai 民用日（固定 UTC+8）解释、用固定 `+8` 偏移算术转 UTC（**不引入 `ZoneId` / `Clock`**，全链路存储与传输仍为 UTC）、左闭右开 `[from, to+1day)`、默认近 7 天。`MetricsMapper.xml` 以 Flyway 最终 schema（V1+V5+V6）为准，聚合 SQL 不加通用 `deleted=0`。

#### 4.2.1 文档上传/重解析的返回形态（含"部分成功"的处理约定）

同一个 `DocController` 里**两种返回形态并存**，这不是不一致，是两种用户意图：

| 端点 | 用户意图 | 前置校验失败（非白名单扩展名等） | 内容拿到了但解析不出来 |
|---|---|---|---|
| `POST /api/docs`（#7） | "**保存**这份文档"，解析只是附带 | `code=42002`，**连行都不建**，无 `data` | **`code=0`** + `data.parseStatus=FAILED` + `data.parseError` |
| `POST /api/docs/{id}/reparse`（#12） | "**再解析一次**"，解析是唯一目的 | — | `code=42001`；若该行已软删，`message` = "文档已删除，请重新上传" |

**判据是 HTTP 语义**：`upload` 的请求目的（接收并落盘建行）已达成，解析失败是**这个资源的状态**，不是请求失败。所以 `42001` 只属于 `reparse`——在那里解析失败确实等于请求失败。**落盘本身失败（磁盘满/权限）→ `50000`，不是 `42001`。**

**查重命中的四态（`reused` 的真实语义）**

| 命中行的状态 | 动作 | `reused` | `docNo` | 返回的 `parseStatus` |
|---|---|---|---|---|
| `deleted=1`（任意 parse_status） | 恢复 `deleted=0` + 重新解析 | `true` | **不变** | 新结果 |
| `deleted=0` + `PARSED` | **秒回**，不解析、不花钱 | `true` | 不变 | `PARSED`（原值） |
| `deleted=0` + `FAILED` | **原地重新解析** | `true` | 不变 | 新结果 |
| `deleted=0` + `PENDING` | **不得重复解析**，直接返回当前状态 | `true` | 不变 | `PENDING`（前端轮询或接 SSE） |

> **`reused` 的语义**：它只表达"**没有新建文档行**"，**不表达"没有做事"**。前端不得把 `reused:true` 当成"无需刷新"。
>
> **为什么 `PENDING` 必须禁止重复解析**：解析入库是"先删子表再批量插"（§3.2.2 步骤 4），两个解析并发交错会删掉对方刚插的行，而这个损坏要到 T05 抽点时才表现为"少了几条"，极难反查。

**为什么暂不引入 `PARTIAL` 解析状态**

失败时**整篇 `parse_status=FAILED`**，不做"跳过坏接口继续"。代价是部分失败时用户只看到"失败"，不知道哪些章节成功了、要不要重试。**解法不靠新增状态**（`PARTIAL` 此刻没有消费者：T05/T07 与前端都按二态写，加了就是死代码），而是：

- `parse_error` 里放**可读摘要**：如 `章节 3、7 解析失败：接口 path 长度 612 超过 500 上限`，并附机器可读的 `failedSections: [3,7]`
- 前端提示"3 个章节失败，可单独重试"，而不是一句"解析失败"

> **若将来前端需要"按章节重试"，再引入 `PARTIAL` 并回改本节** —— 那是设计变更，要走评审与 §11 留痕；**不要靠复用 `parse_error` 偷渡半成功语义**（否则三个月后没人知道"`parse_error` 非空但状态是 `PARSED`"是什么意思）。

### 4.3 SSE 端点详述

```
GET /api/tasks/{taskId}/stream?token=<jwt>
Accept: text/event-stream
```

| 项 | 约定 |
|---|---|
| 鉴权 | `EventSource` 无法自定义 header，故支持 `?token=`；`AuthInterceptor` 对该路径白名单放行 `Authorization` 校验，改由 controller 内 `TokenService.verify(token)`。**失败不走 HTTP 4xx**：鉴权/归属/找不到失败一律回 `200` + `event: error` 帧（见事件 5 与 §11.1 D-37；这是取代 D-29「无 token 必须 401」的契约变更） |
| 超时 | `SseEmitter` timeout = 30 min；每 20s 发一次 `event: heartbeat`（防网关/浏览器空闲断连）。**心跳是 `SseEmitterRegistry#heartbeat()` 上的 `@Scheduled(fixedDelay = 20_000)` 常驻定时任务**（`@EnableScheduling` 在启动类，注解即调用点），与订阅起点**不对齐**——跨过 tick 的流都会收到，且只对"仍有订阅者"的任务发。**"终态之后的订阅收不到心跳"不是缺陷**：`stream()` 在 `return` 之前**同步**`complete(id)`，流在毫秒级关闭、窗口 ≪ 20s（见 §11.1 D-43） |
| 事件 1 | `event: snapshot` → 首帧全量：`{taskId,status,progress,done,total,success,failed,startedAt}`，客户端据此渲染，**不依赖增量拼装** |
| 事件 2 | `event: progress` → `{taskId,done,total,progress,success,failed}`，`done` 变化时推送（服务端节流：≥200ms 一次） |
| 事件 3 | `event: item` → `{itemId,testPointId,status,caseCount,attempts,errorCode,latencyMs}` 单个 item 终态 |
| 事件 4 | `event: done` → **完整 snapshot**（字段同事件 1：`taskId/taskNo/scene/status/progress/done/total/success/failed/produced/startedAt/finishedAt/errorCode`，其中 `progress` 按 `done/total` 现算），`status` ∈ {`SUCCESS`,`PARTIAL`}，随后服务端 `complete()`。**没有 `summary` 子对象**，也没有 `totalCases` / `totalCostMicro` / `avgLatencyMs` 三个字段（见 `D-47`） |
| 事件 5 | `event: error` → **两种形状，靠有无 `code` 字段判别**（见 `D-48`）。**① 执行失败**（`ProgressPublisher.finish` 推，`status` ∈ {`FAILED`,`CANCELED`}）：`{taskId,errorCode,errorMsg,summary:<snapshot>}`；**② 订阅被拒**（`GenTaskController#reject` → `SseErrorResponder` 推）：`ApiResponse.fail(...)` 同形 `{code,message,data:null,traceId}`，`code` ∈ {`40101`,`40102`,`40301`,`40401`}，前端据 `code` 跳登录 / 报无权限 / 报不存在（`D-37`）。两条路径随后都 `complete()`。**不要**把执行失败当 `ApiResponse` 解析——它的字段名是 `errorCode`/`errorMsg`，不是 `code`/`message`。**不发 `id:` 行**（服务端从不发 id 是既有契约） |
| 断线重连 | 服务端**不发 `id:` 行**，浏览器手里永远没有 `Last-Event-ID`，因此**不可能靠事件 id 补增量**；恢复进度靠"**每次订阅必先推一帧从 DB 现读的 `snapshot`**"（单机内存不保存完整事件历史，这是刻意的简化）。**逐 item 明细不在 snapshot 里**，恢复只能走 `GET /api/tasks/{id}/items`——SSE 是有损通道：`send` 失败只清理连接、**不重投** |
| 已知限制 | `SseEmitterRegistry` 是**进程内** `ConcurrentHashMap`，多实例部署下必须换成 Redis Pub/Sub 或网关广播。本项目单机部署，明确列为已知限制而非缺陷。 |

### 4.4 实体与 VO 的边界（**任何接口都不得直接返回实体**）

**全项目硬规则**：**所有对外接口一律返回显式 VO，禁用 `@JsonView`。** 不按"这个任务有没有敏感字段"逐任务判断——那条判据依赖人每次重新判断，而**判据的输入会变**（T05 今天没有 `created_by`，加多用户那天就有了，这个变化不会触发任何人回来复审 T05 的接口）。判据要人反复判断，就必然有一次在没人提醒时判错。

**为什么弃 `@JsonView`**：视图归属写在**实体**上，而"该暴露哪些字段"是**接口**的事；序列化结果还取决于调用方有没有传对 view，漏传即全字段直出、**且不报错**。这与 `ApiResponse` 上 `isSuccess()` 那次的失败模式同类——**默认行为就是危险的**。显式 VO + 逐字段赋值写的时候多几行，但泄露是**编译期不可能发生**，不是"运行期大概率不发生"。这是**失败模式的取舍，不是成本取舍**。

这条在 T03 第一次真正暴露：`doc/` 下有 `DocSource` / `DocSection` / `ApiOperation` 三个实体，而 §4.2 里文档列表与详情是两个完全不同的出参要求。规定如下。

**VO 拆分**

| VO | 用途 | 带什么 | 不带什么 |
|---|---|---|---|
| `DocSourceVO` | 列表（`GET /api/docs`） | id / docNo / fileName / docType / parseStatus / 统计摘要 / 时间 | **`storage_path`、`deleted`、`created_by`**；以及任何 `MEDIUMTEXT` |
| `DocDetailVO` | 详情（`GET /api/docs/{id}`） | `DocSourceVO` 全部字段 + `sections: List<DocSectionVO>` + `operations: List<ApiOperationVO>` | 同上 |
| `DocSectionVO` | 详情内嵌 | id / heading / level / seqNo / content | — |
| `ApiOperationVO` | 详情内嵌 | id / method / path / summary / tags / seqNo | **列表场景不带 schema 三兄弟**；详情带时须截断 |

**三条理由（都是 T03 会真实碰到的，不是泛泛而谈）**

1. **`doc_source` 的 `storage_path`、`deleted`、`created_by` 不得出现在任何响应里。** 前两个是纯实现细节（磁盘路径会泄露部署结构、`deleted` 是逻辑删的内部标记，前端拿它无从判断也无权判断）；`created_by` 在单用户形态下恒为同一个值，暴露出去只是给未来多用户化挖坑——一旦前端开始依赖它，之后想做权限就必须先改契约。
2. **`api_operation.request_schema` / `response_schema` / `param_schema` 是 `MEDIUMTEXT`。** 列表接口若直接返实体，一页 20 条 × 每条几百 KB 就是"白传几百 KB"，而列表页一个字都不显示这些内容。规定：**列表 VO 不带这三个字段，详情 VO 才带**，且详情返回时也应按需截断（前端要完整 schema 时再单独取，或至少给出长度提示）。
3. **`DocDetailVO` 与 `DocSourceVO` 必须分开。** 详情要带章节树与接口列表（嵌套结构），列表只要摘要。合成一个 VO 只有两种结局：列表接口为了"字段完整"拖全量（→ 理由 2 的性能问题），或者详情接口返回一堆 `null` 字段（→ 前端被迫做空值兼容）。**分开的成本只是多一个类，合并的成本是每次都多传或无谓地空转。**

**通用约定（其余任务同样适用）**：VO 是**出参契约**，实体是**持久化结构**，两者不共享父类、不做 `BeanUtils.copyProperties` 式全量拷贝（会顺手把新加的敏感字段也copy出去）。converter 显式逐字段赋值，多写几行换"新增字段默认不泄露"。

### 4.5 `CASE_GENERATE` 场景的处理契约（T07-1 定版）

> 这一节记录的是"实现已经定了、而设计章节原本没写"的处理契约。它们**都会影响验收断言**——改之前先看 §12 里挂 `D-39`/`D-40`/`D-41` 的行。

| 项 | 契约 | 为什么是这个形状 |
|---|---|---|
| 提示词占位符 | 5 个：`{{test_point}}` / `{{api_spec}}` / `{{case_types}}` / `{{few_shot}}` / `{{priority_rules}}`。缺任一个 `PromptRenderer` **直接抛 `40001`**（不静默替换空串）。**现状：`{{few_shot}}` 传空串**（素材库未建，T07-2 补）——模板里留着这个槽位是为了让"有素材"和"没素材"用同一份模板，免得 T07-2 变成"再复制一份模板" | 取值与数量由 §8.6「变量契约」行定义。"缺变量即抛"是刻意设计：静默替换会生成一个看着成功、实则是空壳的 prompt，产出的用例质量无从归因 |
| `case_types` | 由 `common.enums.CaseType` **现算**（`/` 连接），**不写第二份真源** | D-14 纪律：枚举是数据、`code()` 是唯一取值出口。在 handler 里再写一份字符串数组，等于给 `CaseType` 加了第二份真源，两处必然漂移 |
| `api_spec` | 拿不到就传**空串**，**绝不编造**。取值优先级：`operationId` → `METHOD /path\nsummary`；否则 `sectionId` → `heading\n正文`，正文**截断 2000 字** | 模型没有真实接口的字段定义。把"占位"变成"猜测"，整批用例都会基于幻觉前提；截断是因为 `MEDIUMTEXT` 级正文会把 token 预算吃光、且对单条用例无信息增益 |
| `attemptNo` | `item.attempts + 1`（`attempts` 记的是**已经失败过几次**）。**刻意不复制**抽点侧恒写 `1` 的写法 | 恒 `1` 会让 `llm_call_log.attempt_no` 永远只有 1，**首次通过率永远虚高**、重试成本无法归因。这是"两个场景写法不一致"里**有理由**的那一处 |
| `confidence` | 服务端定值：`1.000`（正常解析）；`0.500`（降级解析）留 T07-2 三档降级时落地 | 语义是**解析保真度**不是模型自评（D-39）：schema 里没有该字段且 `additionalProperties: false`，模型**写不出来**，所以只能服务端定 |
| `steps` 落库 | 有损映射：`no` 按 `1..n` 递增、`action` = 模型给的字符串、**`data` 恒空串** | 见 D-40。schema 是 `string[]`；让模型输出请求体只会得到幻觉数据。要 `data` 有值应从前端补录或从 `api_operation` 的参数派生，**不是**放宽模型输出 |
| 幂等 | `INSERT ... ON DUPLICATE KEY UPDATE`（**不是** `INSERT IGNORE`）：撞 `uk_test_case_item_seq(task_item_id, seq_no)` 时**覆盖内容**；更新列白名单**不含** `id`/`created_at`/`status`/`task_id`/`task_item_id`/`seq_no`，且 `updated_at` 显式赋 `CURRENT_TIMESTAMP(3)`；随后 `DELETE ... WHERE task_item_id=? AND seq_no > ?` 裁掉重跑后变短的尾部 | ① `IGNORE` 会静默保留上一次内容，"重试成功"与"内容更新了"变成两件事，日志里没有线索；② 不更新 `status`：状态是**评审产物**，重新生成把 `ACCEPTED` 打回 `DRAFT` 等于丢评审结果；③ 不更新唯一键三列：改它们等于换一条用例，不叫"更新"；④ `updated_at` 必须显式赋值——值完全相同的 UPDATE 会被 MySQL 整行跳过、`ON UPDATE` 不触发，就看不出这条被重生成过 |
| 两步事务边界 | upsert 与 `deleteStaleSeqNo` 是**刻意的非事务**两步 | `execute()` 内有 LLM 调用（分钟级），套事务会把连接按分钟级占住、池子很快枯竭（§8.7 第 4 条）。代价是两步之间的极小窗口可能读到"新内容 + 旧尾巴"，而该窗口内没有读方（评审页在任务结束后才读） |
| `LlmException` | handler **不 catch**，让它冒给 `GenTaskWorker` 走退避重试（3 次） | 瞬态失败（超时/429/上游 5xx）不该一次定终身。在 handler 里 catch 等于把"可重试"降级成"这条 item 直接失败"，还绕过了 `next_run_at` 的退避后移 |

---

## 5. 程序调用流程

### 5.1 流程一：文档上传 → 解析 → 测试点抽取

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant FE as React 前端
    participant DC as DocController
    participant DS as DocService
    participant PR as ParserRegistry
    participant OP as OpenApiParser
    participant TS as TestPointService
    participant EX as TestPointExtractService
    participant GS as GenTaskService
    participant SCH as GenTaskDispatcher
    participant WK as GenTaskWorker
    participant RT as LlmProviderRouter
    participant MP as MockLlmProvider
    participant SP as StructuredOutputParser
    participant DB as MySQL

    U->>FE: 选择文件（.md/.txt/.docx/OpenAPI.json）
    FE->>DC: POST /api/docs (multipart)
    DC->>DS: upload(file)
    DS->>DB: select doc_source where file_hash=?
    alt 命中同内容文档
        DB-->>DS: 已存在且 parse_status=PARSED
        DS-->>DC: 复用已有 doc（不再解析、不再花钱）
    else 新文档
        DS->>DS: 校验扩展名白名单 + 大小上限(20MB)
        DS->>DB: insert doc_source(parse_status=PENDING)
        DS->>PR: parse(docType, bytes)
        PR->>OP: supports=OPENAPI_JSON → parse
        OP->>OP: 展开 paths → operations，$ref 浅解析(≤3层)
        OP-->>PR: List<ApiOperation>
        PR-->>DS: ParseResult(sections, operations)
        DS->>DB: 批量 insert doc_section / api_operation
        DS->>DB: update doc_source(parse_status=PARSED, counts)
        DS-->>DC: docId + 统计
    end
    DC-->>FE: {code:0, data:{docId, operationCount}}

    U->>FE: 点击"抽取测试点"
    FE->>DC: POST /api/testpoints/extract {docId, provider:'mock'}
    DC->>TS: resolveScope(docId, operationIds?)
    TS->>DB: select * from api_operation where doc_id=?
    TS-->>DC: scope = N 个 operation（切分单位）
    DC->>GS: createTask(scene=TESTPOINT_EXTRACT, scope)
    GS->>DB: insert gen_task(PENDING, total_items=N)
    GS->>DB: insert gen_task_item × N (PENDING, next_run_at=now)
    GS-->>DC: taskId
    DC-->>FE: {code:0, data:{taskId}}
    FE->>FE: 打开 /tasks/{taskId} 页并订阅 SSE

    loop @Scheduled fixedDelay=2s
        SCH->>DB: select id ... for update skip locked limit 20
        SCH->>WK: submit(itemId) → 线程池
    end

    WK->>DB: update item set status=RUNNING, attempts+1, worker_id
    WK->>RT: route(provider='mock')
    RT-->>WK: MockLlmProvider
    WK->>EX: extract(operation)
    EX->>DB: select prompt_template where code='testpoint_extract' and is_active=1
    EX->>EX: PromptRenderer.render(template, {operationJson, categories})
    EX->>MP: chat(LlmRequest{responseFormat=JSON, schema=testpoint.schema})
    MP-->>EX: LlmResponse{content=JSON数组, usage}
    EX->>SP: parse(content, schema)
    alt 解析/校验失败
        SP-->>EX: throw JsonSchemaViolation
        EX->>MP: chat(case_repair 模板 + 原输出 + 错误信息) 最多 3 次
        MP-->>EX: 修复后的 JSON
        EX->>SP: parse again
    end
    SP-->>EX: List<TestPointExtractDTO>
    EX->>TS: saveIdempotent(docId, dtos) 按 content_hash 去重
    TS->>DB: insert test_point（已存在的置 SUPERSEDED 或跳过）
    EX->>DB: insert llm_call_log(tokens, cost, latency, attempt_no)
    WK->>DB: update item(SUCCESS, case_count=K, tokens, cost, latency)
    WK->>DB: update gen_task done_items+1, progress=done/total*100
    WK->>FE: SSE event:progress / event:item
    WK->>FE: 全部完成后 SSE event:done
    FE-->>U: 测试点列表可编辑、启停
```

### 5.2 流程二：用例生成（异步 + SSE + 重试降级）

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant FE as React 前端
    participant TC as GenTaskController
    participant GS as GenTaskService
    participant OR as CaseGenerateOrchestrator
    participant SCH as GenTaskDispatcher
    participant WK as GenTaskWorker
    participant RT as LlmProviderRouter
    participant OA as OpenAiCompatibleProvider
    participant SP as StructuredOutputParser
    participant DP as DegradePolicy
    participant CS as CaseService
    participant PUB as ProgressPublisher
    participant DB as MySQL

    U->>FE: 选文档 + 模板 + 模型，点"生成"
    FE->>TC: POST /api/tasks
    TC->>GS: create(docId, templateCode, provider, model)
    GS->>DB: 校验 doc.parse_status=PARSED，否则 42003
    GS->>DB: select test_point where doc_id=? and status=ACTIVE
    GS->>DB: insert gen_task(status=PENDING, total_items=N, deadline_at=now+30min)
    GS->>DB: insert gen_task_item × N
    GS-->>TC: taskId
    TC-->>FE: {code:0, data:{taskId}}
    FE->>FE: router.push(/tasks/{id}) → useTaskStream(taskId)

    FE->>TC: GET /api/tasks/{id}/stream?token=xxx
    TC->>TC: TokenService.verify(token)
    TC->>PUB: register(taskId, emitter)
    PUB->>DB: 重建快照（count by status）
    PUB-->>FE: event:snapshot {status:PENDING,progress:0}
    PUB-->>FE: event:heartbeat（每 20s）

    loop 调度循环（2s）
        SCH->>DB: UPDATE/select PENDING 且 next_run_at<=now FOR UPDATE SKIP LOCKED
        SCH->>WK: executor.submit(run(itemId))
    end

    WK->>DB: update item RUNNING
    WK->>OR: generate(taskItem, testPoint, operation)
    OR->>DB: select prompt_template(code=case_generate, is_active=1)
    OR->>OR: render({{api_spec}}, {{test_point}}, {{case_types}}, {{priority_rules}}, {{few_shot}})
    OR->>RT: chat(request, timeoutSec=60)
    RT->>OA: POST /v1/chat/completions (response_format=json_schema)
    alt 上游 5xx / 429 / 超时
        OA-->>RT: LlmException(retryable=true)
        RT->>OA: 指数退避重试 500ms→1s→2s（+jitter）
        RT-->>OR: 仍失败 → LlmException(E_LLM_UPSTREAM)
    else 正常返回
        OA-->>RT: LlmResponse{content, usage, latencyMs}
        RT-->>OR: LlmResponse
    end
    OR->>DB: insert llm_call_log(attempt_no, tokens, cost_micro, status)

    OR->>SP: parse(content, testcase.schema.json)
    alt 校验通过
        SP-->>OR: List<CaseDTO>
    else JSON 坏 / schema 不合规
        SP-->>OR: Failure(reason)
        OR->>DP: decide(attemptNo, failure)
        DP-->>OR: RETRY_WITH_REPAIR
        OR->>OA: chat(case_repair 模板：原输出 + 校验错误 + 硬约束)，temperature -= 0.2
        OR->>SP: parse again（最多 3 轮）
        alt 3 轮仍失败
            DP-->>OR: DEGRADE_LOOSE
            OR->>OR: 宽松解析：正则抠 title/expected，缺字段补默认值
            OR->>DB: upsert test_case(status=DRAFT, confidence=0.500)
            OR->>DB: update item(SUCCESS, 标记 degraded=true)
        end
    end

    OR->>CS: saveCases(taskItemId, dtos) 事务内
    CS->>DB: insert test_case × K (status=DRAFT, prompt_version, model, content_hash)
    OR-->>WK: ItemResult{K, tokens, cost, latency}
    WK->>DB: update item SUCCESS + 汇总
    WK->>PUB: publishProgress(taskId)
    PUB->>DB: update gen_task done_items+1, success_items+1, progress
    PUB-->>FE: event:progress {done: 7, total: 20, progress: 35}
    PUB-->>FE: event:item {itemId, status:SUCCESS, caseCount:4}

    Note over WK,DB: 全部 item 终态后
    WK->>DB: TaskStateMachine 汇总 → SUCCESS / PARTIAL / FAILED
    WK->>PUB: publishDone(taskId)
    PUB-->>FE: event:done {summary:{success:18,failed:2,totalCases:71,costMicro:123456}}
    PUB->>PUB: emitter.complete() + 从注册表移除

    U->>FE: 打开评审看板
    FE->>TC: GET /api/cases?taskId=xx&status=DRAFT
    TC-->>FE: 分页用例列表
    U->>FE: 驳回 + 选原因"预期结果不明确"
    FE->>TC: POST /api/cases/{id}/review {action:REJECT, rejectReasonCode:EXPECT_UNCLEAR}
    TC->>DB: insert case_review + update test_case.status=REJECTED
    TC-->>FE: {status:REJECTED}
    Note over DB: 这条 review 记录就是评估指标的标注数据源
```

### 5.3 流程三（补充）：执行结果导入与指标聚合

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant FE as React 前端
    participant EC as ExecutionController
    participant IS as ExecutionImportService
    participant RP as JUnitXmlParser
    participant TR as FailureTriageService
    participant MS as MetricsService
    participant DB as MySQL

    U->>FE: 上传 junit-result.xml
    FE->>EC: POST /api/executions/import
    EC->>IS: import(file)
    IS->>RP: parse(inputStream) 流式 StAX
    RP-->>IS: List<RawResult>
    IS->>DB: insert execution_run(total/passed/failed/skipped)
    IS->>DB: 批量 insert execution_result（case_id 先置空）
    IS->>DB: 按 (class_name,name) 模糊匹配 test_case.title 做映射，回写 case_id
    IS->>TR: triage(runId)
    TR->>TR: 规则优先：TimeoutException→TIMEOUT<br/>AssertionError→ASSERTION<br/>NPE/ClassNotFound→ENV<br/>HTTP 4xx/5xx→DEPENDENCY
    TR->>DB: update execution_result.failure_category, triage_source=RULE
    TR-->>IS: 分布统计
    IS-->>EC: ImportResult{mappedCount, categoryDist}
    EC-->>FE: {runId, total, passed, failed, mappedCount}

    U->>FE: 打开指标看板
    FE->>EC: GET /api/metrics/overview?from=...&to=...
    EC->>MS: overview(range)
    MS->>DB: 采纳率 = (ACCEPTED+EDITED)/(ACCEPTED+EDITED+REJECTED)<br/>成本 = sum(llm_call_log.cost_micro)
    MS-->>EC: OverviewVO
    EC-->>FE: 卡片数据
```

---

## 6. 任务列表

> 粒度原则：**一个任务 = 一个可独立启动、可独立验收的纵向切片**（后端 service + controller + 前端页面一起交付），而不是"先写所有 entity 再写所有 service"的横向切法。原因：横向切法下前 5 个任务都无法验收，且无法及早暴露联调问题。
>
> 并行机会：T03 / T04 可并行；T09 / T10 可并行；T13 / T14 可并行。

| ID | 任务名称 | 涉及文件（相对路径） | 依赖 | 优先级 | 验收标准 |
|---|---|---|---|---|---|
| **T01** | **工程骨架与基础设施** | `backend/pom.xml`<br/>`backend/src/main/resources/application.yml`<br/>`backend/src/main/resources/application-dev.yml`<br/>`backend/src/main/java/com/aittest/AiTestApplication.java`<br/>`backend/src/main/java/com/aittest/common/ApiResponse.java`（最小可用版本）<br/>`backend/src/main/java/com/aittest/config/JacksonConfig.java`（最小可用版本）<br/>`backend/src/main/java/com/aittest/logging/TraceFilter.java`（最小可用版本）<br/>`backend/src/main/java/com/aittest/system/HealthController.java`（最小可用版本）<br/>`backend/src/main/resources/db/migration/V1__schema.sql`<br/>`backend/src/main/resources/db/migration/V2__dict_and_config.sql`<br/>`frontend/package.json`<br/>`frontend/vite.config.ts`、`frontend/tsconfig.json`、`frontend/tsconfig.node.json`<br/>`frontend/tailwind.config.js`、`frontend/postcss.config.js`、`frontend/index.html`、`.env.example`<br/>`frontend/src/main.tsx`、`frontend/src/App.tsx`、`frontend/src/theme.ts`、`frontend/src/index.css`、`frontend/src/vite-env.d.ts`<br/><br/>**上述 4 个「最小可用版本」文件已交付，T02 只扩展不重写** | — | P0 | ① `mvn -q clean package` 成功，`spring-boot:run` 起得来；② Flyway 建出 17 张表（15 业务表 + 2 字典表）+ 索引 + 字典种子；③ `GET /api/health` 返回 `{code:0}`；④ `npm i && npm run dev` 页面打开无控制台报错；⑤ **MUI 与 Tailwind 同时生效**（`preflight:false`，验证 Button 样式未被重置）；⑥ vite dev proxy 到 8080 生效 |
| **T02** | **通用基础设施与鉴权闭环** | `common/{ApiResponse ★,ErrorCode,BizException,GlobalExceptionHandler,PageQuery,PageResult,IdGen,JsonUtils}.java`<br/>`common/enums/{CodedEnum,DocType,ParseStatus,TestPointStatus,CaseType,RiskLevel,CaseStatus,CasePriority,TaskScene,TaskStatus,ExecutionStatus,TriageSource}.java`（12 个，**全项目唯一枚举真源**，见 §11.1 D-14）<br/>`config/{MybatisPlusConfig,JacksonConfig ★,WebMvcConfig,AuthInterceptor,AsyncConfig,AiProperties,ExportProperties}.java`<br/>`auth/{AuthController,AuthService,TokenService,AuthContext}.java`<br/>`logging/TraceFilter.java ★`<br/>`system/{DictController,ConfigController}.java`<br/>`system/domain/{RejectReason,FailureCategory}.java`<br/>`system/mapper/{RejectReasonMapper,FailureCategoryMapper}.java`<br/>`system/service/{ConfigService,DictService}.java`<br/>`system/dto/PublicConfigVO.java`（字典归属见 §11.1 D-15）<br/>`frontend/src/api/{http.ts,auth.ts}`<br/>`frontend/src/store/authStore.ts`<br/>`frontend/src/pages/Login.tsx`<br/>`frontend/src/routes/index.tsx`（骨架）<br/><br/>**★ = 已由 T01 交付，T02 只扩展不重写（覆盖即违反 §11.3 追加纪律）** | T01 | P0 | ① **上述 3 个 ★ 文件被修改时，必须保留 T01 已有的行为（`X-Trace-Id` 回写、`Long→String`、`{code,message,data,traceId}` 结构），并跑一次 `/api/health` 回归**；② 无 token 访问 `/api/docs` 返回 `40101`；③ 登录后 token 可访问，过期/篡改返回 `40102`；④ 任意异常统一输出 `{code,message,traceId}`，且响应头有 `X-Trace-Id`；⑤ Long 型 ID 在 JSON 里是字符串（断言 `typeof id === 'string'`）；⑥ `PageQuery` 的 `size>100` 自动截断为 100；⑦ 前端 401 自动清 token 跳登录页；⑧ `GET /api/dict/{type}` 与 `GET /api/config/public` 返回全量枚举字典与公开配置，**且这两个端点在鉴权白名单内（未登录可访问——它们是登录页渲染所需，否则登录页拿不到字典会死锁）**；⑨ `common/enums` 的 12 个枚举全部 `implements CodedEnum`，且 `code()` 与 DDL 里 VARCHAR 列的取值一一对应（用 `grep -c` 核对数量） |
| **T03** | **文档接入与解析** | `doc/controller/DocController.java`<br/>`doc/service/DocService.java`<br/>`doc/service/parser/{DocumentParser,ParserRegistry,MarkdownParser,TxtParser,DocxParser,OpenApiParser}.java`<br/>`doc/domain/{DocSource,DocSection,ApiOperation}.java`（**不含 `DocType`**，直接用 `common.enums.DocType`，见 §11.1 D-14）<br/>`doc/mapper/*.java`<br/>`doc/dto/{DocSourceVO,DocDetailVO,DocSectionVO,ApiOperationVO}.java`（实体与 VO 边界见 §4.4）<br/>`config/TimezoneGuard.java`（验收⑨的启动自检，**`ApplicationRunner` 实现，不是 `@Configuration`**）<br/>`config/StorageProperties.java`（`@ConfigurationProperties(prefix = "storage")`，承载 §8.8 的 `STORAGE_DIR`；落盘根目录从 `java.io.tmpdir` 改为可配置持久目录——放 tmp 的话重启即丢，重解析功能直接失效）<br/>`frontend/src/api/doc.ts`、`frontend/src/types/doc.ts`<br/>`frontend/src/pages/docs/{DocList,DocUploadDialog,DocDetail}.tsx`<br/>`frontend/src/routes/index.tsx`（**★ 只扩展**：新增 `/docs`、`/docs/:id` 两条懒加载路由，**不得改动** T02 已有的 `/login`、`/` 与兜底逻辑，见 §2.3）<br/><br/>**范围约束**：验收⑨的 `TimezoneGuard` 只允许 **5~15 行**，**不得新建 `@Configuration` 类**、不得引入 actuator 端点、不得扩成"时区治理模块"、不得为它加配置项。**这条约束的适用范围只到 `TimezoneGuard` 为止**——同一次交付里的 `StorageProperties` 不在"不得新建类"之列（它承载的是 `STORAGE_DIR`，与⑨无关），别把两者混成一条 | T02 | P0 | ① 四种格式（md/txt/docx/OpenAPI json）均能上传并解析成功；② OpenAPI 解析出 method/path/summary 且 `$ref` 深度 ≤3 层无死循环；③ 上传非白名单扩展名返回 `42002`（**判据只能来自 `common.enums.DocType` 的扩展名白名单，禁止在 `DocService` 里再写一份 if-else 或另建枚举**）；④ 解析异常时 `parse_status=FAILED` 且 `parse_error` 是可读中文（不是堆栈）；⑤ 同 `file_hash` 重复上传命中缓存并返回 `reused:true`（查重 SQL 必须带 `file_hash <> ''`，见 §3.2.2）；⑥ 前端能展示章节树与接口列表；⑦ **含软删恢复路径的用例**：删除文档 A → 重新上传同一文件 → 断言 `docId` 与 `doc_no` **不变**、`deleted` 回到 0、`doc_section`/`api_operation` 被覆盖而非追加（条数不翻倍）、`doc_source` 表行数不增；⑧ **会话时区必须由数据库侧自证，而不是断言 MP 写的字段**：在**应用实际连接**上执行 `SELECT CURRENT_TIMESTAMP(3), UTC_TIMESTAMP(3), @@session.time_zone`，断言 `@@session.time_zone='+00:00'` 且前两者之差 < 2 秒。**禁止断言表里的 `created_at`** —— 那是 `AuditMetaObjectHandler` 用 JVM 时钟（`LocalDateTime.now(ZoneOffset.UTC)`）写进去的，与会话时区无关，会话漂成 +08 它**照样绿**（见 §3.2.1.1「测错对象」）。T03 是**第一个真正写业务数据**的任务，此债不留到 T13；⑨ **启动时区自检（告警网，不是修复手段）**：新增 `config/TimezoneGuard.java`，用 **`ApplicationRunner`**（**不用 `@PostConstruct`**——那个阶段 Flyway 未必迁移完、且抛异常会打挂 Spring 上下文，与"只告警不阻断"的要求直接冲突）在**应用自己的 `DataSource`**（**不得 `DriverManager.getConnection` 另开连接**，那断言的是另一条会话、等于没测）上执行 `SELECT @@session.time_zone`；返回值不是 `+00:00` 时打一条**固定关键字可 grep** 的 WARN：`[TZ-GUARD] session.time_zone=<实际值> expected=+00:00 -> 时间字段可能整体偏移，请检查 connectionTimeZone/forceConnectionTimeZoneToSession`，**不抛异常、不阻断开机**。它**不修时区，只保证漂移发生时不会静默**——这条自检的存在意义是把检测点从 T13（倒数第二个任务）提前到 T03（第一个写数据的任务），中间十来个任务若时区歪了，开机日志里就能看见 |
| **T04** | **模型 Provider 抽象层 + 提示词模板体系 + 调用记账** | `aicore/{LlmProvider,LlmRequest,LlmResponse,LlmMessage,LlmUsage,LlmException,LlmExceptionHandler}.java`<br/>`aicore/provider/{MockLlmProvider,OpenAiCompatibleProvider,LlmProviderRouter,LoggingLlmProvider}.java`<br/>`aicore/log/{LlmCallLog,LlmCallLogMapper,ModelPrice,ModelPriceMapper,ModelPriceCache}.java`<br/>`backend/src/main/resources/mapper/LlmCallLogMapper.xml`<br/>`aicore/structured/{StructuredOutputParser,JsonRepairer,JsonSchemaValidator}.java`<br/>`aicore/prompt/{PromptTemplateService,PromptRenderer,PromptTemplateLoader,PromptTemplate,PromptTemplateController}.java`<br/>`aicore/prompt/dto/{PromptTemplateVO,PromptTemplateDetailVO,PromptTemplateCreateReq,PromptPreviewReq,PromptPreviewVO}.java`<br/>`backend/src/main/resources/prompts/{testpoint_extract.v1.md,case_generate.v1.md,case_repair.v1.md,failure_triage.v1.md}`<br/>`backend/src/main/resources/schema/{testpoint.schema.json,testcase.schema.json,failure_triage.schema.json}`<br/>`frontend/src/api/prompt.ts`、`frontend/src/pages/prompts/PromptTemplateList.tsx`<br/>`common/{ErrorCode ★,GlobalExceptionHandler ★}.java`<br/><br/>**★ = T02 已交付，本任务只追加不重写**：`ErrorCode` 加两个枚举、`GlobalExceptionHandler` 加一个 `catch` 分支（见验收⑨）。覆盖式重写会丢掉 T02 已有的 `NoHandlerFoundException`/`NoResourceFoundException` 两条分支，而它们**没有任何其它验收项会覆盖** | T02 | P0 | ① `ai.provider=mock` 时**无需任何 API Key** 返回结构合法 JSON；② `ai.provider=openai-compatible` 时 base_url/api_key/model 全由配置注入，**代码零写死**，且 api_key 支持 `${ENV}` 占位；③ `StructuredOutputParser` 能处理 4 类坏输出：markdown fence、尾逗号、单引号 key、JSON 被截断到最后一个完整元素；④ schema 不合规抛 `E_SCHEMA_INVALID` 并带字段路径（如 `[2].priority`）；⑤ 启动时 4 个模板幂等 seed 到 `prompt_template`（重复启动不产生重复行）；⑥ 模板支持 `{{var}}` 渲染，缺失变量抛明确异常；⑦ **记账装饰器 `LoggingLlmProvider` 在 `mock` 与 `openai-compatible` 两种实现下，每次调用（含抛异常）都恰好落 1 条 `llm_call_log`**，字段齐全（`trace_id/scene/provider/model/prompt_tokens/completion_tokens/cost_micro/latency_ms/attempt_no/status/degraded`）；⑧ **重试时 `attempt_no` 递增而不是覆盖**（同一 item 的 3 次重试 → 3 行，`attempt_no` = 1/2/3）；⑨ **把 `1406`/`1062` 从 `50000` 里拆出来**（§8.1 定的契约，本任务落地——**文档目前走在代码前面是刻意的，这一条就是让它不再悬空**）：`common/ErrorCode` 新增 `E_FIELD_TOO_LONG(40004)` 与 `E_DUPLICATE(40902)`；`GlobalExceptionHandler` 新增 `DataIntegrityViolationException` 分支——`1406 Data too long` → `40004`，字段名**白名单化后**回显（比对实体已知字段名，**禁止把 SQL 原文吐给前端**，会泄露表结构）；`1062 Duplicate entry` → `40902`，`data.conflictOn` **只给冲突类型**（`doc_no`/`file_hash`/`other`），**不返回键值本身**；两者都带 `traceId`。**可复现断言**：往 `doc_source.doc_no` 插重复值 → `code=40902` 且 `data.conflictOn='doc_no'`；把 `test_case.title` 写超 500 字符 → `code=40004`，且 `message` 里出现的是 `title` 这一字段名，**不是** `Data too long for column 'title' at row 1`；两条都断言 `code != 50000`；⑩ **`50000` 的信噪比要正反各验一次**：上条是两个"该分流"的场景，再补一个"该兜底"的场景——故意抛 `NullPointerException`，断言 `code == 50000`。只做正向会让人以为"反正都能接住"，只有两边都断言过，才能证明这一步是**分流**而不是把兜底桶换个地方摆。**（T04 实测修正，不影响本条结论）**：这两条的实际可达性与原文设想不同——`doc_source.doc_no` 重复会被 `IdGen.generateWithRetry` 吸收（重播种 3 次后抛 `40901`），而 `test_case.title` 超长会被 `test_case` 的字段校验先挡（T05 才建表）。本期真实可达的 `1062` 只有一条：两个请求并发新建同 `code` 的模板版本（`MAX(version)+1` 撞 `uk_prompt_template_code_version`）。**结论不变、但定位要说清：`40004`/`40902` 是"最后一道网"而非"日常路径"**，验证方式相应改为「单测构造真实 MySQL 错误消息 + 一条真实并发 HTTP 断言」。⑪ `ai.provider=openai-compatible` 且 `AI_API_KEY` 为空时，预览端点返回 `code=50001`、`data.retryable=false`、台账 1 行 `FAILED/E_LLM_UPSTREAM`，且**不发任何网络请求**（`latency_ms < 1000`）——见 §11.1 D-25 |
| **T05** | **测试点抽取（结构化上下文切分）** | `testpoint/controller/TestPointController.java`<br/>`testpoint/service/{TestPointService,TestPointExtractService,ExtractPlanner}.java`<br/>`testpoint/domain/{TestPoint,TestPointHasher}.java`<br/>（分类与状态复用 `common.enums.{CaseType,TestPointStatus,RiskLevel}`，不另建枚举，见 §11.1 D-14）<br/>`testpoint/dto/{TestPointDraft,ExtractUnit,TestPointExtractResult,TestPointExtractReport,TestPointVO,TestPointCreateReq,TestPointUpdateReq,BatchStatusReq}.java`<br/>`testpoint/mapper/TestPointMapper.java`<br/>`frontend/src/pages/testpoints/TestPointReviewPage.tsx`、`frontend/src/api/testpoint.ts`、`frontend/src/types/testpoint.ts` | T03, T04, T06 | P0 | ① OpenAPI 文档**按 operation 逐个调用**（断言调用次数 = operation 数，不是 1 次全量塞）；② 纯文本文档按 section 切分调用；③ 抽出的点 `category` 落在枚举内、`sourceRef` 能反查回 operation/section；④ `content_hash` 去重生效：同一文档抽取两次，测试点数量不翻倍（老点置 SUPERSEDED）；⑤ 单 operation 抽取失败不影响其他（整体仍成功）；⑥ 前端可启停/编辑/手补测试点；⑦ **`POST /api/testpoints/extract` 立即返回 `taskId`，抽取进度可经 SSE 观察**，符合 §9 决策 5（抽点与用例生成共用同一套异步引擎）<br/><br/>**（T05 实测记录）①~⑥ 已验收**，端到端 36 条全绿（`t05e2e.py`，mock，8097）。**⑦ 挂起等 T06**：本期 `POST /api/testpoints/extract` **同步返回 `TestPointExtractReport`**，不是 `{taskId}`——异步引擎尚不存在，先同步跑通语义再换传输层，见 §11.1 **D-26** 的临时契约说明。**③ 的断言口径修正**：不能要求"每个 section 都产出新点"——去重身份是 `doc_id+title+category`（不含来源），模型对不同章节返回同名同分类的点会被判成同一条，这是**设计语义**而非缺陷；正确断言是"每条点的 `source_ref = CONCAT('section:', s.seq_no)`（或 `operation:` + `o.operation_id`），能反查回它挂着的那一行"。同理 ④ 里"老点置 SUPERSEDED"要求**取代只在全部单元完成后做一次**，且**抽取失败的单元其原有点必须躲过取代**（超时 ≠ 原文里没有了），见 D-26 |
| **T06** | **异步任务引擎 + SSE 进度推送**（✅ **已交付**：后端 15 类 + V5 + 2 个 mapper XML；逐条落实见本格末尾） | `generation/controller/GenTaskController.java`<br/>`generation/service/{GenTaskService,GenTaskDispatcher,GenTaskWorker,ProgressPublisher,SseEmitterRegistry,TaskStateMachine}.java`<br/>`generation/domain/{GenTask,GenTaskItem}.java`<br/>（状态复用 `common.enums.{TaskStatus,TaskScene}`，不另建 `GenTaskStatus` / `GenTaskItemStatus`，见 §11.1 D-14）<br/>`generation/dto/*.java`、`generation/mapper/*.java`<br/>`backend/src/main/resources/mapper/{GenTaskMapper.xml,GenTaskItemMapper.xml}`<br/>`frontend/src/api/{task.ts,sse.ts}`、`frontend/src/hooks/useTaskStream.ts` | T04 | P0 | ① `POST /api/tasks` **立即**返回 taskId（P95 < 300ms，不阻塞等模型）；② 调度器用 `FOR UPDATE SKIP LOCKED` 认领，**8 个并发线程不重复消费同一 item**（并发测试断言每个 item 的 attempts 只 +1）；③ SSE 首帧推 `snapshot`，之后 `progress`/`item`/`done` 事件齐全；④ 客户端断开后重连能凭快照恢复进度（不依赖内存事件历史）；⑤ `POST /cancel` 后不再认领新 item，任务置 CANCELED；⑥ item 超时置 FAILED 且 `next_run_at` 按退避后移；⑦ 进程重启后 PENDING item 能被继续消费（不丢任务）；⑧ **SQL 里不许求当前时间**：认领条件写 `next_run_at <= #{nowUtc}`，`nowUtc` 由应用侧 `Instant.now(clock)` 计算后绑定为参数。**禁止** `NOW(3)` / `CURRENT_TIMESTAMP` / `DATE_ADD` / 任何时间字面量出现在认领 SQL 里。理由：`gen_task.next_run_at` 的默认值取自会话时区，若比较基准也在 SQL 里求，"写"和"读"都跟会话漂——应用连接钉了 UTC 时碰巧一致，一旦有人用 CLI 排查或连接池配置被改，认领窗口整体偏移 8 小时，表现为**"任务迟迟不被认领"或"一次性认领过量"，日志里看不出来**。参数化后连 DB 时钟都不依赖。⑨ **`next_run_at` 每次写入都必须显式赋值**（`Instant.now(clock).plusSeconds(backoff)`，沿用同一个 `Clock`），**禁止依赖 DDL 默认值** —— 否则就是"写入用会话时区、比较用应用时钟"的双轨换位。测试断言：用固定 `Clock` 造出的行，其 `next_run_at` **等于该 `Clock` 的时刻**（**不是"接近当前时间"**——后者在双轨下也能通过）。⑩ **`AuditMetaObjectHandler` 与 `IdGen` 统一注入同一个 `Clock` bean**（现为硬取 `LocalDateTime.now(ZoneOffset.UTC)`，不可做确定性测试）。不单独开补丁，随本任务一起改。**与 T03 ⑧、T13 ⑤ 的关系**：同一根因（时间基准与会话时区耦合）的三个落点——写入侧（T03）、比较侧（本任务）、验证侧（T13）<br/><br/>**【T06 交付落实 · 逐条对照本行验收标准】**① ✅ `POST /api/tasks` 立即返回 `{taskId,taskNo}`，不等执行（冒烟已验）；**P95 < 300ms 未量化（待补）**；② ✅ `GenTaskItemMapper.xml#claimPending` 用 `FOR UPDATE SKIP LOCKED`，`GenTaskService#claimBatch` 带 `@Transactional(rollbackFor = Exception.class)`，`markRunning` 更新条数不符时打 WARN 作竞态探针；**8 线程并发"同一 item 的 attempts 只 +1"仍未实测（待补）**；**事务与并发（D-34）**：建任务子项插入的 InnoDB 死锁已修——`insertItems` 收进 `TransactionTemplate` 单一事务边界（N 条 INSERT 一次提交、失败整体回滚，不靠 self-invocation 的 `@Transactional`）+ `create()` 对 `PessimisticLockingFailureException` 做**有界重试**（`MAX_ITEM_INSERT_ATTEMPTS=3`、退避 `50ms*attempt+random(0..50)`、保留中断标志），`markRunning` 改按 `taskIds` 去子查询；8×60 与 16×60 并发建任务压测全成功、`gen_task_item` 死锁日志 0（根因消除靠提交点 60→1，重试只是兜底）；③ ✅ 首帧 `snapshot`（`ProgressPublisher#snapshotOf` 从 DB 现读），之后 `progress`/`item`/`done`，执行失败走 `error`；进度 ≥200ms 节流、终态不节流（冒烟覆盖终态 `SUCCESS`）；**鉴权/归属/找不到同样走 `event: error`（D-35/D-37，改前是追异常吐 4xx JSON、在 `produces=text/event-stream` 下退化成 500 空 body），前端靠 `data.code` 分支**；④ ✅ 快照一律从 DB 现读、进程内不保存事件历史，结构上支持重连恢复；**已实测**：`t06sse.py` 验 `Last-Event-ID` 重连拿 DB 快照（46/46）；⑤ ✅ `cancel` 把 PENDING/RUNNING 置 SKIPPED、任务置 CANCELED，终态再取消由 `TaskStateMachine` 抛 `40901`（冒烟已验）；⑥ ⚠️ **部分落实**：失败退避靠后移 `next_run_at`（不 sleep）、`attempts≥3` 置 FAILED 已实现；但 `deadline_at` 只写不读、**没有超时扫描器**，"item 超时置 FAILED" 尚未实现；⑦ ✅ 队列状态全在 DB、无进程内事件历史，重启后 PENDING item 结构上可被继续认领；**重启复验未实测（待补）**；⑧ ⚠️ **部分落实**：认领条件确为 `next_run_at &lt;= #{nowUtc}`，SQL 内无 `NOW()` / `CURRENT_TIMESTAMP` / `DATE_ADD` / 时间字面量；但 `nowUtc` 由 `LocalDateTime.now(ZoneOffset.UTC)` 硬取，**不是 `Instant.now(clock)`**（见 §11.1 D-33）；⑨ ⚠️ **部分落实**：建 item、失败退避、认领 `started_at` 三处均显式赋值时间，未依赖 DDL 默认值；但**"等于注入 Clock 的时刻"这一确定性断言不可用**，因无 Clock bean；⑩ ❌ **未落实（未闭合）**：`AuditMetaObjectHandler` 与 `IdGen` 均未注入 `Clock`，仍是硬编码 UTC；见 §11.1 D-33。<br/>**范围外缺口**：`frontend/src/api/{task.ts,sse.ts}` 与 `frontend/src/hooks/useTaskStream.ts` **三个前端文件未交付（进 T07）**；**全量单测 170 / 0 fail / 0 error / 7 skipped（`BUILD SUCCESS`；**T06 时点**，T07-1 追加 6 例后为 176）**。<br/>**证据（验收实录，mock，8097，Flyway v6）**：`t06preflight` 8/8、`t06smoke` 12/12、`t06sse` 46/46、`t05e2e_async` 106/106、`t06negative` 61 PASS/0 FAIL/1 WARN/3 INCONCLUSIVE（3 条由 `CancelInFlightRaceTest`/`GenTaskWorkerTest`/`GenTaskControllerStreamAuthTest` 确定性覆盖，1 WARN = 终态后新订阅 emitter 无人 complete，见 T07）、`t06deadlock_stress` 8/8 与 16/16 并发全成功；**不写"测试全绿"**——`t06negative` 有 1 WARN + 3 INCONCLUSIVE，且 ⑥ 超时扫描器、① P95、② 认领并发 仍未实测（待补）；**D-35 SSE 错误响应已闭合**（`200` + `event: error`，真容器 curl 验四分支，契约变更见 D-37） |
| **T07** | **用例生成编排（重试 + 多级降级）**<br/>**T07-1 ✅ 已交付**：`CASE_GENERATE` 场景首次跑通（测试点 → 用例落库）；**T07-2 未开始**（三档降级 + 幂等编排 + few-shot 素材库）；**T07-3 未开始**（前端 4 个页面） | **T07-1 已交付（5 个新文件 + 1 个测试类，1301 insertions）**：`testcase/domain/TestCase.java`、`testcase/mapper/TestCaseMapper.java`、`testcase/dto/CaseDraft.java`、`generation/service/CaseGenerateHandler.java`、`backend/src/main/resources/mapper/TestCaseMapper.xml`、`backend/src/test/java/com/aittest/generation/service/CaseGenerateHandlerTest.java`；改动既有文件 `common/ErrorCode.java`（新增 `E_LLM_EMPTY(50006)`）。**包名是 `testcase` 不是 `case`**（`case` 是 Java 保留字，见 §11.1 D-38）<br/><br/>**T07-2 待交付**：`generation/orchestrator/{CaseGenerateOrchestrator,RetryPolicy,DegradePolicy,GenerationContext}.java`<br/>**T07-3 待交付**：`frontend/src/pages/tasks/{TaskList,TaskCreateDialog,TaskDetail,ProgressTimeline}.tsx`<br/>（`testcase/controller/CaseController`、`testcase/service/{CaseService,CaseReviewService}`、`testcase/domain/{CaseReview,ReviewAction}`、`testcase/dto/{TestCaseVO,CaseUpdateReq,ReviewReq}` 属 **T08**） | T05, T06 | P0 | ① mock provider 下全链路跑出用例，N 个测试点 → ≥N 条用例；② 每个 item 的 `attempts`、`prompt_tokens`、`cost_micro`、`latency_ms` 正确回写；③ **三档降级可复现**：构造坏 JSON → 走 repair 重试（attempts>1）；构造持续坏 → 走宽松解析落库且 `confidence=0.500`（**语义见 D-39：解析保真度，不是模型自评**）；构造上游 500 → 走 provider 重试后置 FAILED，**且 item 级 `error_code` 必须属 `E_LLM_*`**（`E_INTERNAL` 即失败，见 D-44）；④ 部分 item 失败时任务终态是 **PARTIAL 而非 FAILED**；⑤ **验证 T04 的记账装饰器在编排链路中被真实触发**：每条成功 item 对应 ≥1 条 `llm_call_log`，重试 item 按 `attempt_no` 递增可见；⑥ 用例落库带 `prompt_version`/`model`/`content_hash`；⑦ 任务详情页能看到逐 item 的耗时与错误码（**任务级 `error_code` 取首个失败 item 的码，`D-42` 已于 2026-11-17 修复**；取不到才回退 `E_INTERNAL`）<br/><br/>**【T07-1 已完成 · 实测】**`t07smoke.py` **24 PASS / 0 FAIL / 0 INCONCLUSIVE**（1 篇 OpenAPI 3 接口 → 抽出 9 个测试点 → 建 `CASE_GENERATE` 任务 → 终态 `SUCCESS done=9 total=9 produced=17` → `test_case` 17 行；断言链见 JOURNAL 阶段 9）；`t07upsert.py` **7 PASS / 0 FAIL**（真 MySQL 上验 `ON DUPLICATE KEY UPDATE` 的**撞键分支**与 `deleteStaleSeqNo` 不波及同任务其它 item —— Mockito 单测里 mapper 被 mock 掉，这条分支从未真跑过）；`t06negative.py` **63 PASS**（NEG-2a 换语义后通过）；**全量单测 176 / 0 fail / 0 error / 7 skipped**。**①⑤⑥ 已达成**；**② 字段全部回写**（`cost_micro` 在 mock 下恒 0，因 `model_price` 的 mock 行单价种子就是 0/0，**不是未回写**，见 JOURNAL 阶段 9 踩坑①）；**③ 只达成正常路径**（repair 重试/宽松解析待 T07-2）；**④ 引擎层已覆盖**（`GenTaskWorkerTest` 断言混合成功/失败 → PARTIAL），CASE_GENERATE 场景未单独构造；**⑦ 未达成**（前端页面属 T07-3）<br/>**【T07-1 未覆盖】**orchestrator 四件套、repair 重试、宽松解析与 `confidence=0.500`、few-shot 素材库、前端 4 页面 |
| **T08** | **人工评审与标注数据闭环** | `testcase/controller/CaseController.java`<br/>`testcase/service/{CaseService,CaseReviewService}.java`<br/>`testcase/domain/{CaseReview,ReviewAction}.java`<br/>`testcase/dto/{TestCaseVO,CaseUpdateReq,ReviewReq}.java`<br/>`testcase/mapper/CaseReviewMapper.java`<br/>（`RejectReason` 实体与 mapper **已在 T02 归入 `system/`**，本任务只读引用，见 §11.1 D-15）<br/>`frontend/src/pages/cases/{CaseBoard,CaseReviewDrawer,RejectReasonPicker}.tsx`、`frontend/src/api/cases.ts`、`frontend/src/types/cases.ts` | T07 | P0 | ① 采纳/驳回/编辑都落 `case_review` 并同步更新 `test_case.status`；② 驳回**必须**选字典原因码（不传返回 `40002`），自由文本选填；③ 编辑保存 `old_content`/`new_content` 完整快照（可 diff）；④ 批量评审返回 `{updated, skipped}`，跳过原因可查（如已终态）；⑤ 同一用例多次评审**只追加不覆盖**，当前状态取最后一条；⑥ 评审看板支持键盘快捷键（A 采纳 / R 驳回 / E 编辑）与自动下一条 |
| **T09** | **用例导出（Excel + JUnit 5 骨架）** | `export/controller/ExportController.java`<br/>`export/service/{CaseSnapshotBuilder,ExcelExportService,JUnitExportService}.java`<br/>`export/support/{JUnitNaming,ExcelColumnDef}.java`<br/>`frontend/src/pages/cases/CaseExportDialog.tsx`、`frontend/src/api/exportApi.ts` | T08 | P1 | ① `cases.xlsx` 可被 Excel/WPS 正常打开，含「用例」「统计」两个 sheet，中文不乱码；② 默认只导 ACCEPTED/EDITED，可通过 `statuses` 覆盖；③ JUnit 导出的 `.java` **能通过 `javac` 编译**（含中文 `@DisplayName` 正确转义）；④ 类名/方法名符合 Java 标识符规范（中文标题被转成拼音或 `case_001`，不留非法字符）；⑤ 空用例集返回 `40003` 而不是下载空文件；⑥ 导出文件名带任务号与时间戳 |
| **T10** | **执行结果导入与失败归因** | `execution/controller/ExecutionController.java`<br/>`execution/service/{ExecutionImportService,FailureTriageService,FailureStatsService}.java`<br/>`execution/parser/{ResultParser,JUnitXmlParser,CsvResultParser}.java`<br/>`execution/domain/{ExecutionRun,ExecutionResult}.java`<br/>（状态复用 `common.enums.ExecutionStatus`；`FailureCategory` 字典实体已在 T02 归入 `system/`，本任务只读引用，见 §11.1 D-14 / D-15）<br/>`execution/mapper/*.java`<br/>`frontend/src/pages/execution/{ExecutionList,ExecutionDetail,FailurePie}.tsx`、`frontend/src/api/execution.ts` | T08 | P1 | ① JUnit XML 与 CSV 都能导入并正确统计 total/passed/failed/skipped；② 大文件用 StAX 流式解析，50MB 文件不 OOM；③ 按 `classname+name` 映射到 `test_case`，页面展示**映射率**；④ 规则归因覆盖 TIMEOUT/ASSERTION/ENV/DEPENDENCY/DATA/UNKNOWN 六类；⑤ 归因结果允许人工纠正且 `triage_source` 变为 MANUAL；⑥ 失败分布饼图与明细表数据一致（同一 SQL 口径） |
| **T11** | **指标与成本看板** | `metrics/controller/MetricsController.java`<br/>`metrics/service/{MetricsService,CostService,ModelPriceService}.java`<br/>`metrics/domain/{ModelPrice,MetricSnapshot}.java`<br/>`metrics/dto/{OverviewVO,AcceptancePointVO,CostPointVO,QualityVO}.java`<br/>`metrics/mapper/*.java`、`backend/src/main/resources/mapper/MetricsMapper.xml`<br/>`frontend/src/pages/metrics/{OverviewDashboard,AcceptanceChart,CostChart}.tsx`、`frontend/src/api/metrics.ts`<br/><br/>**注**：`LlmCallLog` 实体/mapper 已由 T04 交付（见 §11.1 D-10），本任务**只读聚合**，不重复创建 | T07, T08, T10 | P0 | ① 采纳率口径与 §8.3 完全一致（**分母不含 DRAFT**），构造"3 采纳 1 编辑 2 驳回 4 未评审"数据，断言 accept_rate = 4/6 且 edited_rate = 1/6；② 驳回原因分布只按 `code` 聚合，未知归 OTHER；③ 成本按 task/day/model 三视角求和**与 `llm_call_log` 直接求和完全相等**（差值为 0）；④ 单用例成本 = 总成本 / 已采纳用例数，分母为 0 时返回 0 不返回 NaN；⑤ 所有指标接口支持 `from/to`，默认近 7 天；⑥ 耗时给出 p50/p95（用 SQL 近似或应用层排序）；⑦ **指标 SQL 必须在 `ONLY_FULL_GROUP_BY` 下可直接执行**：所有非聚合列显式列入 `GROUP BY`（确需"随便取一个"时写 `ANY_VALUE(col)` 显式表态，而不是靠 MySQL 宽容），**不许**用 `SET SESSION sql_mode = ''` / `SET sql_mode = REPLACE(@@sql_mode,'ONLY_FULL_GROUP_BY','')` 绕过。理由：MySQL **8.0 起 `ONLY_FULL_GROUP_BY` 是默认 `sql_mode` 的一部分**，本机恰好开着，所以"绕过"的写法在开发机看不出问题；一旦换到策略更严的托管实例（RDS/PolarDB 常在会话级再收紧），`GROUP BY t.status` 却 `SELECT t.id` 就报 `1055 Expression #1 of SELECT list is not in GROUP BY clause`，而这条链路（看板）恰恰是演示时第一个被打开的页面。**验收方式**：在 `@@sql_mode` 已含 `ONLY_FULL_GROUP_BY` 的会话里逐条跑 `MetricsMapper.xml` 的全部语句（含 `from/to` 绑定），并 `grep -c 'sql_mode' backend/src/main/resources/mapper/` **期望 0** —— 绕过语句的计数必须是 0，不是"有但没触发" |
| **T12** | **前端集成与交互打磨**<br/>**T12-1 ✅**（布局壳，`4ae14fd`/`19c2eb3`/`f75b36c`/`de76216`）<br/>**T12-2a ✅**（测试点评审落地页，`d73e0ba`）<br/>**T12-2b ✅**（状态映射收口，`4024747`）<br/>**T12-3 ✅**（三态与 `alert` 全量盘查，`7446c53`/`3602005`；抽取页崩在兜底页的真缺陷，`0fecb74`） | `frontend/src/components/layout/{AppShell,SideNav,TopBar}.tsx`<br/>`frontend/src/components/common/{DataTable,StatusChip,EmptyState,ErrorBoundary,ConfirmDialog,JsonViewer,PageHeader}.tsx`<br/>`frontend/src/components/charts/ChartCard.tsx`<br/>`frontend/src/routes/index.tsx`（完整路由 + 守卫；T02 建骨架，T12 补全）<br/>`frontend/src/hooks/{usePagedQuery,useDict}.ts`<br/>各页面接入统一组件<br/><br/>**已交付**：`components/layout/{AppShell,SideNav,TopBar}.tsx`、`components/common/{EmptyState,PageHeader,StatusChip,ErrorBoundary}.tsx`、`constants/{nav,docStatus}.ts`、`hooks/usePageQuery.ts`、`pages/testpoints/TestPointPicker.tsx`、`components/layout/__tests__/{navMatch.test.ts,layout.test.tsx}`(23 例)、`pages/testpoints/__tests__/{TestPointPicker,TestPointReviewPage}.test.tsx`(6 例)、`pages/docs/__tests__/DocDetail.test.tsx`(3 例)、`pages/cases/__tests__/CaseBoard.test.tsx`(2 例)、`components/common/__tests__/{StatusChip,ErrorBoundary}.test.tsx`(4 例)、`hooks/__tests__/usePageQuery.test.ts`(6 例)<br/>**未交付**：`hooks/{usePagedQuery,useDict}.ts`（分页换算落在 `usePageQuery`，未再拆 `usePagedQuery`；字典走 `system` 接口 + 页面内枚举，未抽 `useDict`）、`components/common/{DataTable,ConfirmDialog,JsonViewer}.tsx`（**刻意不建，见 D-57**） | T03, T05, T07, T08, T09, T10, T11 | P1 | ① 6 个模块全部可从左侧导航进入，URL 可直达可刷新；② 所有异步请求有 loading（骨架屏）/ error（重试按钮）/ empty（引导文案）三态；③ 全局错误统一走 `enqueueSnackbar`，不出现 `alert`；④ 表格分页/排序/筛选与后端 `PageQuery` 严格对齐；⑤ `tsc --noEmit` 零错误；⑥ 1280px 与 1920px 下布局无错位、无横向滚动条<br/><br/>**【T12-1/T12-2a/T12-2b 已完成 · 逐条状态】**<br/>**① 结构已闭合**：侧栏 7 项（概览 + 6 个业务模块），`routes/index.tsx` 静态 path **10 条**（`/login` + 7 导航 + `/docs/:id` + `/testpoints/:docId` + `*`），导航数据只在 `constants/nav.ts` 一处。`matchNavItem` 有 9 输入单测（含 `/tasks` 不得误命中 `/tasksomething`、多命中取最长、无命中返回 `undefined`）。**浏览器层证据仅覆盖 T12-1 阶段**：QA 用 Playwright + 本机 Chrome 实跑 **9 路由 × 1280/1920 = 18 组全 PASS**（`scrollWidth === clientWidth`、`body.scrollHeight === innerHeight`、Drawer 恰好 240px）；`/testpoints` 落地页为 T12-2a 新增，原先只做过 jsdom 覆盖（4 例）；**2026-11-16 已在真浏览器补上点击链路**（选文档 → 开始抽取 → 进度面板 → 列表刷新，任务 `T20261116-000004` 17/17 `SUCCESS`、`failed=0`），但**1280/1920 的布局实测仍只覆盖 T12-1 那 9 条路由**，`/testpoints` 自身的高度与横向滚动尚未量过<br/>**② 已达成（页面级）**：页面级查询全部齐三态；缺错误态的 3 处已补（`7446c53`）——`CaseBoard` / `TestPointReviewPage` 原本把错误分支写在「数组长度为 0」之后，而请求失败时 `records` 同样是空数组，于是「加载失败」被显示成「暂无用例」并配一句「先运行用例生成任务」，**用户在抽取刚失败之后被引导去再点一次抽取**；`TaskDetail` 的错误态只有「返回列表」没有重试。弹层（`DocUploadDialog` / `CaseExportDialog` / `CaseReviewDrawer` / `RejectReasonPicker` / `TaskCreateDialog`）走 mutation 的 `onError` → `toast`，不做页面级错误态是刻意设计。**但三态齐全不等于按钮按下去不崩**：用户点「开始抽取」时整页落到 `ErrorBoundary` 兜底页（`undefined.map`），根因是后端 `D-26` 改异步、前端类型与渲染仍是 T05 同步结构（`0fecb74`，见 `D-58`）。三态是**页面态**的完备性，覆盖不到「提交动作的返回值形状」——因此 T12 的验收须含一次从按钮出发的真实链路，已在 §12 登记为前置条件<br/>**③ 已达成**：`grep -rn 'alert(' src/` 与 `window.confirm` 均为 **0 处**；提示统一走 `utils/toast.ts` 的 `toast()`，由 `App.tsx` 把 notistack 的 `enqueueSnackbar` 注册给模块级函数（hook 只能在组件内取，模块级封装是为了让非组件代码也能提示）<br/>**④ 已达成**：分页换算五处全对——3 处走 `usePageQuery`（换算集中在 hook 的 `page + 1`），2 处内联（`DocList` / `TestPointPicker` 的 `page={query.page - 1}` 配 `page: nextPage + 1`），两处内联都在 `onRowsPerPageChange` 里把页码重置为 1。**排序侧无对齐对象**：全仓没有页面传 `sort` / `desc`，只有 `api/testpoint.ts` 暴露一个可选 `sort` 字符串，UI 未提供排序入口。新增 `hooks/__tests__/usePageQuery.test.ts` 6 例锁住换算（变异：去掉 `+ 1` → 6 例全红）<br/>**⑤ 已达成**：`tsc --noEmit` 0 错（2026-11-13 复跑）<br/>**⑥ 已达成（限 T12-1 那 18 组）**：两个必加的 flex 项——内层 flex 列加 `min-w-0`（否则宽表格把列顶宽、冒横向滚动条）、`main` 加 `min-h-0`（纵向 flex 子项 `min-height:auto`，不加则 `overflow-y-auto` 永不触发、滚动落到 `body`）<br/><br/>**【T12-1 关键取舍】**`Suspense` 边界**只放叶子**：`AppShell` 不能包 `PageBoundary`，否则任一页面 chunk 未就绪时整个壳（含侧栏顶栏）被替换成转圈，用户点一下菜单整页闪白。加载态兜底高度三档演进：`100vh`（比 `main` 高 49px → 闪多余滚动条）→ `40vh`（溢出归零但转圈偏上 187/271px）→ **`height:100%`**（盒子与 `main` 等高，实测偏移 0）。**`/login` 在壳外、父级是 `body`（无确定高度），必须继续 `minHeight:100vh`——两个值不能统一成一个**<br/>**【T12 测试基线】**前端 **14 files / 104 tests 全绿**（T12 起点是阶段 11 的 5 files / 57 tests），`vite build` 通过且 `charts` 仍是独立 chunk（403.87 kB / gzip 110.68 kB）。**两只脚都要踩**：`vitest` 不做类型检查（esbuild 直接剥类型），本轮就有一处 `@/types/case` 的错误导入在测试全绿的情况下被 `tsc` 抓出来——`tsc --noEmit` 与 `vitest run` 缺一不可，且**不能把 `tsc` 输出经管道传给 `tail` 之后的退出码当成 `tsc` 的退出码**（拿到的其实是 `tail` 的） |
| **T13** | **质量保障：单元 + 集成测试** | `backend/src/test/java/com/aittest/doc/{DocxParserTest,OpenApiParserTest}.java`<br/>`aicore/{StructuredOutputParserTest,MockProviderTest}.java`<br/>`generation/CaseGenerateOrchestratorTest.java`<br/>`metrics/MetricsServiceTest.java`<br/>`export/JUnitExportServiceTest.java`<br/>`backend/src/test/java/com/aittest/api/ApiSmokeIT.java`<br/>`backend/src/test/resources/{application-test.yml,fixtures/*}`<br/>`frontend/vitest.config.ts` + `frontend/src/**/__tests__/*.test.tsx` | T12 | P1 | ① `mvn test` 全绿，且覆盖：坏 JSON 修复 4 类、三档降级分支、采纳率口径、JUnit 生成可编译；② `ApiSmokeIT` 用 mock provider 跑通「上传→抽点→生成→评审→导出→导入→指标」全链路并断言关键数值；③ 测试**不依赖外网、不需要 API Key**（CI 友好）；④ 前端至少 3 个组件测试（CaseBoard 的键盘评审、StatusChip 色板、DataTable 分页）；⑤ **时区回归 `TimezoneIT`（MySQL-only，见下方⑥）——DB 侧与 JVM 侧必须各有一条**：<br/>**(I) DB 侧**（测"会话是否被钉住"）：(a) 在应用实际连接上执行 `SELECT CURRENT_TIMESTAMP(3), UTC_TIMESTAMP(3), @@session.time_zone`，断言 `@@session.time_zone='+00:00'` **且前两者之差 < 2 秒**（`CURRENT_TIMESTAMP` 取会话时区、`UTC_TIMESTAMP` 会话无关，两者相等即会话已钉住）；(b) 从 `ApplicationContext` **枚举所有 `DataSource` bean**（当前 1 个，将来多数据源自动覆盖），对**每一个**池**逐条**取连接断言同一组值，逐个打到 WARN 日志；若只有一个 bean 也必须校验它 —— **不得用 `JdbcTemplate` 做这些断言**（池已被自己占满，再取连接会阻塞 `connectionTimeout` 默认 30s 后抛 `SQLTransientConnectionException`，测试会以一个与时区无关的异常红掉）；N 以**实际 acquire 到的条数**为准，不硬编码；测试 profile 把 `maximum-pool-size` 降到 2~4。如需覆盖"连接重建"，用 `evictConnection()` 时**必须断言其返回 `true`** 并在**踢完之后新取的那条连接**上断言（返回 `false` 表示该连接仍忙、没被踢掉；不检查就是空转），且 **`assertNotSame` 新旧连接**。<br/>**(II) JVM 侧**（测"应用时钟是否仍是 UTC"）：临时把 JVM 默认时区改为 `Asia/Shanghai` 后做一次 MP insert，查回来的 `created_at` 仍须与 `UTC_TIMESTAMP(3)` 差 < 2 秒 —— 这条抓的是"有人把 `AuditMetaObjectHandler` 里的 `ZoneOffset.UTC` 改成无 Zone 的 `now()`"。<br/>> **两条缺一不可**：只做 (I) 则 JVM 侧无人看管；只做 (II) 则会话侧无人看管。早期版本只写了"断言表里的 `created_at`"，而那正好测的是唯一不受会话影响的那条路径 —— 会话漂成 +08 它照样绿（§3.2.1.1「测错对象」）。<br/>**(III) 跳过的条件必须显式**：`@Tag("mysql")` + `@EnabledIf` 判环境变量，**跳过时必须打 `WARN` 说明原因**（"未检测到 MySQL 连接，跳过时区回归"），不许静默 skip —— 静默 skip 会让"测试是绿的"变成"根本没用跑过"。<br/>⑥ **T13 不许把 `TimezoneIT` 切到 H2**（原因见 §11.1 D-18）：H2 对 `@@session.time_zone` 与 `UTC_TIMESTAMP(3)` 都不支持；**且实测发现 H2 的 `FOR UPDATE SKIP LOCKED` 语义与 MySQL 不同**（H2 2.x 该语法标注 `@Deprecated`，语义是"失败时静默跳过、不阻塞"，MySQL 是"跳过已锁行、继续返回其余行"）——**方言差异会让并发测试变成假绿灯**，所以凡涉及时区与行锁的用例一律只跑真实 MySQL |
| **T14** | **演示数据、文档与一键启动** | `README.md`<br/>`scripts/{init-demo.sh,reset-db.sh}`<br/>`backend/src/main/resources/db/demo/V100__demo_data.sql`<br/>`docs/{02-api.md,03-runbook.md,04-design-notes.md}`<br/>`docs/diagrams/*.mermaid`（三张图随代码演进同步更新）<br/>`backend/src/main/resources/application-prod.yml`（生产 profile，见 §11.1 D-09）<br/>**已交付**：七项产物全部落盘（2026-12-10） | T12 | P2 | ① 新机器按 README 三步（起 MySQL → `mvn spring-boot:run` → `npm run dev`）一次跑通，无手工改配置；② demo 数据含 1 份 OpenAPI 文档 + 1 个 SUCCESS 任务（含 3 个 PARTIAL 场景）+ 30 条用例（采纳 12 / 编辑 4 / 驳回 6 / 待评审 8）+ 1 次执行结果，**指标看板打开即有真实曲线**；③ `reset-db.sh` 可一键回到干净状态；④ `04-design-notes.md` 对四大难点各给出「问题→方案→取舍→量化结果」四段式说明（每节都须有可复核的量化数字与出处，见 `D-69`）；⑤ 运行手册列出所有错误码的含义与处置动作；⑥ **`application-prod.yml` 交付且可验证"失败"**：`--spring.profiles.active=prod` 且不提供 `DB_PASSWORD` 时**必须启动失败**（不允许任何默认值兜底），提供后才正常起；⑦ **运行手册必须有「手工修数据」一节**：写明人工连库须 `mysql --init-command="SET time_zone='+00:00'"`、GUI 工具连上先执行 `SET time_zone='+00:00'`，并附复核 SQL `SELECT id, updated_at, UTC_TIMESTAMP(3) ... LIMIT 5`（差值 > 2 秒即为写歪）。**必须点明"字面写 table、实际是行级"**：`ON UPDATE CURRENT_TIMESTAMP(3)` 只对被 `UPDATE` 命中的行求值，所以一次 `UPDATE ... WHERE id = 42` 污染的**恰好就是你正准备修的那一行**，`WHERE` 漏写才是整表污染 —— 这条不是"影响面小所以无所谓"，而是"你越急着修数据，越容易顺手把那一行的时间戳写歪 8 小时，而且复核 SQL 不跑就永远发现不了"。理由见 §3.2.1.2：任何人绕过连接池 `UPDATE`，`ON UPDATE CURRENT_TIMESTAMP(3)` 都会写进本地时间，而 T13 ⑤ 只测应用连接、抓不到这类脏数据；⑧ **`TimezoneGuard` 的 WARN 必须真的能被看见**：`application-prod.yml` 与服务启动参数里**不得把日志级别调到 WARN 以上**（`root: error` 之类会把 `[TZ-GUARD]` 整条吞掉），**不得新增 `logback-spring.xml` 之外的日志配置文件去覆盖级别**；README 的启动校验清单里加一条可执行验证——正常启动的日志中 `grep -c '\[TZ-GUARD\]'` **期望 0**（配置正确时不该出现），人为把 JDBC URL 里的 `forceConnectionTimeZoneToSession` 删掉后重启，`grep -c` **期望 ≥1**。理由：T03 ⑨ 的这条护栏本身只是 `log.warn`，一旦日志级别把它压掉，"有时区自检"就退化成"有个类叫 TimezoneGuard"，比没有更危险（见 §11.1 D-18 的同类现象：H2 的 `SKIP LOCKED` 也是"看着有、实际语义不对"）；⑨ **运行手册必须有一张「这些用例只能跑真实 MySQL」清单**（与 T13 ⑥ 同源，代码侧是约束、手册侧是给人看的）：`@@session.time_zone` 与 `UTC_TIMESTAMP(3)`（H2 直接语法/函数不存在）、`DEFAULT CURRENT_TIMESTAMP(3)` 的会话求值语义、`ON UPDATE CURRENT_TIMESTAMP(3)` 的触发路径、`FOR UPDATE SKIP LOCKED` 的并发语义（H2 标 `@Deprecated` 且"失败时静默跳过"≠ MySQL"跳过已锁行继续返回"）、`1406`/`1062` 的错误码映射（H2 错误码不同，映射失效）、`sql_mode` 的 `STRICT_TRANS_TABLES`/`ONLY_FULL_GROUP_BY`、唯一索引与 `utf8mb4` 字符长度语义。**可以留在 H2 的**：纯解析单测（`DocxParserTest`/`OpenApiParserTest`/`StructuredOutputParserTest`）与 `ApiSmokeIT`（mock provider 全链路） |

### 6.1 任务依赖图

```mermaid
graph LR
    T01["T01<br/>工程骨架与基础设施"] --> T02["T02<br/>通用基础设施与鉴权"]
    T02 --> T03["T03<br/>文档接入与解析"]
    T02 --> T04["T04<br/>Provider 抽象 + 提示词模板"]
    T03 --> T05["T05<br/>测试点抽取"]
    T04 --> T05
    T04 --> T06["T06<br/>异步任务引擎 + SSE"]
    T06 --> T05
    T05 --> T07["T07<br/>用例生成编排"]
    T06 --> T07
    T07 --> T08["T08<br/>人工评审与标注闭环"]
    T08 --> T09["T09<br/>用例导出"]
    T08 --> T10["T10<br/>执行结果导入与归因"]
    T07 --> T11["T11<br/>指标与成本看板"]
    T08 --> T11
    T10 --> T11
    T03 --> T12["T12<br/>前端集成与打磨"]
    T05 --> T12
    T07 --> T12
    T08 --> T12
    T09 --> T12
    T10 --> T12
    T11 --> T12
    T12 --> T13["T13<br/>单元 + 集成测试"]
    T12 --> T14["T14<br/>演示数据与文档"]
```

**关键路径（最长链，11 个节点）**：`T01 → T02 → T04 → T06 → T05 → T07 → T08 → T10 → T11 → T12 → T13`

> 注意两点：① `T11` 同时依赖 `T07/T08/T10`，所以最长链**串过 T10** 而不是走 `T09` 分支；② `T05` 依赖 `T06`（抽点复用异步任务引擎，见 §9 决策 5），因此 `T06` 被拉进了关键路径，链路比上一版多 1 个节点。
> 若需压缩工期：`T03` 可在 `T04→T06` 推进时并行准备解析器（`T05` 真正开工仍要等 `T06`）；`T09` 与 `T10` 可完全并行。并行后关键路径可压到 9 个节点。

### 6.2 里程碑建议

| 里程碑 | 完成范围 | 可演示内容 |
|---|---|---|
| M1「能跑通」 | T01–T07 | 上传 OpenAPI → 自动抽点 → 异步生成用例 → 实时看进度 |
| M2「能讲效果」 | T08–T11 | 评审出采纳率与驳回分布 → 导出 Excel/JUnit → 导入执行结果 → 成本看板 |
| M3「可对外演示」 | T12–T14 | 全站打通 + 测试覆盖 + 一键演示脚本 + 讲解稿 |

---

## 7. 依赖包清单

### 7.1 Maven（`backend/pom.xml`）

| 依赖（groupId:artifactId） | 版本 | 对应能力 |
|---|---|---|
| `org.springframework.boot:spring-boot-starter-web` | 3.3.5（parent 管理） | REST + 内嵌 Tomcat |
| `org.springframework.boot:spring-boot-starter-validation` | 3.3.5 | `@Valid` / JSR-380 参数校验 |
| `org.springframework.boot:spring-boot-starter-actuator` | 3.3.5 | 健康检查与指标端点 |
| `com.baomidou:mybatis-plus-spring-boot3-starter` | 3.5.9 | ORM、分页插件、乐观锁、雪花 ID |
| `com.baomidou:mybatis-plus-jsqlparser` | 3.5.9（同版本，勿单独升级） | **3.5.9 起 JSqlParser 被拆成独立模块**，只引 starter 时 `PaginationInnerInterceptor` / `OptimisticLockerInnerInterceptor` 会**编译不过**（找不到 JSqlParser 符号）。T05/T06/T08/T11 只要用到分页或乐观锁都依赖它——**代码检查报"未使用"时不要删**，删了必崩 |
| `com.mysql:mysql-connector-j` | 8.4.0 | MySQL 驱动 |
| `org.flywaydb:flyway-core` + `flyway-mysql` | 10.17.0 | 版本化建表与种子数据 |
| `org.projectlombok:lombok` | 1.18.34 | 减少样板代码（provided） |
| `com.alibaba:easyexcel` | 4.0.3 | Excel 用例导出（注解式、低内存） |
| `com.squareup:javapoet` | 1.13.0 | JUnit 5 骨架代码 AST 生成 |
| `com.networknt:json-schema-validator` | 1.5.2 | 模型输出的 JSON Schema 强校验 |
| `com.squareup.okhttp3:okhttp` | 4.12.0 | 调 LLM 网关，按次设超时 |
| `org.apache.poi:poi-ooxml` | 5.4.1 | docx 解析（段落 + 表格） |
| `org.springdoc:springdoc-openapi-starter-webmvc-ui` | 2.6.0 | 自动生成 OpenAPI 3 + Swagger UI |
| `org.apache.commons:commons-lang3` | 3.17.0 | 字符串/集合工具 |
| `commons-codec:commons-codec` | 1.17.1 | SHA-256（file_hash / content_hash） |
| `org.springframework.security:spring-security-crypto` | **由 Spring Boot BOM 管理（3.3.5 → 实测 6.3.4），pom 中不写 `<version>`** | 仅用 `BCryptPasswordEncoder`，**不引 spring-security starter**（避免自动配置拖入整套过滤器链）。不钉版本是刻意的：钉了就要随 Boot 升级手动跟，且容易与 BOM 里的其他 security 工件版本错配 |
| `org.springframework.boot:spring-boot-starter-test` | 3.3.5 | JUnit 5 + AssertJ + Mockito（test） |
| `com.h2database:h2` | 2.3.232 | 集成测试内存库，`MODE=MySQL`（test） |

**Maven 构建配置要点**：`<java.version>17</java.version>`；`spring-boot-maven-plugin` 打可执行 jar；`maven-surefire-plugin` 配 `argLine` 支持 mockito-inline（如需）。

### 7.2 npm（`frontend/package.json`）

| 依赖 | 版本 | 对应能力 |
|---|---|---|
| `react` / `react-dom` | ^18.3.1 | UI 框架 |
| `react-router-dom` | ^6.26.2 | 路由与鉴权守卫 |
| `typescript` | ^5.6.2 | 类型系统（dev） |
| `vite` | ^5.4.8 | 构建工具（dev） |
| `@vitejs/plugin-react` | ^4.3.1 | React 插件（dev） |
| `@mui/material` | ^5.16.7 | 组件库（表格/抽屉/对话框/日期选择） |
| `@mui/icons-material` | ^5.16.7 | 图标 |
| `@emotion/react` / `@emotion/styled` | ^11.13.0 | MUI 样式引擎 |
| `tailwindcss` | ^3.4.13 | 原子化样式（dev） |
| `postcss` / `autoprefixer` | ^8.4.47 / ^10.4.20 | Tailwind 编译链（dev） |
| `axios` | ^1.7.7 | HTTP 客户端 + 拦截器 |
| `@tanstack/react-query` | ^5.59.0 | 服务端状态、缓存、loading/error 三态 |
| `zustand` | ^5.0.0 | 全局 auth 状态（持久化） |
| `dayjs` | ^1.11.13 | 时间格式化与时区转换 |
| `recharts` | ^2.13.0 | 指标图表（折线/柱状/饼图） |
| `notistack` | ^3.0.1 | 全局 snackbar 通知 |
| `vitest` + `@testing-library/react` + `jsdom` | ^2.1.2 / ^16.0.1 / ^25.0.1 | 前端测试（dev） |
| `eslint` + `typescript-eslint` + `eslint-plugin-react-hooks` | ^9.11 / ^8.8 / **^5.0** | 代码规范（dev） |

> ⚠️ **`eslint-plugin-react-hooks` 必须是 5.x，不能是 4.x。**
> 4.x 的 peerDependencies 声明为 `eslint: ^3 || ^4 || ^5 || ^6 || ^7 || ^8`，**不含 9**；而本项目 `eslint` 锁 `^9.11`，两者一起装会直接 `npm install` 失败：
> ```
> npm error ERESOLVE unable to resolve dependency tree
> npm error peer eslint@"^3 || ^4 || ^5 || ^6 || ^7 || ^8" from eslint-plugin-react-hooks@4.6.2
> ```
> 5.x 才把 peer 范围扩到 `^9`。这是**设计阶段写错的版本号，不是实施偏差**，已在附录 §11（D-06）留档，避免以后有人"顺手降回 4.x 求稳"反而装不上。


> **版本冻结建议**：`react@18` 不要升 19（MUI v5 兼容性风险）；`tailwindcss` 不要升 v4（配置格式与 preflight 策略全变，会破坏与 MUI 的共存方案）。

---

## 8. 共享知识（跨文件约定）

> 这部分是"工程师写任何新文件前必须先读"的契约。不一致就是 bug。

### 8.1 统一响应体与错误码

```json
{ "code": 0, "message": "ok", "data": { }, "traceId": "b3f1c2d4e5a6478b" }
```

- 成功：`code = 0`，`message = "ok"`，`data` 可为对象/数组/null。
- **`data` 字段必须始终出现在 JSON 里（即使为 `null`）**：`ApiResponse` 用 `@JsonInclude(ALWAYS)` 锁定，前端 axios 拦截器靠"`data` 键是否存在"判断响应体 schema 是否一致。**禁止**改成 `NON_NULL`——那会让 `{"code":0,"message":"ok","traceId":"..."}` 缺 `data`，前端解包拿到 `undefined` 而不是 `null`，`data.length` 之类判空会抛 `TypeError`。
- **`traceId` 依赖 MDC 键名常量 `TraceFilter.MDC_TRACE_ID = "traceId"`**：`ApiResponse.currentTraceId()` 从 MDC 取这个键。改名不会编译报错，只会让所有响应的 `traceId` **静默变成空串**——排查链路直接断掉。T02 扩展 `TraceFilter` 时不要动这个常量名与 finally 清理逻辑。
- **禁止在 `ApiResponse` 上加任何会形成 getter 的新方法**（如 `isSuccess()` / `getOK()` / `hasData()`），除非同时加 `@JsonIgnore`。原因：Jackson 默认按 getter 反射序列化，`isSuccess()` 会**凭空多出一个 `"success": true` 字段**。实测代价：`/api/health` 响应体从 4 个字段变成 5 个，而前端按"字段数恒定"写的 schema 断言直接红掉，排查方向却会先怀疑拦截器。加工具方法请一律标 `@JsonIgnore`，或改成 `static` 工具。
- 失败：`code != 0`，`message` 为**面向用户的中文**（可直接 toast），技术细节只进日志。
- HTTP 状态码策略：业务错误统一 `200` + `code!=0`（前端 axios 拦截器按 `code` 判断）；**仅**鉴权失败用 `401`、未找到用 `404`、限流用 `429` 以兼容网关与浏览器行为。
- **注意 Spring 6.1 起静态资源/路由不匹配走的是两条不同异常**：`NoHandlerFoundException`（需 `spring.mvc.throw-exception-if-no-handler-found: true`）与 `NoResourceFoundException`（`spring.web.resources.add-mappings: false` 时抛）。`GlobalExceptionHandler` **必须两个都接**并统一映射为 `40401`，只接前者会让不存在的路径返回 Spring 默认错误页（HTML + `{"timestamp",...}`，前端解包直接崩）。
- **`DataIntegrityViolationException` 必须单独接住，不能落到兜底 `Exception` → `50000`。** 现状（T02 交付）该异常没有对应分支，于是"用户输入超长"和"唯一键冲突"都会伪装成"系统内部错误"，有两个后果：① 错误码说谎，用户以为系统坏了；② **`50000` 失去信噪比** —— 它本应只在"我们确实没想到"时出现，一旦开始覆盖"我们想到了但没接"，这个码就废了。要求：
- `1406 Data too long` → **`40004 E_FIELD_TOO_LONG`**，字段名从异常消息里提取后**必须白名单化**再回显（比对实体已知字段名），**禁止把 SQL 原文吐给前端**（会泄露表结构）
- `1062 Duplicate entry` → **`40902 E_DUPLICATE`**，`data.conflictOn` 给冲突类型（`doc_no` / `file_hash` / 其它），不返回键值本身
- 两条都要带 `traceId`

> 注：`1406` 与 `1062` 都是**应用层校验漏网**的症状。正确顺序是"应用层先判（长度/唯一性）→ DB 约束只作最后一道网"，见 §3.2.1.2 与 §8.1.1 字段长度清单。**不要让用户输入走到数据库约束才被发现。**

| code | 常量 | 含义 | 前端处置 |
|---|---|---|---|
| 0 | `OK` | 成功 | — |
| 40001 | `E_PARAM_INVALID` | 参数校验失败 | toast 具体字段 |
| 40002 | `E_REQUIRED_MISSING` | 必填缺失（如驳回未选原因） | 表单内联提示 |
| 40003 | `E_EMPTY_RESULT` | 无可导出/可操作数据 | toast 引导 |
| 40004 | `E_FIELD_TOO_LONG` | 字段超长（DB `1406 Data too long` 的应用侧映射） | toast 具体字段与上限 |
| 40101 | `E_UNAUTHORIZED` | 未登录/token 缺失 | 清 token 跳登录 |
| 40102 | `E_TOKEN_INVALID` | token 过期或被篡改 | 清 token 跳登录 |
| 40301 | `E_FORBIDDEN` | 无权限操作该资源 | toast |
| 40401 | `E_NOT_FOUND` | 资源不存在 | 404 页/空态 |
| 40901 | `E_STATE_ILLEGAL` | 状态机拒绝（如对 SUCCESS 任务 cancel） | toast 当前状态 |
| 40902 | `E_DUPLICATE` | 唯一键冲突（DB `1062 Duplicate entry` 的应用侧映射），`data.conflictOn` 给出冲突类型（`doc_no` / `file_hash` / 其它） | toast 并高亮重复项 |
| 42001 | `E_DOC_PARSE_FAILED` | **仅 `POST /api/docs/{id}/reparse`**：文档已删除或拿到了内容但解析不出来 | 已删除 → 提示"文档已删除，请重新上传"；否则展示 `parse_error` |
| 42002 | `E_DOC_UNSUPPORTED` | 不支持的格式/超大小 | toast |
| 42003 | `E_DOC_NOT_PARSED` | 文档未解析完成就发起生成 | toast 并禁用按钮 |
| 43001 | `E_TASK_NOT_RETRYABLE` | 任务非 PARTIAL/FAILED 不可重试 | 禁用按钮 |
| 43002 | `E_TASK_DEADLINE` | 任务超 deadline | 提示重试 |
| 50001 | `E_LLM_UPSTREAM` | 上游 5xx/网络错误（重试耗尽） | 显示"模型服务异常"，可重试 |
| 50002 | `E_LLM_TIMEOUT` | 调用超时 | 同上，建议降级模型 |
| 50003 | `E_LLM_RATE_LIMIT` | 429 限流 | 提示稍后重试 |
| 50004 | `E_LLM_PARSE_EXHAUSTED` | 结构化输出 3 轮修复仍失败 | 展示原始输出供排查 |
| 50005 | `E_SCHEMA_INVALID` | schema 校验不通过 | 同上，含字段路径 |
| 50006 | `E_LLM_EMPTY` | **结构合法但产出为空**（模型返回 `[]`）。挂了 `testcase.schema.json`（`minItems: 1`）时空数组**先**被判 `50005`，故**线上看到的是 `50005`**；本码只在"没有 schema 可校验"时兜底（见 §11.1 D-41） | 按"模型没给内容"处理、可重试；**不要显示成"系统内部错误"** |
| 50000 | `E_INTERNAL` | 未预期异常 | 通用提示 + traceId |

#### 8.1.1 字段长度清单（应用层先判，DB 约束兜底）

`V1__schema.sql` 里所有 `VARCHAR(n)` 都是**字符数**上限（`utf8mb4`，不是字节数），超一个字符就是 `1406`。本表只列**会被"外部内容"撑爆**的列——由代码生成的定长列（`doc_no` 16 字符、`file_hash` 64）不在内。

| 列 | 上限 | 内容从哪来 | 越界概率 | 处置 |
|---|---|---|---|---|
| `doc_source.name` | 255 | **用户上传的原始文件名** | 中。Linux 单段文件名上限恰好 255 **字节**，中文名 85 个汉字就到 255 字节但只有 85 字符（不炸）；可 macOS 允许 255 个**字符**，一个 300 字符的文件名在 Windows/macOS 上完全合法 | **拒绝** → `40004`，`message` 带实际上限与当前长度。不要自动截断：文件名是用户认领文件的唯一标识，截断后两个文件会同名 |
| `doc_source.storage_path` | 500 | 由文件名+ID 拼接生成 | **由上一行派生** | 校验 `name` 时一并校验拼接后的落盘路径长度。这是最容易漏的一条：`name` 过了 255 却把 `storage_path` 撑到 500+ |
| `doc_section.heading` | 500 | **文档内容**（解析器产出） | 高。真实需求文档的标题常带整段编号 | **截断** + WARN，保留前 500 字符。理由是"标题只是展示用，截断不影响解析"，而拒绝会让整份文档解析失败 |
| `api_operation.path` | 500 | **OpenAPI 文件的 `paths` key** | 高。实测踩过 612 字符的 path（见 §4.2.1 的 `parse_error` 示例） | **拒绝该 operation**（记入 `failedSections`），其余照常解析——单条 path 超长不该拖垮整份文档 |
| `test_point.title` / `test_case.title` | 500 | **LLM 输出** | 高，且**最容易被误判为"不是用户输入"**。模型完全可能把整段需求描述塞进 `title` | **截断** + `degraded=1`，并在 `llm_call_log` 记一条 WARN。理由是"拒掉整条 item 的代价远大于截断一个标题" |
| `case_review.reason_text` | 1000 | 用户自由文本 | 低（前端 `maxLength` 已限） | **拒绝** → `40004`。前端限了不代表后端可以不判：`curl` 与 Postman 直接打接口是绕过前端的 |
| `gen_task.error_msg` / `gen_task_item.error_msg` / `doc_source.parse_error` | 1000 | **异常消息 / 上游返回体** | 高。上游 5xx 的 HTML 错误页、`SQLException` 的长消息、`OpenAPI` 解析器的嵌套 cause 拼起来轻松过千 | **截断**，保留**头部 200 字符 + 尾部 200 字符**（中间 `…`）。只留头部会丢掉真正的根因——Java 异常链的 `Caused by` 往往在尾巴上 |

**为什么不能只靠 DB 约束**：`STRICT_TRANS_TABLES` 下报 `1406` 时，异常消息里的字段名是 **MySQL 的列名**（`Data too long for column 'title' at row 1`），把它直接回显给用户等于泄露表结构（所以 §8.1 要求白名单化）；更要紧的是**时机**——用户已经等了 LLM 十几秒，到落库才炸，整条 item 白跑，而校验本可以在起跑前做完。

**为什么不能只靠应用层校验**：写入路径不止一条（`BaseMapper`、手写 XML 批量插入、`V100__demo_data.sql`、运维手工 `INSERT`），任何一条漏判都会产生脏数据或 500。**DB 约束是唯一对所有路径都生效的一道网**，它的职责是"兜底"，不是"主要防线"。两层都要有，但**报错话术与错误码只由应用层决定**。

> 反过来，**如果 `sql_mode` 里没有 `STRICT_TRANS_TABLES`，这整张表就失去了意义** —— MySQL 会静默截断并返回成功，应用层以为存好了（见 §8.2 `sql_mode` 一行）。

### 8.2 ID 与时间

| 约定 | 规则 |
|---|---|
| 主键 | MyBatis-Plus 雪花 `bigint`。雪花策略在 `application.yml` 的 `mybatis-plus.global-config.db-config.id-type: assign_id` **全局声明**，实体上只需 `@TableId`（不必逐个写 `type`，但写了也不冲突）；**JSON 一律序列化为字符串**（`JacksonConfig` 全局注册 `Long → ToStringSerializer`），前端 TS 类型定义为 `string` |
| 业务单号 | `IdGen.docNo()` → `D20261107-000123`；`taskNo()` → `T20261107-000123`；`runNo()` → `R20261107-000123`。**分配机制 = 播种 + 重试，不是「撞库兜底」**：计数按「前缀 + 日期」隔离（三个前缀共用一个计数器会让 `doc_no` 跳号，而单号要写进 Excel 与 JUnit 注释供人追溯）；每个「前缀 + 日期」首次取号时由 `config/IdGenSeederConfig` 用**裸 `JdbcTemplate`** 查该表当日 `MAX(序号)` 作为起点（**SQL 不得带 `deleted = 0`**——唯一索引不看逻辑删标记，软删行照样占号，漏掉就播种偏小、重启继续撞键，与 §3.2.2 `file_hash <> ''` 是同一类陷阱）；撞键后**重新播种**（`nextAfterConflict`）而非 `++`，多实例才能一步收敛。写库调用点用 `generateWithRetry`，连续 3 次撞键抛 **40901**（不落 50000）；当日序号达 6 位上限（999999）同样抛 40901。**`generateWithRetry` 的 action 必须是一次独立事务边界**——事务内抛 `DuplicateKeyException` 后 Spring 已将其标记 rollback-only，同事务重试必然继续失败 |
| 数据库时间 | 所有 `datetime(3)` 字段**存 UTC**。锁死口径要**两处**：JDBC `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`（强制会话 `time_zone='+00:00'`）＋ Jackson `time-zone: UTC`。**只配 `serverTimezone=UTC` 是不够的**——它不改会话时区（详见 §3.2.1）。**DDL 侧不需要动，也不许动**：保持 `DEFAULT CURRENT_TIMESTAMP(3)` / `ON UPDATE CURRENT_TIMESTAMP(3)`，它会随已锁死的会话自动成为 UTC。**不要用 `DEFAULT (UTC_TIMESTAMP(3))` 做"双重保险"**：`ON UPDATE` 子句只接受 `CURRENT_TIMESTAMP`、语法上换不动（`ERROR 1064`），只换 `DEFAULT` 必然造成"插入 UTC / 更新会话"的双轨（见 §3.2.1.1 与 §11.1 D-16）。**用途区分：写库用 `CURRENT_TIMESTAMP` / `NOW(3)`（与会话同源、与默认值同轨），读与断言用 `UTC_TIMESTAMP(3)`（唯一会话无关的真 UTC）。** `created_at` **全表必有**；`updated_at` **仅 9 张可变表有**，只追加表与字典表刻意不设。两者均由 `MetaObjectHandler` 自动填充，**业务代码禁止手写**；DDL 侧另有 `DEFAULT CURRENT_TIMESTAMP(3) [ON UPDATE ...]` 兜底，绕过 ORM 的批量 SQL 也不会漏填 |
| 数据库 `sql_mode` | **`STRICT_TRANS_TABLES` 是依赖，不是可选项。** 全项目假定 MySQL 的 `sql_mode` 含 `STRICT_TRANS_TABLES` 与 `ONLY_FULL_GROUP_BY`：前者决定"超长/类型不符"是**报 `1406` 错误**还是**静默截断**，后者决定 `GROUP BY` 的写法。**没有它，`40004`/`40902` 这套映射全部失效而且不报错** —— 120 个字符写进 `VARCHAR(100)` 会被 MySQL 悄悄砍成 100 后成功返回，应用层以为存好了，前端展示却少了尾巴，这类脏数据只有等导出 Excel 被业务发现。要求：① 本机/T14 交付的初始化脚本**显式写 `sql_mode`**，不依赖 MySQL 版本默认值（8.0 默认含 `STRICT_TRANS_TABLES`，但 5.7 与部分云实例的默认值不同）；② **测试 profile 必须与生产一致**（`application-test.yml` 不得关掉 strict 模式换取"测试好过"——那等于测了一个不存在的数据库）；③ 应用启动时若检测到 `sql_mode` 缺 `STRICT_TRANS_TABLES`，打 WARN（与 `TimezoneGuard` 同一类"告警网"，见 T03 ⑨），不做语法层面的修复 |
| 软删 | 只有 `doc_source` 有 `deleted` 字段，由 MyBatis-Plus 逻辑删除接管（`logic-delete-field: deleted` / `1` / `0`）。**含义**：`BaseMapper` 的 `selectById`/`updateById`/`deleteById` 自动带条件；但**手写 XML 的聚合与存在性校验必须自己加 `deleted = 0`**，否则会把已删文档的用例算进指标 |
| API 时间 | Jackson 全局 `WRITE_DATES_AS_TIMESTAMPS=false`，格式 `yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`；前端 dayjs 转 `Asia/Shanghai` 展示 |
| 统计口径时间 | 指标接口的 `from/to` 按**用户本地日期**（`Asia/Shanghai`）解析后再转 UTC 查库，避免"昨天的数据算到今天"这类争议 |

### 8.3 指标口径（唯一真源，实现与文档必须一致）

| 指标 | 公式 | 说明 |
|---|---|---|
| 生成用例数 | `count(test_case)` | 含 DRAFT |
| 已评审数 | `count(status in (ACCEPTED, EDITED, REJECTED))` | **分母基准** |
| 采纳率 `accept_rate` | `(ACCEPTED + EDITED) / 已评审数` | EDITED 算"改后采纳" |
| 零修改采纳率 `strict_accept_rate` | `ACCEPTED / 已评审数` | 更严格的模型质量指标 |
| 编辑率 `edited_rate` | `EDITED / 已评审数` | 反映"可用但需修"的比例 |
| 驳回率 `reject_rate` | `REJECTED / 已评审数` | 三者之和为 1 |
| 测试点覆盖率 | `count(distinct test_point_id with ≥1 accepted case) / count(active test_point)` | 衡量"测全了没有" |
| 生成成功率 | `success_items / total_items` | item 级，不看内容质量 |
| 首次通过率 | `count(item.attempts=1 and status=SUCCESS **and task.retry_round=0**) / total_items` | **模型一次输出可用率**，最能体现编排质量。**`retry_round=0` 这个条件是必须的**：人工重投会把 item 的 `attempts` 归零，第二轮一次成功又变成 `attempts=1`，不排除就会把"跑了 5 次才成功"记成"首次通过"（见 `D-70`）。代价是同任务里第一轮就成功的子项也被一起排除——`retry_round` 是任务级不是子项级，这是**刻意偏保守** |
| 解析失败率 | `count(llm_call_log.error_code like 'E_LLM_PARSE%') / count(llm_call_log)` | 反映模板/schema 设计水平 |
| 单用例成本 | `sum(cost_micro) / max(已采纳数, 1)` | 分母为 0 返回 0 |
| 平均生成耗时 | `p50 / p95 of item.latency_ms` | 不用 avg（长尾会骗人） |

**为什么分母不能是所有用例**：未评审的用例不代表模型失败，只代表"人还没看"。把 DRAFT 放进分母会让"生成越多、指标越差"，激励完全反向。

**驳回原因归一化流程**：前端**只能从字典选**（`reject_reason.code`）→ `case_review.reject_reason_code` 直接落码 → 统计 `GROUP BY code`。自由文本 `reason_text` 仅作定性参考，**永不参与聚合**。历史脏数据处理：一次性迁移脚本按关键词映射到 code，无法映射的归 `OTHER`，不引入 LLM 自动归类（会污染标注真源）。

### 8.4 包命名与代码规范

```
com.aittest.{module}.{layer}
  ├── controller/     只做「入参校验 → 调 service → 转 VO」，禁止写业务判断
  ├── service/        业务编排，@Transactional 只在这一层
  ├── domain/         实体 + 枚举 + 状态机（不放 DTO）
  ├── dto/            请求/响应模型（*Req / *VO / *DTO）
  ├── mapper/         MyBatis-Plus Mapper 接口
  └── support/        纯函数工具（无状态、无 Spring 依赖）
```

- 枚举一律 `UPPER_SNAKE_CASE`，DB 存字符串（不存 ordinal，避免顺序变更导致数据错乱）。
- `controller` 方法名与路径语义一致：`list / get / create / update / remove / import`。
- `null` 纪律：service 返回值**永不为 null**，查不到抛 `BizException(E_NOT_FOUND)`；集合返回空集合。
- 事务边界：只在 service 的**写方法**上加 `@Transactional(rollbackFor = Exception.class)`；LLM 调用**绝不放事务内**（长事务会锁表）。

### 8.5 前端 API 封装约定

```ts
// src/api/http.ts —— 唯一出口，所有 api/*.ts 必须用它
// 1) baseURL = import.meta.env.VITE_API_BASE ?? '/api'
// 2) 请求拦截：注入 Authorization: Bearer <token>
// 3) 响应拦截：res.data.code === 0 → return res.data.data（直接解包！）
//               code === 40101/40102 → 清 token + 跳 /login
//               其余 → enqueueSnackbar(message, {variant:'error'}) + reject
// 4) 所有函数返回 Promise<T>（T 是解包后的业务数据，不是 AxiosResponse）
```

- 组件里**永远不出现** `axios.get`，只 import `@/api/xxx`。
- 查询类接口统一走 `usePagedQuery(key, fetcher, params)`，不用手写 `useEffect`。
- 枚举文案统一从 `@/types/common.ts` 的 `*_LABELS` 常量取，不散落在组件里。
- 时间展示统一 `formatTime(iso)`（`@/utils/time`），不做 `new Date(...).toLocaleString()`。
- SSE 只用 `@/api/sse.ts` 的 `subscribeTask(taskId, handlers)`，内部处理 token query、重连退避、`snapshot` 对齐。

### 8.6 提示词模板规范

| 项 | 约定 |
|---|---|
| 存放路径 | `backend/src/main/resources/prompts/`（classpath，随 jar 发布） |
| 文件命名 | `{scene}_{verb}.v{major}.md`，例：`case_generate.v1.md`、`case_repair.v1.md`。**升级内容=新增文件+DB 新版本**，不改历史文件 |
| 文件结构 | YAML front-matter + Markdown 正文（正文即 prompt） |
| front-matter 字段 | `code`（= `prompt_template.code`）、`version`、`scene`（`TESTPOINT_EXTRACT`/`CASE_GENERATE`/`CASE_REPAIR`/`FAILURE_TRIAGE`）、`output_schema`（指向 `schema/*.json`）、`model_hint`（推荐模型，非强制） |
| 占位符 | 双大括号 `{{var}}`。`PromptRenderer` 渲染时**变量名必须完全匹配**，缺变量直接抛异常（不做静默空串替换，否则会生成看似成功实则错误的 prompt） |
| 变量契约 | `TESTPOINT_EXTRACT`: `{{doc_title}} {{operation_json}} {{categories}} {{max_points}}`；`CASE_GENERATE`: `{{api_spec}} {{test_point}} {{priority_rules}} {{case_types}} {{few_shot}}`；`CASE_REPAIR`: `{{original_output}} {{validation_error}} {{schema}}` |
| 版本生效 | `prompt_template.is_active=1` 的唯一版本被使用；激活新版本时同 code 其他版本自动置 0（service 层保证） |
| 可追溯 | `test_point.prompt_version` / `test_case.prompt_version` 记录产出时的模板版本 → 可做"模板 A/B 效果对比" |

### 8.7 AI 调用的硬性约束（防踩坑清单）

1. **temperature 分场景**：抽点 0.2、生成 0.4、修复 0.0。修复必须 0，否则修复本身又不稳定。
2. **超时必须三层都有**：OkHttp `readTimeout`（60s）+ `Future.get(timeout)`（75s）+ 任务 `deadline_at`（30min）。任一层兜住都行，三层都漏就会挂死线程池。
3. **thread pool 必须用 CallerRunsPolicy 之外的有界策略**：队列满 → 抛 `RejectedExecutionException` → 捕获后把 item 改回 PENDING 并 `next_run_at = now + 10s`。**绝不静默丢弃**。
4. **不在事务内调模型**：`@Transactional` 方法里出现 OkHttp 调用 = 长事务 = 连接池枯竭。
5. **失败也要写 `llm_call_log`**：上游 500 时 tokens 可能已消耗，不记账成本会失真。
6. **禁止 mock 兜底真实失败**：`provider=mock` 只能显式指定，**不允许**在真实 provider 失败后自动降级到 mock（会静默污染评估数据）。`ai.fallback.enabled` 默认 `false`。

### 8.8 本地配置 `.env` 的加载约定

> 这是新同学最容易踩、且踩了不容易发现的一环：**改 yml 里没有密码，改 `.env` 才有用。**

#### ① 加载机制：双候选路径

`backend/src/main/resources/application.yml` 通过 `spring.config.import` 导入 `.env`：

```yaml
spring:
  config:
    import:
      - optional:file:./.env[.properties]      # 从 backend/ 启动时命中
      - optional:file:../.env[.properties]     # 从仓库根启动时命中
```

| 细节 | 说明 |
|---|---|
| **两个候选路径** | 兼容 `cd backend && mvn spring-boot:run` 与 `mvn -f backend/pom.xml spring-boot:run` 两种启动方式，**不要求开发者必须在某个目录下启动** |
| `optional:` 前缀 | 文件不存在时不报错启动（CI / 生产无 `.env`，靠真实环境变量），否则新克隆仓库的人第一步就起不来 |
| `[.properties]` 扩展名提示 | `.env` 不是标准 properties 文件名，必须显式声明按 properties 格式解析（`KEY=VALUE` + `#` 注释）；**不要**写成 yaml 语法 |
| 优先级 | 真实环境变量 > `.env` > `application.yml` 占位符默认值 > 代码内默认值 |
| `.env` 位置 | 仓库根目录一份（见 §2.1）。**`.env` 被 `.gitignore` 忽略、永不入库**；入库的只有 `.env.example` |

#### ② 键名 ↔ 占位符对照表（新增配置时必须同步维护）

| `.env` 键 | `application.yml` 中的写法 | 缺省行为 | 是否敏感 |
|---|---|---|---|
| `AI_PROVIDER` | `${AI_PROVIDER:mock}` | `mock`（离线可跑） | ❌ |
| `AI_BASE_URL` | `${AI_BASE_URL:}` | 空 | ❌ |
| `AI_API_KEY` | `${AI_API_KEY:}` | 空 → 真实 provider 调用时抛 `E_LLM_UPSTREAM` 并给出可读原因 | ✅ **禁止入库** |
| `AI_MODEL` | `${AI_MODEL:mock-model}` | **`mock-model`（不能是空串）** | ❌ |
| `AI_TIMEOUT_SECONDS` | `${AI_TIMEOUT_SECONDS:60}` | 60 | ❌ |
| `AI_TEMPERATURE_TESTPOINT` / `_GENERATE` / `_REPAIR` | 同名占位符 | 0.2 / 0.4 / 0.0 | ❌ |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` | 同名占位符 | `127.0.0.1` / `3306` / `ai_testcase` / `root` | ❌ |
| `DB_PASSWORD` | `${DB_PASSWORD:}` | **空字符串**（本地 root 空密码可直接跑） | ✅ **禁止入库** |
| `SPRING_PROFILES_ACTIVE` | `${SPRING_PROFILES_ACTIVE:dev}` | `dev` | ❌ |
| `SERVER_PORT` | `${SERVER_PORT:8080}` | `8080` | ❌ |
| `AUTH_TOKEN_SECRET` | `${AUTH_TOKEN_SECRET:}` | **空 → 启动期生成一次性随机密钥并 WARN**（克隆即跑；代价是重启后旧 token 全失效） | ✅ **禁止入库** |
| `AUTH_TOKEN_TTL_HOURS` | `${AUTH_TOKEN_TTL_HOURS:168}` | 168（7 天） | ❌ |
| `EXPORT_MAX_ROWS` | `${EXPORT_MAX_ROWS:5000}` | 5000（单次导出行数上限，防 OOM） | ❌ |
| `EXPORT_TEMP_DIR` | `${EXPORT_TEMP_DIR:exports}` | `exports`（相对后端工作目录；JUnit zip 的临时落盘位置） | ❌ |
| `EXPORT_JUNIT_PACKAGE` | `${EXPORT_JUNIT_PACKAGE:com.aittest.generated}` | `com.aittest.generated`（生成的 JUnit 5 骨架的默认包名，T09 可被请求参数覆盖） | ❌ |
| `EXPORT_JUNIT_TIMEOUT_SECONDS` | `${EXPORT_JUNIT_TIMEOUT_SECONDS:30}` | 30（单个 JUnit 方法骨架的 `@Timeout` 缺省值） | ❌ |
| `STORAGE_DIR` | `${STORAGE_DIR:uploads}` | `uploads`（相对后端工作目录；**原始上传文件的落盘根目录**，实际按 `uploads/docs/yyyyMMdd/uuid.ext` 分层。T03 引入 `config/StorageProperties`，`@ConfigurationProperties(prefix = "storage")`） | ❌ |

> **本表按前缀分组**，`STORAGE_DIR` 虽属运行时目录一类，仍放在表尾而不插进 `EXPORT_*` 中间——它和 `EXPORT_*` 的相近之处只有"都是相对路径"，语义上一个存**用户输入**（丢了要用户重传）、一个存**可再生的导出产物**（丢了重新导）。**混淆这两者的代价不对等**，所以宁可让表格分组的边界与语义边界一致。

**`AUTH_TOKEN_SECRET` 空值降级的取舍**：允许为空是刻意的——否则新克隆的仓库第一步就起不来，违背"零配置可跑"。但代价必须明确：**每次重启都会重新生成密钥，已签发的 token 全部失效**（演示时表现为"刚登录又被打回登录页"）。生产由 `application-prod.yml`（T14）用 `${AUTH_TOKEN_SECRET}` 无默认值形式强制注入，缺失即启动失败。

**相对路径配置项的坑（`EXPORT_TEMP_DIR` / `STORAGE_DIR` 同罪）**：两者都是**相对路径**，解析基准是**后端进程的工作目录**（`mvn spring-boot:run` 时是 `backend/`，`java -jar` 时是启动目录）。所以"从仓库根启动"和"从 `backend/` 启动"会落到两个不同目录——同一个 `STORAGE_DIR=uploads`，两处启动就是两个互不相见的文件库，症状是"刚传的文档打不开、重启后又好了"（其实是换了个目录）。要求固定**三条**：① `Path.of(dir).toAbsolutePath().normalize()` 后再用；② **在首次建出当日目录时打一行 INFO 实际绝对路径**（T03 已按此实现，实测从 `backend/` 启动落到 `backend/uploads/docs/20261107/…`）；③ **配置项本身要兜空**（见下方专段）。T09 的 zip 落盘照同一套做。**为什么不能只靠"约定从 backend/ 启动"**：约定是文档，`java -jar` 与 IDE 的运行配置都绕过它，而这类错误不会报错、只会让数据看起来"凭空消失"。

**第 ③ 条为什么必须单独写：`normalize()` 管路径形状，不管空值兜底。** 实测 `Path.of(x).toAbsolutePath().normalize()`（Java 17）：

| 输入 | 结果 | 说明 |
|---|---|---|
| `"uploads"` | `<工作目录>/uploads` | 正常 |
| `""`（空串） | **`<工作目录>` 本身** | **不报错**。文件落到 `backend/docs/…`，与预期的 `backend/uploads/docs/…` 只差一层，长得极像，**比换目录更难发现** |
| `"  "`（纯空白） | 抛 **`InvalidPathException`** | 它**不是** `IOException` 的子类——落在 `catch (IOException)` 之外就是 `50000`，且现场只有"系统内部错误" |
| `null` | 抛 `NullPointerException` | 同属"没接住就 50000" |

**触发路径很日常**：`.env` 里写成 `STORAGE_DIR=`（**有键无值**）。此时 Spring 绑定出的是**空串**，**不会**回落到 `${STORAGE_DIR:uploads}` 的默认值——占位符的 `:默认值` 只处理"键不存在/不可解析"，不处理"键存在但值为空"。环境变量被设成空串同样如此（"设了"就算存在）。

**要求**：`*_DIR` 类配置在**绑定的 setter 里**做 `isBlank()` 回落默认值 + `trim()`，不要在调用点散着判空；并在回落时打一行 DEBUG/INFO（"STORAGE_DIR 为空，回落 uploads"），否则"为什么落到工作目录"永远查不出来。**判据**：`.env` 写 `STORAGE_DIR=` 启动后，首个上传的落盘日志仍应显示 `…/uploads/docs/<日期>/`，而不是 `…/docs/<日期>/`。

> **✅ 实现状态：已落实（T03 `689286b` 之后的补丁）。** `StorageProperties.setDir` 已做 `isBlank()` 回落 + `trim()`，并在字段注释里写清两条失败路径（空串→工作目录、空白串→`InvalidPathException`）。实测（本机 Java 17 / Windows）：
> - `STORAGE_DIR=`（空串）→ 首次落盘日志 `[DOC-STORAGE] 原始文件根目录 dir=…\backend\uploads`，**回到 `uploads`**
> - `STORAGE_DIR='   '`（纯空白）→ 同样回落 `uploads`，日志中 `InvalidPathException` 计数 **0**
>
> 记录见 **§11.1 D-21（已闭合）**。

**`AI_MODEL` 的缺省值必须是 `mock-model`，不能是空串**——`V2__dict_and_config.sql` 的 `model_price` 种子行里 mock 的 `model` 正是 `mock-model`（单价 0/0）。若缺省为空串，`llm_call_log.model = ''` 与 `model_price.model` 关联不上 → 成本归集查不到单价，mock 演示的成本恒为 0 且**看不出是"算对了"还是"没算"**。这属于"明确非敏感值"，不违反下面"禁止默认密码/Key"的硬约束。

**`SERVER_PORT` 的特殊坑**：Spring 宽松绑定会把它直接映射成 `server.port`，且**环境变量优先级高于 `application.yml`**。本机沙箱注入 `SERVER__PORT=59173` 时应用会抢 59173 启动、vite proxy 打 8080 全部 404——这就是 §11.1 **D-07** 加 `spring-boot:run` 端口锁的直接原因。换端口请用 `SERVER_PORT=9090`（认这个）或 `mvn spring-boot:run -Dapp.port=9090`（绕过环境变量），不要两处混填。

**占位符一律写成 `${KEY:默认值}` 形式**，不写 `${KEY}`。理由：不写默认值时缺失即启动失败，而本项目要求"克隆下来零配置能跑起来"（mock provider + 本地空密码 MySQL）。

#### ③ 新增配置项的固定动作（四步，缺一不可）

```
① 先加 .env.example  →  ② 再加 yml 占位符  →  ③ 本地 .env 填值  →  ④ 写盘类配置另补 .gitignore
```

| 步骤 | 动作 | 漏了会怎样 |
|---|---|---|
| ① | 在 `.env.example` 追加 `KEY=` 并加注释说明可选值与来源 | 别人不知道该配什么，只能翻代码猜；新配置永远进不了新环境 |
| ② | 在 `application.yml` 写 `${KEY:默认值}`，**同时在上表登记一行** | 配置项存在但没人用；或用了 `${KEY}` 无默认值导致零配置启动失败 |
| ③ | 本地 `.env` 填真实值 | —（仅影响自己，不影响他人） |
| ④ | **仅当该配置项指向一个写盘目录**（`*_DIR`）：同一个 commit 里把它加进 `.gitignore` | 产物出现在 `git status` 里，`git add .` 迟早把它带进仓库。`exports/` 就是这么漏的（见下方硬约束） |

**硬约束**

- **禁止在 `application.yml` / `application-dev.yml` 里写任何默认密码、默认 API Key、默认 token**。默认值只能是"空字符串"或"明确非敏感的本地值（`127.0.0.1`、`3306`、`mock`）"。一旦写了，它会一路带到生产，且 code review 时很难被发现——因为它"看起来只是个默认值"。
- **禁止提交 `.env`**。`.gitignore` 已含 `.env`（规则在第 25 行）。若发现自己 commit 里出现 `.env`，必须 `git rm --cached .env` 并**轮换已泄露的所有凭据**（历史 commit 里删不掉）。
- **任何"写盘的配置项"必须与它的产物目录在同一次提交里进 `.gitignore`**（即上面第 ④ 步）。配置项解决"写哪儿"，`.gitignore` 解决"别提交"，漏了后者就是给下一个人埋雷。**现状核查**：`.gitignore` 已含 `data/` `uploads/` `exports/` `logs/`（`exports/` 于本批补齐，见 §11.1 D-20，已实测 `git check-ignore -v backend/exports/x.zip` → `.gitignore:39:exports/`）。**仍存的一处缺口**：`.env.example` 里有 `STORAGE_DIR`，**却没有 `EXPORT_TEMP_DIR`**（下面第 ① 步漏了一半）——列入 **T09**。**判据**：跑一次上传 + 一次导出后 `git status --short` 必须只显示源码改动；出现 `uploads/…` 或 `exports/…` 即为漏登记。
- `application-prod.yml`（T14 交付）**不允许出现任何 `${KEY:默认值}`**，一律 `${KEY}`——生产环境缺配置必须启动失败，而不是静默降级到本地默认值。

---

## 9. 风险与待明确事项

> 以下 8 项需要用户拍板。每项给出**默认建议 + 理由 + 不决策的后果**，未拍板时按"默认建议"执行。

| # | 待明确事项 | 默认建议 | 理由 | 若按默认执行的代价 |
|---|---|---|---|---|
| 1 | **docx 解析是否必须** | **必须，但只抽纯文本 + 表格**（POI，不做版式/图片/公式） | 真实需求文档大量是 docx，不支持会显得"只会玩 json"；POI 是加分项但不必做深 | 多约 0.5 天；若 POI 表格抽取遇合并单元格异常，降级为"只抽段落" |
| 2 | **是否要多用户 / RBAC** | **不做**。单用户 + 简单 Token；但所有主表**预留 `created_by`** 字段 | 多用户偏离主线、收益低于成本，预留字段成本近乎为零、且显得有前瞻性 | 前端无需用户管理页 |
| 3 | **模型供应商偏好** | **默认 `openai-compatible`**，文档给出 DeepSeek / Qwen / 本地 vLLM 三种 base_url 示例；`mock` 作为默认 provider 保证离线可跑 | OpenAI 协议已是事实标准，一套代码通吃所有网关；`mock` 默认开启可保证离线环境下也能演示 | 需要用户自备一个 API Key 才能看到真实效果；成本约 0.5~2 元/百次调用 |
| 4 | **是否需要真实执行用例（跑 JUnit）** | **不做**。只做"结果回传导入" | 真跑测试需要沙箱隔离、依赖管理、安全审计，工程量是主线的 2 倍，且**工程价值低于"结果分析"**（分析才是 AI 能发挥的地方） | 需要在项目说明里明确写"结果回传分析"而非"测试执行" |
| 5 | **测试点抽取是否与用例生成共用异步引擎** | **共用**。`gen_task.scene` 区分 `TESTPOINT_EXTRACT` / `CASE_GENERATE` | 一套状态机 + SSE + 重试逻辑，省掉约 40% 重复代码；也让"抽点慢"不再是同步接口的痛点 | `gen_task_item.test_point_id` 在抽点场景下可空，需要 schema 允许 NULL |
| 6 | **指标是否物化（`metric_snapshot`）** | **MVP 不物化**，全部实时 SQL 聚合；表先建好但不写入 | 单机数据量（万级用例）实时聚合 < 100ms，物化会引入"数据不一致"的信任问题 | 若后续接真实大流量，需补一个夜间 `@Scheduled` 写入 snapshot 的任务 |
| 7 | **用例步骤的编辑形态** | **结构化数组 + 行编辑器**（每行一条步骤），不做富文本 | 富文本会产生 HTML 脏数据，导出 Excel 与生成 JUnit 都要额外清洗；结构化数组天然可 diff、可导出 | 复杂前置条件（含表格）表达能力受限，可在 `precondition` 里用纯文本兜住 |
| 8 | **OpenAPI 复杂 schema（oneOf/anyOf/discriminator）** | **只做一层浅展开，深度 ≤3 层截断**，超限处写 `"…(truncated)"` 并在 prompt 中提示"该参数结构复杂，请覆盖主要分支" | 完整展开会撑爆 prompt 并引入环；截断信息损失可通过"提示模型自行覆盖"部分补偿 | 复杂接口的测试点质量略低，属可接受折衷 |

**已识别但不阻塞的技术风险**

| 风险 | 影响 | 缓解 |
|---|---|---|
| SSE 注册表是进程内内存 | 多实例部署时客户端只连到一台，收不到其他实例的进度 | 明确标注为已知限制；单机部署不受影响；扩展点已留（`ProgressPublisher` 接口化） |
| MySQL 当队列用，`SKIP LOCKED` 依赖 MySQL 8 | 无法在 MySQL 5.7 运行 | `pom`/README 明确要求 MySQL 8.0+ |
| 长文档（>200 页）章节切分过粗 | 单次 prompt 超窗 | `DocService` 二次切分：超 6000 字 section 按段落切块并加 `chunk_index` |
| 模型输出中文用例质量波动 | 采纳率不稳定 | 模板内置 3 条 few-shot；`temperature=0.4`；指标看板按 `prompt_version` 分组对比，用数据驱动改模板 |
| **业务单号不是"序列"，是"播种 + 撞键重试"**（`IdGen`，见 §11.1 D-17） | ① 多实例/重启后的**首个**号一定撞一次键才收敛（多一次 `INSERT` 往返）；② 号码**不保证全局单调**——两个实例可能各拿到相邻号再靠重试错开，导出文件里单号大小与实际创建顺序可能不一致；③ 单日同一前缀 99.9 万次写入是硬上限 | **这是刻意的"不做什么"**：真正的序列要 `SELECT ... FOR UPDATE` 锁行或独立号段表，等于给每次创建都加一把跨实例的锁，而本项目单机部署、日写入量级在千级，**不值得**。明确写在 §9 而不是留给后人猜：**一旦要上多实例，必须换成 DB 序列表（或 Redis `INCR` 号段），届时回改 §8.2 并把上面三条一并删掉** |
| **`storage_path` 的双模式读取（相对 + 绝对兼容）是过渡态**（D-22） | 多一条 `Path.isAbsolute()` 分支，以及"同一个字段可能有两种格式"的认知负担；任何按 `storage_path` 做字符串处理的新代码都要记得这点 | **退役条件（写死，不靠记性）**：`SELECT COUNT(*) FROM doc_source WHERE storage_path LIKE '%:%' OR storage_path LIKE '/%'` **恒为 0** 之后即可删除该分支。三步执行：① 跑一次上述 SQL 确认 0；② 删 `resolveStoredPath` 里的 `isAbsolute()` 分支，改为直接 `baseDir().resolve(p)`；③ 回改本节与 §3.2 删掉"双模式"字样。**T14 的 `V100__demo_data.sql` 必须一开始就写相对路径**，否则这个过渡态会永远退不掉 |

---

## 10. 设计自检

| 检查项 | 结论 |
|---|---|
| 四大难点是否都有明确的代码落点 | ✅ 难点1→`aicore/structured` + `orchestrator`；难点2→`doc/parser` + `testpoint`；难点3→`generation`；难点4→`testcase` + `metrics` |
| 任务依赖是否存在悬空引用 | ✅ 所有前置任务号均在列表内（T01–T14） |
| 任务依赖是否成环 | ✅ 已用脚本对 14 个任务做 DFS 拓扑校验：无环、无自依赖、无悬空引用 |
| 最长依赖链 | ✅ `T01→T02→T04→T06→T05→T07→T08→T10→T11→T12→T13`，**11 个节点**（与 §6.1 及脚本实测一致） |
| 任务依赖图与依赖表是否同源 | ✅ 14 个节点在 §6.1 图与 §6 表中一一对应，无多无缺 |
| Mermaid 图是否可渲染 | ✅ 文档内 7 张图 + `docs/diagrams/` 下 3 张图，共 10 张已通过 mermaid v11 `parse()` 校验 |
| 每个任务是否 ≥3 个文件 | ✅ 最少的 T13 含 8 个测试文件 + 2 个资源文件 |
| 每个任务是否可独立验收 | ✅ 每条均给出可量化验收标准（含断言口径） |
| 是否引入了 PRD 之外的功能 | ✅ 未引入；仅新增 `system/dict` 只读接口（服务前端枚举，属必要基础设施） |
| 是否引入 Redis/MQ/外部中间件 | ✅ 无。队列=MySQL 表，推送=SSE，缓存=进程内 |
| 指标口径是否可被 SQL 直接验证 | ✅ §8.3 全部为 `count`/`sum` 表达式，无模糊表述 |
| 实施偏差是否留档 | ✅ §11 逐项记录 **70 条**偏差（D-01~D-70：6 个设计缺口补字段/文件、1 个设计阶段版本错误、1 个环境适配、1 个类型精度对齐、1 个职责倒挂调整、2 个文档表格与配置漂移、1 个时区配置不足、1 个运行期可选依赖、1 个枚举单一真源收敛、1 个字典归属调整、1 个时间列默认值方案定稿并修正前条错误结论、1 个业务单号分配机制由「撞库兜底」改为「播种+重试」、1 个测试环境方言差异（H2 不可替代真实 MySQL 的场景）、1 个落盘目录从 tmpdir 改为可配置持久目录、1 个运行时产物目录与 `.gitignore` 的联动规则、**1 个曾以「文档已要求、实现未落实」登记的开放项（D-21，已闭合）**、1 个 `storage_path` 取值语义（绝对→相对 + 双模式兼容）、1 个复用分支的文件自愈与脏路径降级、1 个设计未列的"提示词试跑"端点（D-24）、1 个 `LlmException` 无人接住导致 `50001` 静默降级成 `50000`（D-25）、1 个**去重与取代的时间尺度混淆**导致多单元文档 ACTIVE 数随机（D-26）、1 个**注释承诺的失败隔离被一次编辑悄悄删掉**（D-27））。**D-21 的存在方式与前 20 条不同**：它曾在登记时**就不成立**——留着是因为"文档写 A、代码是 B"正是本节要仲裁的情形，不登记就等于默许文档说谎；现已修复并按纪律保留编号。**D-24/D-25 也有一处特殊**：二者都不是"实现偏离文档"，而是**文档没有规定、但缺少它会让一个已定义的契约悬空**——`50001~50005` 五个码写在 §8.1 里却没有任何代码路径能产出（D-25），试跑端点不存在则模板质量无法在 T05 之前被单独观测（D-24）。按"文档走在代码前面"的纪律，这类缺口也一并登记。**D-26/D-27 都是 T05 端到端验收抓出来的，且都不是编译期可见的错误**：D-26 是设计层的时间尺度混淆（不抛异常、只是数字悄悄变，且只在 N≥2 单元时出现），D-27 是注释与实现脱节（异常照抛、类型对得上，症状只有"报告变成错误码"）。两者的共同教训是**验收必须真的跑起来**——单测绿不代表契约在，端到端第一次跑就各抓到一个。**T06 追加 6 条（D-28~D-33）**：抽取端点临时契约闭合（D-28）、SSE `?token=` 鉴权等价性（D-29）、异步化后 `kept` 持久化（D-30）、`gen_task_item` 增列（D-31）、同步 e2e 脚本契约变更（D-32）、**`Clock` 未注入 / §6 T06 ⑧⑨⑩ 未闭合的开放项（D-33）**。**T06 验收追加 3 条（D-34~D-36）**：建任务子项插入的 InnoDB 死锁（D-34，**已修复+已压测验证**，修复前 30 次建任务 2 次失败）、SSE 错误响应在浏览器式 `Accept` 下退化为 500 空 body（D-35，**已于 2026-11-08 修复**，改为 `200` + `event: error` 帧，真容器 curl 验四分支）、`INSERT INTO test_point` 并发死锁（D-36，**观测项，未专门处理**）。**D-37（契约变更，已实施）**：SSE 鉴权/归属/找不到失败的响应从「HTTP 4xx + JSON」改为「HTTP 200 + `event: error`」，**取代 D-29 的「无 token 必须 401」**（D-29 编号保留、结论作废）。D-33 仍**未闭合**；D-35 已闭合、D-37 为新契约。其中 **D-33 曾以「开放项」登记时就不成立**，按 §11.3 第 1 条例外留档，修好后追加「已于 X 修复」并保留编号。**T07-1 追加 5 条（D-38~D-42）**：包名 `case` → `testcase`（D-38，**被动变更**：`case` 是 Java 保留字，编译期即报「需要<标识符>」）、`confidence` 语义定为「**解析保真度**」而非「模型自评置信度」（D-39，schema 里没有该字段、模型结构上写不出来）、`steps` 的**有意有损映射**（D-40，`data` 恒空串）、新增 `E_LLM_EMPTY(50006)` 且**线上不可达**（D-41，空数组先被 `50005` 拦下）、任务级 `error_code` 恒 `E_INTERNAL`（D-42，**已于 2026-11-17 改为取首个失败 item 的码**）。**D-38~D-41 是"已定版的决策"不是缺陷**，只有 D-42 进 Known Issues。**T07 收尾复核再追加 3 条（D-43~D-45）**：`SseEmitterRegistry#heartbeat()` 是 `@Scheduled(20s)` 常驻任务**不是零调用点**（D-43，**一次判据错误的留痕**——"grep 不到显式调用"不等于"不执行"；§⑦ 收不到心跳的真正原因是终态流毫秒级关闭，不是方法不执行）、**item 级** `error_code` 在异常路径丢失 `LlmException` 的码（D-44，**已修复并经验证**：`t07degrade.py` D 段 FAIL→PASS，`attempts` 仍 3）、`isRetryable()` 未被用于短路重试（D-45，**已于 2026-11-17 接上短路，仅覆盖 `CASE_GENERATE`，见 D-65**）。**D-42（任务级聚合）与 D-44（item 级透传）是两条，别混成一条**。**T07-2 验收再追加 1 条（D-46）**：few-shot 活性探针的**判别力不足**（`t07degrade.py` E 段，增量 36 token < 阈值 116 → 判 INCONCLUSIVE）——**这是验收资产缺陷、不是产品缺陷**，但意味着"few-shot 是否接线"这条能力**至今未被验收**，`SUMMARY` 的 `fail=0` 不得被读成"E 段也过了"。**D-44 已于 2026-11-08 经独立复跑验证转 PASS**（`attempts` 仍为 3，证明未动重试次数）。**T08 收口再追加 5 条（D-47~D-51，全部是"文档与代码的契约形状漂移"）**：`done` 帧实际推完整 snapshot 无 `summary`（D-47）、`error` 帧**两种形状**（D-48）、建任务入参多必填 `scene` 且无 `templateCode`（D-49）、用例四行 CRUD 的筛选维度/HTTP 方法/字段名全对不上（D-50）、任务详情 VO 无 tokens/cost（D-51）。这 5 条的共同特征是 **`tsc` 不报错、现有测试也不红，表象在网络层、根因在契约层**——照文档写会得到"一直转圈"或"显示 0 条"，排查方向会跑偏。**T09/T11 追加 3 条（D-52~D-54）**：`#36 junit.zip` 增可选 `statuses` 以与 xlsx 口径同源（D-52）、`ChartCard.tsx` 不 import recharts（D-53，把图表库挡在壳外、保住 `charts` 懒加载边界）、`Home.tsx` 追加过渡期导航三入口（D-54，`7f9591b` +6 行）；另 **1 条历史修复范围（D-55）**——列表默认排序方向共 **5 处**：`GenTaskService` / `CaseService` 已修（`5f73481` 改为 `isAsc = !desc` 并补 10 例回归），`DocService#applySort` / `TestPointService#applySort` / `DocService#operations`（`seq_no` 自然顺序，需显式区分三态）**已于 2026-11-17 全部修完**；原「仍留作技术债」的理由（「改动会翻转黑盒脚本的列表顺序断言」）经 grep 核实是**推测**——脚本对 `/api/docs`、`/api/testpoints` 只有 POST，`sort=` 零出现，零顺序依赖，已一并订正。D-53 / D-54 的共同点是**设计写的是「零改动 / 壳组件不引图表库」，实现做了更合理的事**——不改设计意图，只把实际形状记下来。**T12 追加 1 条（D-56）**：解析状态的归属定为「与任务/用例/执行结果三域**并列**而非并入」（D-56），配套把 `StatusChip` 的未知码从静默降级改为显式告警、把 `DocDetail` 里那份靠注释「手工同步」的本地拷贝表删掉。这条的教训不在代码而在**计数**：消费方数成 2 个（实际 3 个）+ 禁改范围写死，两个错误叠加必然漏掉一个页面。**T12-3 追加 1 条（D-57）**：公共组件清单里的 `DataTable` / `ConfirmDialog` / `JsonViewer` **刻意不建**——「抽通用组件的前提是多处同形，不是多处都有」，8 个页面各自手写表格但列定义与交互完全不同；同期补的 `ErrorBoundary` 属另一类（正确性缺口，渲染期抛错会白屏），所以补。口径定为「按 6 条验收判完成度，不按文件清单数文件」。**T12-3 追加 1 条（D-58）**：`POST /api/testpoints/extract` 在 D-26 已改异步，前端类型与渲染却仍是 T05 同步结构，点「开始抽取」即 `undefined.map` 整页崩（D-58）——**这不是「实现偏离文档」，是「前端偏离后端」**，`tsc` 与 101 例测试都没拦住：`post<T>` 的泛型是断言不是契约，`vitest` 也没有一条用例真的点过那个按钮。教训：**契约变更必须同时改三处——后端返回、前端类型、前端渲染**，少改任何一处都会以「后端成功、前端白屏」的形式出现，而这种形态最容易被误判成「功能坏了」。**T10 追加 3 条（D-59~D-61）**，三条都不是「写错一行代码」：D-59 是**把一个不可见的错误换成可见的失败**——JUnit 类名里的序号若在导入时重算，映射率仍会显示 100%，却指向别的用例，所以改成导出那一刻把「行号 → 用例」固化进 `test_case.junit_ref`，代价是重新导出后旧 zip 导入会映射率归零（可见、可解释）；D-60 是**设计与用途脱节**——`execution_run` 在设计里只是统计对象，等到要做「重跑映射」才发现缺 `task_id`，而补列时又必须区分「V7 之前没这列」与「任务被删」两种 NULL 成因，否则文案会说出一句无法证明的话；D-61 是**在不可变文件里写了一条会过期的规则**——V2 的注释把 NPE / `ClassNotFoundException` 归进 ENV，实际规则表把它们分到 UNKNOWN / DEPENDENCY，而迁移已 apply、checksum 锁死，注释改不了，只能以代码里的规则表为准，并由此定下「迁移一旦 apply 就只读，规则写在代码里」这条规矩。三条的共同点：**缺陷都不在单行代码，而在「谁负责表达真相」没有定清楚**——行号、任务归属、归因规则各有一个本该唯一的地方，却被放在了会随使用而变化的位置上。**T10 再追加 2 条（D-62~D-63），两条都属于「测试全绿但仍然坏」这一类**：D-62 是全局序列化规则按 `Long` 一刀切，把「计数」也改成了字符串，于是 `PageResult.total` 与同一响应里的 `totalPages` 自相矛盾，前端共享类型声明 `number` 从第一天起就是假的，五个页面靠 JS 隐式转换撑着——**`tsc` 0 错、测试全绿、页面也能用**，只是没人做过能暴露它的运算；D-63 是「简单类名全局唯一」这条隐式约束被框架默默执行，两个各自合法的类撞了 MyBatis 别名，**编译通过、325 条单测全绿，服务起不来**。两条合起来给出的验收纪律是：**`tsc` 管类型、`mvn test` 管逻辑、起一次容器管装配、真打一次 HTTP 管契约，四者互不替代**；本轮 T10 的缺陷分别是这四层中的第二层以外的三层抓出来的。**技术债清理批追加 1 条（D-64）**：`sort` / `desc` 只在 4 个方法上生效，而 §4.2 的「分页入参」没有限定范围——照契约写排序 UI 会得到「点了没反应、接口 200、分页体完好」。**这条定性是文档缺口而非实现缺陷**：`ExecutionQueryService#results` 恒 `id ASC` 是有硬理由的（同一次 `insertBatch` 行的 `created_at` 完全相同，按时间排等于随机顺序、翻页会重复/漏行），`runs` 的固定降序与 `sections` 的 `seq_no` 升序同理——**理由都写在 javadoc 里，却不在接口契约里**，所以照 §4.2 写代码的人拿不到。处置是把范围写进 §4.2，实现一行未动。**与 D-55 同族**：都属「不抛异常、类型全对、接口 200」的静默错，D-55 错在方向、本条错在「根本没排」。**本轮把两条长期挂着的观测项收口了**：`D-45`（`isRetryable()` 接上短路）与 `D-42`（任务级码取首个失败 item）——两者的前提都被重新核算过，尤其 `D-45` 的"改它会打破两处断言"经 `grep` 证伪（实际 0 处），这才是它能被修的真正原因。**同批追加 1 条（D-65）**：`D-45` 修完后**只覆盖 `CASE_GENERATE` 一条链路**——`ItemOutcome` 没有 `retryable` 字段、`TestPointExtractService.safeExtract` 在 service 层就把 `LlmException` 转成了结果对象，所以抽点链路遇到 `retryable=false` 仍会重试满 3 次。**这不是"修漏了"，是修到边界为止**（透传要改 record 签名 + 两个 handler + 抽取链路失败语义），风险在于读文档的人会以为已全局生效，故显式登记；**已于 2026-11-18 修复**（`Boolean` 三态沿抽取链路透传，见 `D-65` 行）；**同批再登记 1 条（D-66）**：抽点链路把 `E_LLM_PARSE_EXHAUSTED` / `E_SCHEMA_INVALID` 等真实码统一压成 `E_LLM_UPSTREAM`，与 `D-42`（任务级）/ `D-44`（item 级）同族——码在传递中丢失。**已于 2026-12-08 按 A 方案修复**（内部载体透传，零契约变更；见 D-66 行）；下述"要同时动三处"是登记时的评估，其中"牵动 t06/t07 黑盒断言"已证伪——仓库已无这些脚本。原登记理由：修它要同时动 `TestPointExtractResult` 的 `error` 字段语义（牵 `D-28` 对外契约）、handler 的落码、以及 `t06`/`t07` 里按 `E_LLM_UPSTREAM` 写的断言。**T14 第一批追加 1 条（D-68）**：`application-prod.yml` 的「无 `DB_PASSWORD` 必须启动失败」**靠 yml 实现不了**——`application.yml` 里 `spring.config.import` 载入的 `.env` 会给占位符兜底，实测清掉环境变量后 prod 仍能启动；改为只认外部注入的 `ProdCredentialGuard`。这条与 D-33/D-46 同类：**验收在开发机上永远绿，只有在"缺东西"的环境里才红**。**T14 第二批追加 1 条（D-69）**：`04-interview-notes.md` 改名 `04-design-notes.md`——仓库对外公开，产物命名须与它的实际用途一致。**`#28 retry` 交付后追加 1 条（D-70）**：重投把 `attempts` 归零，首次通过率的 `attempts=1` 判据因此失真，改为加 `retry_round=0` 限定——**这是"新功能污染既有指标"，不是原有缺陷**，且它与 D-68 同族：差别在于 D-68 是"验收在开发机上永远绿"，D-70 是"指标在没人重投时永远正确" |
| 验收条目的隐性依赖是否显式登记 | ✅ §12 登记 **88 条**依赖（约束 16 / 口径 36 / 前置条件 36）。其中 **35 条属「前置条件」类**——依赖不成立时条目不会红、只会测到别的东西（如断言 `created_at` 测的是 JVM 时钟而非会话时区、并发测试迁到 H2 得到假绿灯）。这类条目是本章最需要留痕的部分，因为失败方式是"静默通过"而不是"失败" |

---

## 11. 实施偏差记录（附录）

> **用途**：设计与代码一旦分叉，三个月后没人分得清哪个是对的。本表是**唯一的仲裁记录**：凡"文档写 A、代码是 B"的情况，先查这里；表里没有的，一律以文档为准并视为 bug。
>
> 当前覆盖 **T01 工程骨架与基础设施**、**T02 通用基础设施与鉴权闭环**。后续每个任务验收时追加本节，不新建文件（保持"唯一真源"）。

### 11.1 偏差清单

| 编号 | 位置 | 设计原样 | 实施结果 | 原因 | 影响范围 |
|---|---|---|---|---|---|
| **D-01** | `V1__schema.sql` → `doc_source.deleted`<br/>同步 §3.1 ER、§3.2 | **无此字段** | `deleted TINYINT NOT NULL DEFAULT 0`，并配 `mybatis-plus.global-config.db-config.logic-delete-field: deleted` / `logic-delete-value: 1` / `logic-not-delete-value: 0` | §4.2 端点 #13 `DELETE /api/docs/{id}` 要求软删（文档被用例引用，硬删会破坏外键与历史可追溯），但 ER 图当时漏了这个字段——**设计缺口，非实施偏差** | 所有 `doc_source` 查询。`BaseMapper` 自动过滤；**手写 XML（指标聚合、文件名查重）必须自己加 `deleted = 0`**，否则已删文档的用例会被算进采纳率 |
| **D-02** | `V1__schema.sql` → `doc_source.storage_path`<br/>同步 §3.1 ER、§3.2 | **无此字段** | `storage_path VARCHAR(500) NOT NULL DEFAULT ''` | §5.1 流程图明确有"落盘"这一步，却没有承载落盘路径的字段——**设计缺口**。没有它，重解析只能让用户重传文件 | `DocService.reparse()` 从磁盘读原始文件，**不再依赖用户重传**；也让"删文档是否要删物理文件"变成一个可回答的问题（答：软删不删文件，清理靠独立脚本） |
| **D-03** | `V1__schema.sql` → `gen_task_item.degraded`<br/>同步 §3.1 ER、§3.2 | **无此字段** | `degraded TINYINT NOT NULL DEFAULT 0`（紧邻 `case_count`） | T07 验收③ 要求区分"模型正常产出"与"宽松解析降级产出"。原设计只在 `test_case.confidence=0.5` 里隐式表达，粒度太细且无法从 item 维度一眼看出 | 指标可拆出**降级率** = `sum(degraded)/count(*)`；item 列表能标红；没有它，"降级悄悄发生、采纳率悄悄下降"这条最难查的链路就断了 |
| **D-04** | `V1__schema.sql` → `llm_call_log.degraded`<br/>同步 §3.1 ER、§3.2 | **无此字段** | `degraded TINYINT NOT NULL DEFAULT 0` | 同 D-03。成本台账必须能区分**正常调用成本**与**失败/降级调用成本**——降级调用是"花了钱但质量打折"的那部分，混在一起会让单用例成本看起来变好而实际变差 | 成本看板可给出"有效成本"（只算非降级）与"总成本"两个数字；也是排查"模型是不是一直返回坏 JSON"的第一入口 |
| **D-05** | `V1__schema.sql` → `prompt_template.model_hint`<br/>同步 §3.1 ER、§3.2 | **无此字段**，§8.6 的 front-matter 却定义了 `model_hint` | `model_hint VARCHAR(64) NOT NULL DEFAULT ''` | front-matter 有、表里没有 → 模板 seed 时该字段会被**静默丢弃**。设计与 DDL 不一致，属**设计缺口** | 仅作"推荐模型"展示与提示，**不参与路由决策**（路由仍由任务参数或配置决定）。这是刻意收紧：否则改模板会意外改掉成本模型 |
| **D-06** | `frontend/package.json`<br/>同步 §7.2 | `eslint-plugin-react-hooks@^4.6` | `eslint-plugin-react-hooks@^5.0.0` | **不是实施偏差，是设计阶段写错的版本号。** 4.x 的 peer 范围是 `eslint: ^3 ‖ ^4 ‖ ^5 ‖ ^6 ‖ ^7 ‖ ^8`，**不含 9**；本项目 `eslint` 锁 `^9.11`，两者共存会 `npm install` 直接 ERESOLVE 失败；5.x 才把 peer 扩到 `^9` | 纯构建期。无运行时影响，但**决定了 `npm install` 能否成功**——版本写错会让新同学卡在第一步，且报错信息（ERESOLVE）指向的是 eslint 而非本插件，极难定位 |
| **D-07** | `backend/pom.xml` → `spring-boot-maven-plugin`<br/>（§2 / §7.1 均未涉及，属新增配置） | **无 `jvmArguments` 配置** | 加 `<jvmArguments>-Dserver.port=${app.port}</jvmArguments>`，`app.port` 默认 `8080`，可 `mvn spring-boot:run -Dapp.port=9090` 覆盖 | 本机沙箱注入了 `SERVER__PORT=59173`。Spring 宽松绑定会把它归一化成 `server.port`，而**环境变量优先级高于 `application.yml`**，导致应用抢 59173 启动、vite proxy 打 8080 全部 404。系统属性优先级高于环境变量，故在 `spring-boot:run` 时用 `-D` 锁定 | **仅影响 `mvn spring-boot:run`。** `java -jar` 不带这个参数，仍会被 `SERVER__PORT` 劫持——该环境下须 `java -Dserver.port=8080 -jar backend/target/ai-testcase-platform.jar`；正常部署机无此变量，不受影响。已写进 pom 注释与 README |
| **D-08** | `V1__schema.sql` / `V2__dict_and_config.sql` 的布尔型列 | 草稿口径写作 `TINYINT(1)` | 全库 **8 个**布尔列统一写作 `TINYINT`，`TINYINT(1)` 出现 **0 次**：`enabled` ×4（`app_user` / `model_price` / `reject_reason` / `failure_category`）、`deleted` ×1、`is_active` ×1、`degraded` ×2 | MySQL 8.0.17 起**显示宽度对整数类型已废弃**，8.0.19+ 写 `TINYINT(1)` 会告警并被改写；`(1)` 与 `(4)` 存储完全相同 | 无功能影响。§3.1 ER 用 `tinyint` 表述，与实际 DDL 一致。**唯一注意点**：MySQL Connector/J 仍会把 `TINYINT(1)` 优先映射为 `Boolean`，而 `TINYINT` 映射为 `Byte`/`Integer`——本项目实体统一用 `Integer`（0/1）而非 `Boolean`，避免"有人好心把 DDL 改成 `TINYINT(1)`、导致 DAO 反序列化炸掉" |
| **D-09** | `backend/src/main/resources/application-prod.yml`<br/>同步 §2.2 | §2.2 目录树列出该文件（"真实 provider，密钥走环境变量"） | **T01 未创建，文件不存在**。由 **T14** 承接交付；§2.2 已标注「T14 交付：生产 profile，密钥全部走环境变量，禁止任何默认值兜底」 | T01 阶段创建它没有意义：T02 才引入鉴权配置、T04 才引入 provider 配置，此时写 prod profile 只能是空壳；而空壳文件最危险——它会让人误以为"生产配置已就绪" | 不影响本机与 dev 启动（`spring.profiles.active` 默认 `dev`）。**风险点**：若 T14 漏交付，生产环境会静默使用 dev 的默认值。缓解：T14 验收必须包含"`--spring.profiles.active=prod` 且不提供 `DB_PASSWORD` 时启动失败" |
| **D-10** | `LlmCallLog` 实体归属<br/>同步 §2.2、§6 的 T04 / T07 / T11 | 实体 `metrics/domain/LlmCallLog.java` + `metrics/mapper/LlmCallLogMapper.java` 由 **T11** 创建；记账写在 T07 验收里 | 实体与 mapper 移至 **`aicore/log/`**、由 **T04** 交付；新增 `aicore/provider/LoggingLlmProvider`（**装饰器**包住真实 provider，成功与异常**都**写一条台账）。T07 验收⑤ 改为"验证装饰器被真实触发"，T11 只读聚合 | **职责倒挂 + 成环**。① 倒挂：台账是 AI 调用的副产物，`aicore` 若不负责记账就无法独立观测，成本也要等到 T11 才能验证；② 成环：T07 验收要求写台账，但 mapper 在 T11，而 T11 依赖 T07 → 给 T07 加 `→T11` 即环。装饰器还顺带统一了 mock 与真实 provider 的记账口径，避免两处各写一遍 | T11 的 `CostService` 改为读 `aicore/log/LlmCallLogMapper`（跨包只读，不反向依赖）；`llm_call_log` 表结构不变。**注意**：`aicore` 因此多了对 `llm_call_log` 表的依赖，但这仍是"基础设施"而非"业务模块"，不违反 §1.3 的单向依赖约束 |
| **D-11** | §8.8「键名↔占位符对照表」<br/>（文档自身写错，代码为准） | 表中写 `AI_MODEL` → `${AI_MODEL:}`（缺省空串）；且**整表漏了 `SERVER_PORT` 这一行** | 按实际 `application.yml` 更正：`AI_MODEL` → `${AI_MODEL:mock-model}`；补 `SERVER_PORT` → `${SERVER_PORT:8080}` 一行，并附端口劫持的坑 | ① `V2__dict_and_config.sql` 的 `model_price` 种子里 mock 的 `model` 就是 **`mock-model`**（单价 0/0）。缺省空串会让 `llm_call_log.model = ''` 与 `model_price.model` 关联不上，成本恒为 0 且**分不清是"算对了"还是"没算"**；② 漏 `SERVER_PORT` 是 §11.1 D-07 那个端口劫持的直接诱因，最该写进共享知识的一条反而没写 | 仅文档。§8.8 对照表现在 **17 行覆盖 22 个真实占位符键**（`AI_TEMPERATURE_*` 三键合并为一行、`DB_*` 四键合并为一行），与 `application.yml` 逐个核对一致（自查命令与期望输出见本表下方 §11.1 备注） |
| **D-12** | `application.yml` → JDBC URL<br/>同步 §3.2.1、§8.2 | §3.2.1 只写「JDBC URL 加 `serverTimezone=UTC`」，并断言这样就够了 | **不够。** 实配为 `serverTimezone=UTC&**connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true**`，并**配套**两件事：Jackson `spring.jackson.time-zone: UTC`、SQL 里一律 `UTC_TIMESTAMP(3)` 而非 `NOW(3)`。三者缺一，时区就会歪 | **`serverTimezone` 只是"告诉驱动怎么解读"，不是"命令服务端用哪个时区"。** MySQL 8 的 `serverTimezone` 已被 `connectionTimeZone` 取代（前者只是别名），且默认不改变会话时区——会话仍跟随 `@@global.time_zone`（本机实测为 `SYSTEM`，即东八区）。于是 `NOW(3)` 落库的是本地时间、`created_at DEFAULT CURRENT_TIMESTAMP` 也是本地时间，而 Java 侧按 UTC 解读 → **同一行数据被平移 8 小时**。`forceConnectionTimeZoneToSession=true` 才真正 `SET time_zone='+00:00'`。实测：`NOW(3)=11:31` vs `UTC_TIMESTAMP(3)=03:31`，差整 8 小时 | **必须两处同时锁**：连接（本行，唯一真源）+ 序列化（Jackson）。验收口径：`SELECT created_at, UTC_TIMESTAMP(3)` 两值之差 < 2 秒；前端显示 `2024-01-01T03:31:00.000Z` 而非 `11:31`。**最容易漏也最容易搞反的是 `DEFAULT CURRENT_TIMESTAMP`** —— 它由**会话**时区求值，所以只要连接层 ① 修好，V1 现有的 **25 处 `DEFAULT CURRENT_TIMESTAMP(3)` 与 9 处 `ON UPDATE CURRENT_TIMESTAMP(3)` 全部自动是 UTC，一个字都不用改**。**绝对不要把它们换成 `DEFAULT (UTC_TIMESTAMP(3))` 做"双重保险"**：`ON UPDATE` 子句语法上只接受 `CURRENT_TIMESTAMP`（换成表达式直接 `ERROR 1064`），于是"只换 DEFAULT"成了唯一改得动的方案，而它必然造成"插入写 UTC / 更新写会话"的双轨 —— 比不改更糟。**9 处 `ON UPDATE` 列在方案 A 下是安全的，不要动它们。**（我最初在本栏写成"必须改成 `DEFAULT (UTC_TIMESTAMP(3))`"，是错的，已由 D-16 推翻并留档） |
| **D-13** | `backend/pom.xml` → `mybatis-plus-jsqlparser`<br/>同步 §7.1 | §7.1 依赖清单只有 `mybatis-plus-spring-boot3-starter` | 新增 **`com.baomidou:mybatis-plus-jsqlparser`**（版本由 MyBatis-Plus BOM 管理，不写死）。**IDE / `mvn dependency:analyze` 报「未使用」是误报，不许删** | MyBatis-Plus 3.5.9 起把 JSqlParser 拆成**可选依赖**（为了瘦身）。而分页插件 `PaginationInnerInterceptor` 在运行期要**靠它解析 SQL 才能改写 `LIMIT`**——编译期零引用，所以静态检查永远报「未使用」。删掉后的现象极具误导性：**编译通过、单测不涉及分页也全绿，一上分页接口就 `ClassNotFoundException: net.sf.jsqlparser...`** | 全部分页接口（§4.2 里所有 `?page=&size=` 的读接口）。验收：任一列表接口带 `page=2&size=10` 返回正确的第二页，且日志无 `NoClassDefFoundError` |
| **D-14** | `common/enums/` 包<br/>同步 §2.2、§6 的 T03 | §2.2 在 `doc/domain/` 下写了 `DocType.java`，T03 文件清单也要求新建它 | **删除该条目。** 枚举统一收敛到 **`com.aittest.common.enums`**（T02 已交付 **12 个**：`CodedEnum` 接口 + `DocType` `ParseStatus` `TestPointStatus` `CaseType` `RiskLevel` `CaseStatus` `CasePriority` `TaskScene` `TaskStatus` `ExecutionStatus` `TriageSource`）。T03 **直接复用** `common.enums.DocType`，不新建 | **同名不同义最贵。** 若 T03 在 `doc/domain` 再建一个 `DocType`，T05/T08 里同时 import 两个同名类只是时间问题；两者一旦字段不同（比如一个带 `ext()` 白名单、一个不带），`42002` 扩展名校验就会在不同链路上表现不一致，而这种 bug **编译期不报错、只在特定入口复现**。统一到 `common/enums` 还有个附加收益：`CodedEnum` 强制 `code()/label()/sortNo()` 三件套，堵死"有人用 `ordinal()` 存库"——枚举顺序一调整，历史数据立刻错乱 | `common/enums` 成为**全项目唯一枚举真源**，业务包内**禁止**再建同义枚举。附带同步：`testpoint` 不建 `TestPointCategory`（复用 `CaseType`）、不建 `TestPointStatus`；`generation` 不建 `GenTaskStatus`（复用 `TaskStatus` / `TaskScene`）；`case` 的 `CaseStatus`、`execution` 的 `ExecutionStatus` 同理。原文「枚举写在各自 domain 包」的设计约定**作废** |
| **D-15** | `system/` 包的职责<br/>同步 §2.2、§6 的 T02 / T08 / T10 | §2.2 的 `system/` 只有 `{HealthController, ConfigController, DictController}` 三个 controller；`RejectReason` 写在 `testcase/domain`，`FailureCategory` 写在 `execution/domain` | T02 实际交付 `system/` **10 个文件**：3 个 controller + `domain/{RejectReason,FailureCategory}` + `mapper/{RejectReasonMapper,FailureCategoryMapper}` + `service/{ConfigService,DictService}` + `dto/PublicConfigVO`。两个字典实体与 mapper 归 **`system`**，`case` / `execution` **只读引用，不再自建** | **字典是横切资源，不是某个业务模块的私产。** `reject_reason` 同时被 `case`（评审下拉）和 `metrics`（驳回原因归因）读，`failure_category` 同时被 `execution`（归因）和 `metrics`（失败分布）读——挂在任一业务包下都会让另一个包产生跨业务反向依赖，直接违反 §1.3 单向依赖约束。归到 `system`（基础设施层）后，业务模块与 `metrics` 都只是"读一张公共字典表"，依赖方向干净。`/api/dict/*` 与 `/api/config/public` 又必须在**鉴权白名单**内（否则登录页拿不到字典 → 拿不到字典就不能渲染 → 死锁），和字典归属同一处更便于集中维护白名单 | T08 / T10 的文件清单相应减项（不复建实体与 mapper）；§6 的 T02 文件清单补上这 4 个子包。**注意**：`LlmCallLog` 不在此列（见 D-10），它归 `aicore`，因为它是"AI 调用的副产物"而非"公共字典" |
| **D-16** | 时间列默认值的取舍<br/>同步 §3.2.1、§8.2<br/>（**修正 D-12 的一处错误结论**） | D-12「影响范围」原写：`DEFAULT CURRENT_TIMESTAMP(3)` **由服务端求值、连接层改了也管不到**，因此建表时必须写成 `DEFAULT (UTC_TIMESTAMP(3))` | **结论被实测推翻，定稿方案 A：全表保持 `DEFAULT CURRENT_TIMESTAMP(3)`，零 DDL 改动，靠 `forceConnectionTimeZoneToSession=true` 把会话钉在 `+00:00`。** 另在 T13 ⑤ 加护栏断言 `SELECT @@session.time_zone = '+00:00'`（在应用实际连接上、且覆盖连接池重建后的首插） | **① `CURRENT_TIMESTAMP` 取的是【会话】时区，不是"服务端求值、与会话无关"。** 我独立复现（MySQL 8.0.45，探针表两列对照）：会话 `SYSTEM`(+08) 时 `DEFAULT CURRENT_TIMESTAMP(3)` 给 `11:42:40.228`、`DEFAULT (UTC_TIMESTAMP(3))` 给 `03:42:40.228`、真实 UTC 为 `03:42:40.231`；`SET time_zone='+00:00'` 后两列同为 `03:42:40.231`。**它明确跟着 `SET time_zone` 走** —— 所以连接层锁住会话，DDL 默认值就自动是 UTC。② **改成表达式默认值反而更危险**：`DEFAULT (UTC_TIMESTAMP(3))` 不受会话影响，但 `ON UPDATE CURRENT_TIMESTAMP(3)` **仍受**会话影响，MySQL 8 对 `DEFAULT (UTC_TIMESTAMP(3)) ON UPDATE CURRENT_TIMESTAMP(3)` **静默接受**。实测同表两列（会话 SYSTEM）：插入后都为 `03:42:44.493`；UPDATE 后 `a`（纯表达式默认）保持 `03:42:44.493`、而 `b`（带 ON UPDATE）跳到 `11:42:44.497`、真实 UTC `03:42:44.501` —— **同一行两列差 8 小时**。③ `ON UPDATE` 子句**语法上只接受 `CURRENT_TIMESTAMP[(fsp)]`**，不接受括号表达式（实测 `ON UPDATE (UTC_TIMESTAMP(3))` 与 `ON UPDATE UTC_TIMESTAMP(3)` 均 `ERROR 1064`），所以 `updated_at` 在语言层面**没有**"会话无关"写法——这也是"只换 DEFAULT"成为唯一改得动方案的原因，而它必然双轨。④ 两个附加代价：表达式默认值属非确定性函数，`binlog_format=STATEMENT` 时被判 unsafe（本机 `ROW`，无事，但生产改 STATEMENT 会告警）；且需 MySQL ≥ 8.0.13，T14 若落到 5.7/旧 MariaDB，`mysqldump` 恢复直接失败 | **V1 实际规模（我逐列数过，供 T14 评估兼容性）**：`DEFAULT CURRENT_TIMESTAMP(3)` 共 **25 处** = `created_at` 15 + `updated_at` 9 + 业务字段 `gen_task.next_run_at` 1；`ON UPDATE CURRENT_TIMESTAMP(3)` 出现在 **9 张表**。这意味着"半量换"的高危面是 9 张表的 `updated_at`，而"全量换"要动 24 个约定列 + 1 个业务列，且必须同时删光 9 处 `ON UPDATE` 改由 `MetaObjectHandler` 承担 —— 得不偿失。**硬约束**：今后任何人不得以"双重保险"为由把默认值改成表达式形式；若真要走方案 B，必须一次性全量替换。**9 处 `ON UPDATE CURRENT_TIMESTAMP(3)` 的列在方案 A 下是安全的**（会话锁 UTC 时与 `DEFAULT` 同源、同时刻取值），不要"顺手"改成 `(UTC_TIMESTAMP(3))` —— 语法上改不动（`ERROR 1064`），而一旦有人因此只改了 `DEFAULT` 那一半，就变成双轨。**单轨 vs 双轨的完整论证与「`UTC_TIMESTAMP(3)` 到底能用在哪」的用法区分，见 §3.2.1.1**：方案 A 下会话漂了两处一起漂（可被 `TimezoneIT` 抓住），混用方案下永远只漂一半、且两半各自自洽、断言抓不住。**方案 A 还有一个未被覆盖的缺口——绕过连接池的人工写库**（CLI / Navicat / 运维脚本默认会话 `SYSTEM(+08)`，`UPDATE` 会把 `updated_at` 写成本地时间，而 T13 ⑤ 只测应用连接、测不出来）。规范与自检 SQL 见 §3.2.1.2，承接 **T14 运行手册的「手工修数据」章节**。<br/>→ 已回改 §3.2.1（新增 §3.2.1.1、§3.2.1.2）、§8.2 |
| **D-17** | `common/IdGen.java`<br/>新增 `config/IdGenSeederConfig.java`<br/>同步 §8.2 | §8.2 原写「日期 + 当日 6 位自增，**用 DB 唯一索引兜底冲突重试**」，代码注释写「调用方捕获唯一键冲突重试即可」 | **「撞库重试」不是分配机制，改成「播种 + 重试」**：① 计数器按 `前缀+日期` 隔离（原实现三个前缀共用 `currentDay`/`currentSeq` 两个字段，传 3 个文档后建任务会从 `T...000004` 起跳号）；② 新增 `SeqSeeder` 函数式接口 + `config/IdGenSeederConfig`，首次取号时用**裸 `JdbcTemplate`** 查该表当日 `MAX(序号)` 播种，**SQL 刻意不带 `deleted = 0`**；③ 撞键后 `nextAfterConflict` **重新播种**而非 `++`；④ `generateWithRetry(type, action)` 封装「取号→写库→撞键重播种」最多 3 次，耗尽抛 **40901**；⑤ 当日序号达 6 位上限也抛 40901（原实现无上限，`%06d` 到 7 位就破格式） | **实测复现**：旧实现重启后首次上传必撞 `uk_doc_source_doc_no`；软删行仍占号，而 MP 的 `BaseMapper` 会给查询自动注入 `deleted = 0`，用它播种必然偏小 → 热修等于没修（与 §3.2.2 `file_hash <> ''` 是同一类陷阱，故此处绕开 ORM）。**独立验收程序实跑 12 条断言全过**：前缀隔离 4 条、重启自愈 2 条、软删播种 2 条、多实例撞键重播种 4 条（真触发 `DuplicateKeyException`，日志 `WARN ... 第 1/3 次重试`，一次重试即收敛到 `库内最大值+1`）。**顺带修掉一处溢出**：原 `seed + 1 > SEQ_MAX` 在 `seed` 接近 `Integer.MAX_VALUE` 时溢出为负、判断恒不成立，会吐出负数序号；改为先比后加。**删掉 `seqPartOf` 死方法**（全仓无调用，且 Javadoc 称 `prefix.length() + DAY_LENGTH + 1`、实现写死 `1 + 8 + 1`，注释与代码自相矛盾）。**约束**：`generateWithRetry` 的 `action` 必须是独立事务边界——事务内抛 `DuplicateKeyException` 后 Spring 已标记 rollback-only，同事务重试必然继续失败，故调用点须在事务外或走 `REQUIRES_NEW` 代理方法 | **全项目三处单号生成**（`doc_no` / `task_no` / `run_no`）。① `generateWithRetry` 的调用点**必须**落在事务外或 `REQUIRES_NEW` 代理内 —— 这是正确性前提，不是建议；② 播种查询刻意绕开 ORM，意味着**新增任何带单号的表都要在 `IdGenSeederConfig` 里登记一个 `SeqSeeder`**，漏登记的症状是"重启后首次创建 500、日志 40901/1062"，**不是编译错误**；③ 多实例下的固有限制（不保证全局单调、首号必撞一次）另见 §9「已知局限」 |
| **D-18** | `backend/src/test/resources/application-test.yml`<br/>同步 §6 的 T13 ⑤⑥、T14 ⑨ | §6 T13 的测试策略默认「集成测试用 H2 内存库，CI 友好、不依赖外网与本机 MySQL」 | **分工而不是二选一**：H2 只承接**纯解析单测**与 `ApiSmokeIT`（mock provider 全链路，不碰时区与并发认领）；**时区、行锁、DB 错误码映射、`sql_mode` 四类一律真实 MySQL**（`@Tag("mysql")` + `@EnabledIf` 判环境变量，**跳过时必须打 WARN 说明原因**） | **实测 H2 2.3.232（`MODE=MySQL`）的四个缺口**：① `SELECT @@session.time_zone` → 语法错误 `[42001-232]`，时区断言根本写不出来；② `UTC_TIMESTAMP(3)` → 函数不存在 `[90022-232]`，与 `CURRENT_TIMESTAMP(3)` 的无从对照；③ `FOR UPDATE SKIP LOCKED` **能执行但语义不同**——H2 2.x 对该语法标注 `@Deprecated`，含义是"加锁失败就静默跳过、不阻塞"，MySQL 是"跳过已被其它事务锁住的行、继续返回其余行"。于是"8 线程不重复消费同一 item"的并发测试在 H2 上**只能测得'没有报错'，测不出'没有重复'**，结果永远绿——**假绿灯比报错更贵**，因为它会被写进验收结论；④ `1406`/`1062` 的错误码在 H2 上取值不同，`DataIntegrityViolationException → 40004/40902` 的映射在 H2 上验不出来（验的是 H2 的码，不是 MySQL 的） | `application-test.yml` 继续保留 H2 供快速单测；`TimezoneIT`（T13 ⑤）与并发认领测试（T06 ②）必须指向真实 MySQL，无 MySQL 时**跳过并 WARN**，不许静默 skip（静默 skip 会把"没跑过"读成"跑过了"）。**不引入 Testcontainers 的理由**：本机第一次拉 `mysql:8` 镜像几百 MB，而 T01 ① 已要求本地必装 MySQL 8，复用本地实例零成本；代价是 CI 上这两组用例会被跳过——已用 WARN + §12 的依赖登记显式承接这个缺口，而不是假装覆盖了。→ 已回改 T13 ⑥、T14 ⑨ |
| **D-19** | `application.yml` → `storage.dir`<br/>新增 `config/StorageProperties.java`<br/>同步 §8.8 ②、§2.2、§6 T03 | 设计只写到「落盘」这一步（§5.1 流程图有、`doc_source.storage_path` 有字段），**从未指定落盘根目录**；T03 初版实现落在 `java.io.tmpdir` | 新增 `config/StorageProperties`（`@ConfigurationProperties(prefix = "storage")`），`application.yml` 写 `storage.dir: ${STORAGE_DIR:uploads}`，`.env.example` 登记 `STORAGE_DIR=uploads`；实际按 `uploads/docs/yyyyMMdd/uuid.ext` 分层 | **`java.io.tmpdir` 会被系统清理**：Linux 的 `systemd-tmpfiles` 默认清理 `/tmp` 下长期未访问的文件，Windows 亦有清理策略。而 `doc_source.storage_path` 的语义是「原始文件可回溯、重解析不必让用户重传」（见 D-02）——放在 tmp 下演示没问题，但**只要机器重启或清理任务跑过一次，重解析就永久失败**，且现象是「文件不存在」，会被当成代码 bug 查很久。改成可配置持久目录 + 绝对路径归一化后，这个失败模式整个消失 | 重解析链路（`DocService.reparse()`）依赖它；T14 的 `reset-db.sh` 需明确「清库不清文件」还是两者都清。**`STORAGE_DIR` 是相对路径**（解析基准＝后端进程工作目录），踩坑说明见 §8.8「相对路径配置项的坑」 |
| **D-20** | `.gitignore` → 运行时产物目录<br/>同步 §8.8 ③④ | 设计**未规定**「写盘类配置项」与 `.gitignore` 的联动 | 运行时区原有 `data/` `uploads/` `logs/`，**缺 `exports/`**（`EXPORT_TEMP_DIR` 的默认值）。本批补上 `exports/` 与两行注释，并在 §8.8 ③ 增第 ④ 步：**写盘类配置项（`*_DIR`）必须在同一个 commit 里把产物目录加进 `.gitignore`** | 缺 `exports/` 时导出功能**完全正常**——失败只发生在「有人执行 `git add .`」那一刻，而那次提交的信息通常与导出无关，review 时根本看不出 zip 是被谁带进来的；一旦入库，此后每次导出都产生 diff。**这是典型的「零测试可发现」缺陷**，只能靠规则 + 判据（跑完上传与导出后 `git status --short` 只应显示源码改动）来兜 | 已实测 `git check-ignore -v backend/exports/x.zip` → `.gitignore:39:exports/`。**顺带查出同类缺口**：`.env.example` 有 `STORAGE_DIR` 但**没有 `EXPORT_TEMP_DIR`**（§8.8 ③ 第 ① 步漏一半），已转 T09。→ 已回改 §8.8 ③（三步→四步）与硬约束 |
| **D-21** | `config/StorageProperties.java` → `dir` 的空值兜底<br/>同步 §8.8 ① 第③条、§12 | §8.8 ① 原先只有两条要求（路径归一化 + 打印实际绝对路径），**未要求「配置值为空串时回落默认值」** | **文档已要求、实现未落实（开放项，未闭合）**：`StorageProperties` 只有 `private String dir = "uploads";` + Lombok `@Setter`，无 `isBlank()` 回落。`STORAGE_DIR=`（有键无值）时 Spring 绑出**空串** → `dir=""` → `Path.of("").toAbsolutePath().normalize()` = **工作目录本身**，文件落到 `backend/docs/…`。修法（待批）：`setDir` 里 `isBlank() ? "uploads" : dir.trim()` | **端到端实测（T03 `1a44cd8` 之后）**：`STORAGE_DIR= java -jar …` 上传 `demo.md` → `code=0`、`PARSED`、入库正常，日志 `[DOC-STORAGE] 原始文件目录已就绪 dir=…\backend\docs\20261107`（期望 `…\backend\uploads\docs\20261107`）。**上传/解析/列表全绿，只有重解析会 404**，而现场信息是「文件不存在」，会被当成代码 bug 查。另：纯空白串抛 `InvalidPathException`——它**不是** `IOException` 子类，落到兜底就是 `50000` | **已于 T03 收尾补丁修复**（`fix(T03)` 提交，`StorageProperties.setDir` 加 `isBlank()` 回落 + `trim()`）。按 §11.3 第 5 条编号保留、不回收。**保留独立编号不并入 D-19 的理由**：D-19 讲"持久性"（tmpdir 会被系统清理），D-21 讲"空值"（空串静默变工作目录），**失效模式不同**；合并后"以后新增第 N 个 `*_DIR` 要防什么"又会退回成一个形容词。**验证**：`grep -c isBlank backend/src/main/java/com/aittest/config/StorageProperties.java` = **1**；`STORAGE_DIR=` 与 `STORAGE_DIR='   '` 两种启动下首次落盘日志均为 `…/uploads`，`InvalidPathException` 计数 0 |
| **D-22** | `doc_source.storage_path` 的取值语义<br/>`DocService.store/resolveStoredPath`<br/>同步 §3.2、§9 | 只说"记录落盘相对路径"，而 T03 实现写入的是**绝对路径**（`D:\code\…\backend\uploads\docs\…`），DDL 注释也写"落盘相对路径"——**三处各说一套** | **改为一律存相对 `storage.dir` 根的路径**（`docs/yyyyMMdd/<uuid>.md`），读取时 `baseDir().resolve(p).normalize()` 拼回；对早期绝对路径行用 `Path.isAbsolute()` 双模式兼容。**不写存量数据迁移**：现存行是验收测试数据（21 行，随后清空），为它们写一次性迁移不划算；真正需要相对路径的是 T14 的 `V100__demo_data.sql`，它第一天就会是相对路径 | **判据是"一个事实只能有一个真源"**：`storage.dir` 是可配置的根，而绝对路径把"根在当前机器上的取值"烧进每一行，于是同一件事（文件在哪）有两个真源——配置改了只影响新写入，历史行永远绑死旧根。**决定性理由是跨机器可用性**：绝对路径带 `D:\code\Project\…`，换机器后全部失效，README 承诺的"新机器三步跑通"直接不成立。这才是现在改的原因，不是注释与实现不一致这种表面问题 | **实测（本机）**：新行 `storage_path=docs/20261107/<32hex>.md` 且文件真实落在 `backend/uploads/docs/20261107/`；手工把一行改回绝对路径后 `reparse` 仍 `code=0`（双模式生效）。**注意迁移脚本若将来要做**：`doc_source` 有 `ON UPDATE CURRENT_TIMESTAMP(3)`，`UPDATE` 会把 `updated_at` 抹成执行时刻，必须写 `updated_at = updated_at` 抑制——否则历史审计被静默改写且**没有任何测试会红**（与 §3.2.1.2 是同一个坑的自动化版本） |
| **D-23** | `DocService` 复用分支 + 脏路径降级<br/>`healStorageIfMissing` / `isStoredFileReadable` | 查重命中 `PARSED` 时直接秒回、**不再落盘**；`readStoredFile` 只 `catch IOException` | **① 补自愈**：命中 `PARSED` 时先判 `Files.isReadable`，不可读就用本次上传的字节重新落盘并 `UPDATE storage_path`（`updated_at = updated_at` 抑制触发）。**② 补脏值降级**：`storage_path` 是脏值时 `Path.of` 抛 `InvalidPathException`，它**不继承 `IOException`**，会一路冒到兜底 → 英文的 `50000`；统一归为"不可读"，按文件丢失返 `42001` + 中文文案 | **① 的理由**："行在、字节丢"原本是**永久不可自愈**的状态——用户把同一文件再传一次只会拿到 `reused:true`，路径仍指向空文件，只有主动点重解析才发现丢了。而 `storage_path` 的存在理由正是"原始文件可回溯"；回溯能力被外部因素破坏却没有恢复路径，等于这句话不成立。**② 的理由**：`InvalidPathException` 与"文件丢了"是同一件用户可处置的事，却给了个无法处置的错误码，且 `50000` 的信噪比被稀释 | **实测**：删掉落盘文件后重传 → `reused=true`、`docId` 不变、`storage_path` 更新为新文件名、新文件真实落盘；把 `storage_path` 改成 `D:broken<path>` 后 `reparse` 返回 `42001`、文案"原始文件已丢失，请重新上传该文件后再解析"，无英文异常字样 |
| **D-24** | `aicore/prompt/PromptTemplateController` + `POST /{id}/preview`<br/>新增 `prompt/dto/PromptPreview{Req,VO}`<br/>同步 §4.2 端点表、§2.2 | §4.2 的 T04 清单只有「模板 CRUD + 版本激活」，**没有"试跑"端点**；§6 的 T04 验收也只有「模板能 seed、能渲染」，把"这条提示词到底会调出什么"留给了 T05 才知道 | **新增 `POST /api/prompt-templates/{id}/preview`**：入参 `{variables, attemptNo, validateSchema}`，返回 `{provider, model, content, promptTokens, completionTokens, latencyMs, repaired, truncated, schemaValid, schemaError, parsedCount}`。**不落库、不改任何业务表**，只产生一条 `llm_call_log`（与正式调用同一条记账路径） | **没有试跑端点，模板质量就只能靠"生成结果不好用"来反推**，那时已经分不清是提示词写得差、还是模型不行、还是结构化解析把字段吃了。试跑把这三件事拆开：`schemaValid=false` 是模板/schema 的问题，`repaired=true` 是"模型没按只输出 JSON 的约束来"，`truncated=true` 是 `max_tokens` 或"一次要太多条"。**这三类退化都能让正式链路绿着跑完**，只有采纳率悄悄下滑，事后无法归因。另：`validateSchema=false` 时只返回原始输出与修复元信息，用于"我就想看模型原话"的场景 | 见本行「原因」栏；影响范围已由 T04 / T05 验收条目覆盖 |
| **D-25** | `aicore/LlmExceptionHandler`（新增 `@RestControllerAdvice`）<br/>同步 §8.1、`LlmException` 类注释 | §8.1 定义了 `50001 E_LLM_UPSTREAM` ~ `50005 E_SCHEMA_INVALID` 五个码，但 **没有任何处理器接住 `LlmException`**——它继承 `RuntimeException` 而非 `BizException`，一路冒到 `GlobalExceptionHandler` 的兜底分支 | **新增 `LlmExceptionHandler`**（放在 `aicore` 而不是 `common`，避免 `common → aicore → common` 包级循环），把 `LlmException.getErrorCode()` 原样映射成响应，并在 `data.retryable` 回传重试判定。**判断依据在于"账本与用户看到的两套码对不上"**：记账装饰器直接读异常对象，`error_code` 记的是 `E_LLM_UPSTREAM`；而用户拿到的是 `50000 系统内部错误`。于是**任何只看台账的监控都正常，只有用户在被误导**——真实原因可能是"没配 Key"，而文案让他以为服务器挂了。同时纠正 `LlmException` 类注释里"业务层必须自己转 `BizException`"的旧说法：四个调用点 × 成功/失败 = 8 条分支，逐个手写必有一条漏，与 D-10 同构 | **实测**：`AI_PROVIDER=openai-compatible` + 空 `AI_API_KEY` → `code=50001`、`data.retryable=false`、文案"未配置 AI_API_KEY…"、台账 1 行 `FAILED/E_LLM_UPSTREAM`、`latency_ms<1000`（未发起网络请求）。修复前同一条请求返回 `50000` | 见本行「原因」栏；影响范围已由 T04 / T05 验收条目覆盖 |
| **D-26** | `testpoint/service/{TestPointService,TestPointExtractService}.java`<br/>`mergeExtraction` + `supersedeMissing` 两阶段拆分<br/>同步 §2.2、§6 的 T05 | §6 的 T05 验收④ 只说"老点置 SUPERSEDED"，**没规定这个动作的时间尺度**；初版把"去重合并"与"取代消失的点"写在同一个 `applyExtraction` 里，按**单元**调用 | **拆成两个方法、两个时间尺度**：`mergeExtraction` 按**单元**做去重/插入/复活（`ACTIVE` 一字不动、`DISABLED` 一字不动、`SUPERSEDED` 复活）；`supersedeMissing(docId, keptHashes)` 在**全部单元完成后恰好调用一次**，只把本轮没再产出的 `ACTIVE` 置 `SUPERSEDED`。**另外两条同源的补丁**：① `mergeExtraction` 返回 `MergeOutcome(keptHashes, inserted)` 而不是只返回计数——报告的 `insertedCount` 与取代判定的 `kept` 来自同一次落库，拆开返回就等于让调用方重新猜一遍；② **抽取失败的单元，它已有的点必须算进 `kept`**（`keptHashesOfUnit`）——取代的语义是"原文里已经没有这个点了"，而一次模型超时给不出这个确认 | **根因是两个动作的时间尺度不同**：去重跟着单元走，取代跟着"一整轮抽取"走。写在一起时，文档有 N 个单元则第 1 个单元处理完就把后面 N-1 个单元的产出标成 `SUPERSEDED`，第 2 个单元再把它们救回来并反手标掉第 1 个的——互相踩，**最终 ACTIVE 数随机**（实测第二轮抽取 `insertedCount=0` 而 ACTIVE 从 4 掉到 3）。这类 bug 的可怕之处在于**不抛异常、不报错，只是数字悄悄变**，且只在 N≥2 时出现。② 的理由同构：漏掉它则一次上游抖动就把该单元的测试点整批静默废掉，与"提前取代"是同一类事故；而"任一单元失败就整篇跳过取代"被否决，因为一个永久抽挂的接口会让整篇文档永远无法清理 | **实测（端到端 36 条全绿）**：3 单元文档第二轮抽取 `insertedCount=0`、总量不变、ACTIVE 不掉；造一个幽灵点后下一轮被置 `SUPERSEDED` 且**行仍在**（`COUNT(*)=1`）；人工修订的 `description`/`risk_level` 在重抽后原样保住（它们不进哈希）。**单测锁 2 条**（`TestPointServiceTest`）：`mergeNeverSupersedesAcrossUnits`（后面的单元不得标掉前面单元的产出）、`supersedesOnceAfterAllUnits`（取代只在全部单元完成后统一判定）。**临时契约**：T05 阶段 `POST /api/testpoints/extract` **同步返回 `TestPointExtractReport`**，不是 §4.2 写的 `{taskId}`——异步引擎要等 T06，先同步跑通语义再换传输层。**T06 改造点已明确**：`extractDocument` 的循环体就是天然的进度上报点，换成"认领 item → 逐单元执行 → 每单元推一次 progress"即可，去重与取代的两阶段语义**不需要动** |
| **D-27** | `testpoint/service/TestPointExtractService.safeExtract`（新增）<br/>新增 `TestPointExtractServiceTest`<br/>同步 §6 的 T05 验收⑤ | 类注释白纸黑字写着"**失败不抛异常、返回 `failed(...)`**（验收 ⑤）"，但代码里的 `catch LlmException` **不存在**——`doExtract` 抛出的异常一路冒到 `LlmExceptionHandler` | **补回失败隔离边界 `safeExtract`**：把预期内的失败（上游抖动、输出修不好、schema 不合规）收进 `TestPointExtractResult.failed(sourceRef, 中文原因)`，`extractDocument` 继续处理下一个单元；真正的程序错误（NPE 之类）照旧抛出，不吞。同时新增 `TestPointExtractServiceTest` 3 条**专门锁这个契约** | **"契约写在注释里、实现在代码里"的典型漏洞**：验收⑤ 有端到端覆盖，但端到端要起服务连库、跑一次几十秒，回归时最容易被跳过；而丢失它的那次编辑**没有任何编译错误**（异常照抛、类型对得上），只有"整篇文档的抽取报告变成一个错误码"这一个症状。实测症状：模型返回一次坏 JSON → 响应体只有 `{"retryable": true}`，**前面已落库的单元白干，用户只看到"请重试"，看不出是哪个接口抽挂了**；而 `llm_call_log` 里 3 次调用都在，**只看台账的检查不会红**（与 D-25 是同一种"两套观测对不上"）。**这正是单元测试该干的事**：跑得快、跑得勤、专盯注释里写死的那句约定。3 条断言分别是「返回 `failed` 而不抛」「一个单元抽挂兄弟单元照常出结果且顺序不变」「抽挂单元的原有点躲过取代」 | 见本行「原因」栏；影响范围已由 T04 / T05 验收条目覆盖 |
| **D-28** | `testpoint/controller/TestPointController.java` → `POST /api/testpoints/extract`<br/>同步 §4.2、§6 的 T05 验收⑦ / T06 验收① | T05 阶段该端点**同步返回 `TestPointExtractReport`**，§11.1 D-26 已把它登记为"引擎还没有时的临时契约"，与 §6 验收⑦「立即返回 taskId + SSE 进度」冲突 | **临时契约已闭合**：端点改为立即返回 `{taskId, taskNo}`，由 `TestPointExtractService#unitRefsOf(docId)` 建 `TESTPOINT_EXTRACT` 任务；抽取语义（单元级去重 / 文档级取代 / 失败隔离）仍全部由 T05 的 `TestPointExtractService` 与 `TestPointService` 保证，`TestPointExtractHandler` 不重写其中任何一环 | 不闭合就会留两个入口：一个同步、一个异步，各自的 `kept` 边界与失败隔离规则必然漂移；而 §6 验收⑦ 会一直挂着一个"等 T06"的空承诺。**抽取仍然是同一轮语义，只是从"请求内跑完"变成"任务内跑完"** | §4.2 端点表、§6 T05 ⑦ / T06 ①、`t05e2e.py` 的同步断言（见 D-32） |
| **D-29** | `config/WebMvcConfig.java` → `AUTH_WHITELIST` 新增 `/api/tasks/*/stream`<br/>`GenTaskController#stream` 自验 token<br/>同步 §4.3 | 设计只写"鉴权由 `AuthInterceptor` 统一拦"，未规定 SSE 端点怎么带 token | **鉴权换位置、不减量**：浏览器原生 `EventSource` 无法自定义请求头，token 只能放查询串 `?token=`，故该路径进白名单，改由 controller 调 `TokenService.verify(token)` 并 `require(taskId)` 校验任务存在；缺 token 抛 `40101` | 若把该路径从白名单摘掉，浏览器"连上就 401"，而控制台只报一个不带上下文的 `EventSource error`，排查方向会先怀疑 SSE 实现；**反过来若整条 `/api/tasks/**` 加白名单**，创建与取消端点就一起失去鉴权。等价性的判据是"校验仍发生且仍用同一个 `TokenService`"，不是"走同一个拦截器" | §4.3 SSE 端点详述、T06 ③、`WebMvcConfig.AUTH_WHITELIST`。**（已于 2026-11-08 被 D-37 取代：`无 token 必须 401` 改为 `200 + event: error` 帧；本条编号保留、结论作废）** |
| **D-30** | `gen_task_item.kept_hashes`（V5）<br/>`TestPointExtractHandler#execute` / `#onTaskFinalize`<br/>`TestPointService#keptHashesOfUnitRef`<br/>同步 §6 T06、§11.1 D-26 | D-26 把"本轮产出去重键 `kept`"定义为**内存中跨单元累加**的集合，`applyExtraction` 拆成 `mergeExtraction` + `supersedeMissing` 后这个假设仍成立——因为同步路径下所有单元在同一次调用里 | **异步化后必须持久化**：每个 item 各自执行、可能跨进程重启，`kept` 只能从库里汇总。成功 item 把本单元 `content_hash` 写进 `kept_hashes`；任务收尾时汇总成完整 `kept`，**恰好一次**调文档级 `supersedeMissing`。失败单元改用 `keptHashesOfUnitRef(docId, unitRef)` 按 `sourceRef` 保全原有点 | 不持久化就会把"本轮没产出"误判成"原文里消失了"，一次模型超时可静默废掉有效测试点（D-26 同一类事故）。**曾踩过一次**：handler 调的是 `keptHashesOfUnit(docId, operationId, sectionId)`，而 item 只存 `unit_ref` 字符串，两个 FK 传 null → 查询恒返空集 → 失败单元保全集合为空 | §11.1 D-26、§6 T06、`V5__gen_task_item_unit_ref.sql` |
| **D-31** | `V5__gen_task_item_unit_ref.sql` → `unit_ref VARCHAR(64)` / `kept_hashes TEXT` / `uk_gen_task_item_task_unit`<br/>同步 §3.1 ER、§3.2、§2.2 | V1 的 `gen_task_item` 只预留 `test_point_id`（注释写"抽点场景为 NULL"），worker 拿到 item 时**不知道该抽哪个接口/哪一节** | 新增 `unit_ref`（取值就是 T05 的 `sourceRef`：`operation:<operationId>` / `section:<seqNo>` / `testpoint:<id>`）与 `kept_hashes`；唯一键取 `(task_id, unit_ref)`，**`unit_ref` 用 NULL 而非空串**（MySQL 唯一索引把多个 NULL 视为互不冲突，用例生成场景不填才不会第二条就 1062） | 不加 `unit_ref` 就只能把整篇文档重抽一遍，异步引擎退化成同步语义、`SKIP LOCKED` 毫无意义。**否决"再加 `operation_id` / `section_id` 两个外键"**：`sourceRef` 已是单元的规范身份，第二套表达必然漂移；且重解析后行 id 会变而 `operationId` 字符串稳定 | §3.1 ER、§3.2、`GenTaskItem` 类注释、`GenTaskService#insertItems` |
| **D-32** | `t05e2e.py`（同步契约，需改）<br/>新增 `t05e2e_async.py`、`t06smoke.py`<br/>同步 §12 | 现有端到端脚本按"`POST /api/testpoints/extract` 同步返回报告"写断言，直接读 `insertedCount` / `failedUnits` | **脚本契约随 D-28 一起变更**：新脚本改为「建任务 → 轮询 `GET /api/tasks/{id}` 到终态（或订阅 SSE）→ 再查库断言」；`t06smoke.py` 已跑通（taskId / SUCCESS / 2 item / 落库 / `operation:` sourceRef / 重复抽取不翻倍 / 取消终态 40901），`t05e2e_async.py` 与 `t06sse.py` **进行中** | 不改脚本的话，异步化后的响应体里根本没有 `insertedCount`，断言会以 `KeyError` 红掉——**失败原因指向脚本而不是实现**，容易被误判成"T06 把抽取改坏了"。同步 e2e 的"36 条全绿"结论**只对 T05 时点成立**，不得外推到 T06 | §12 验收依赖索引、`t06smoke.py`；**全量单测与端到端回归结果待补，本条不写"测试全绿"** |
| **D-33** | `generation/service/GenTaskService#claimBatch` / `GenTaskWorker`<br/>`config/MybatisPlusConfig.AuditMetaObjectHandler`、`common/IdGen`<br/>`frontend/src/api/{task.ts,sse.ts}`、`hooks/useTaskStream.ts`<br/>同步 §6 T06 ⑥⑧⑨⑩、§12 | §6 T06 要求：`nowUtc` 由 `Instant.now(clock)` 算出、`next_run_at` 断言**等于**注入的 `Clock`、`AuditMetaObjectHandler` 与 `IdGen` 共用同一个 `Clock` bean；并要求 item 超时置 FAILED、交付 3 个前端 SSE 文件 | **①②③ 代码已落地、独立 QA 复验待补**：① 新增唯一 `Clock` bean（`ClockConfig.appClock()`），`nowUtc` 改由 `LocalDateTime.now(clock)` 取（全仓 `now(clock)` 18 处 / 10 文件；业务时间字段位置 19 个，`next_run_at` 共享 `create()` 的一次取值）；② `next_run_at` 显式赋值且可写等值断言（`GenTaskWorkerTest.failureReschedulesWithBackoff` 已改为 `isEqualTo(FIXED_NOW.plusSeconds(2))`）；③ `AuditMetaObjectHandler` 与 `IdGen` 均已注入同一个 `Clock`。**④⑤ 原陈述已过期，据实订正**：④ `deadline_at` 早有读路径——`GenTaskMapper.selectExpiredTaskIds` + `GenTaskService.recycleExpiredTasks` + `GenTaskDispatcher.recycleExpiredIfDue`（60s 节流），并有 `GenTaskServiceTest` 三例覆盖；⑤ 三个前端 SSE 文件（`sse.ts` / `task.ts` / `useTaskStream.ts`）已于 11-08 交付。独立复验未回之前不写「已闭合」，编号保留 | **⑧⑨⑩ 的结论仍是设计口径，不能因为 T06 标已交付就当作已满足**：无 `Clock` 时，固定时钟测试只能断言"接近当前时间"，而这在双轨下也能通过（与 T03 ⑧「测错对象」同源）。按 §11.3 第 1 条「开放项」例外登记，修好后在此追加「已于 X 修复」并**保留编号** | **复验已执行，两条性质有测试保护、两条列为边界**。§6 T06 行的逐条落实、JOURNAL 阶段 8「下一步」第 4 条、§12 的 T06 前置条件行均指向本条。后端全量 **39 类 / 349 例 / 0 error / 0 failure / 7 skipped**（7 skipped 均为 `IdGenSeedingTest` 连库 assume）。变异四格：① 抹掉 `SHANGHAI_OFFSET_HOURS` → `MetricsServiceTest.defaultWindowUsesShanghaiDateNotUtcDate:231` **红**（有保护）；② 审计字段时刻改回硬取 UTC → 全绿，因生产 `Clock.systemUTC()` 与硬取 UTC 恒等，变异不产生行为差异，**非缺陷但冻结时钟覆盖不到**；③ `IdGen.today()` 同上，**跨天切分需连库 IT 才验得到**（列 `TimezoneIT` 前置）；④ 重试路径的 `now` 改成重新取时钟 → 原全绿，补 `TaskCreateDeadlockRetryTest.retryKeepsSameNowAcrossRounds`（逐次走字时钟）后重放变异 **红在 `expected 03:00 but was 03:00:01`**（现有保护）。四个变异 md5 均还原 OK。独立 QA 因执行器不可用未回，本轮复验由协调者执行、少了隔离层，故不写「已闭合」 |
| **D-34** | `generation/service/GenTaskService#create` / `#insertItems` / `#markRunningByItemIds`<br/>新增 `GenTaskItemMapper.selectTaskIdsByItemIds`<br/>新增 `TaskCreateDeadlockRetryTest`、`GenTaskServiceTest#claimBatchSkipsTaskUpdateWhenNoTaskIds`<br/>同步 §6 T06 ②、§12 | §6 T06 ② 只要求「`FOR UPDATE SKIP LOCKED` 认领不重复消费同一 item」，**未覆盖建任务子项插入与认领更新之间的跨表锁序**；`create()` 原实现逐条 `insert`（60 条 = 60 个 autocommit 提交点） | **已修复 + 已压测验证**。三件套：① `insertItems` 收进 `TransactionTemplate` 独立事务（N 条 INSERT 一次提交、失败整体回滚），类注释写明「这是 item 插入的唯一事务边界、为何不能用 self-invocation 的 `@Transactional`」；② `create()` 对插入做**有界重试** `MAX_ITEM_INSERT_ATTEMPTS=3`，只 catch Spring `PessimisticLockingFailureException`，退避 `50ms*attempt + random(0..50)`、`InterruptedException` 保留中断标志；③ `markRunningByItemIds` 参数由 `itemIds` 改 `taskIds` 去掉子查询，配套 `selectTaskIdsByItemIds`（MVCC 快照读、不加 `FOR UPDATE`） | **并发写子表 vs 认领更新锁序交叉**：`insert` 逐条提交（60 个提交点）与 `claimBatch`（`FOR UPDATE SKIP LOCKED` 锁 `gen_task_item` → `UPDATE gen_task` 带子查询）在两张表上锁序相反，`UPDATE` 子查询又对已锁子表叠共享锁 → `MySQLTransactionRollbackException: Deadlock found` 落在 `INSERT INTO gen_task_item`，被 `create()` 的 catch 兜成 50000。**根因消除靠提交点从 60 降到 1，重试只是兜底** | **实测量化**：修复前同一实例 30 次建任务 2 次失败（≈6.7%），`/api/health` 仍 `dbOk=true`；修复后自然流量 19 次 0 失败、8×60 与 16×60（960 插入）并发压测全成功、`gen_task_item` 死锁日志 0。回归护栏 `TaskCreateDeadlockRetryTest` 4 例（重试成功/耗尽/非锁异常不重试/多 item 整批重试）+ `claimBatchSkipsTaskUpdateWhenNoTaskIds`（防 `IN ()` 语法错） |
| **D-35** | `generation/controller/GenTaskController#stream`（`@GetMapping(produces = text/event-stream)`）<br/>`common/GlobalExceptionHandler`<br/>新增 `generation/service/SseErrorResponder`、`SseErrorResponderTest`、`GenTaskControllerStreamAuthTest`（9 例）<br/>同步 §6 T06 ③、§4.3、D-37 | 设计只规定「异常统一由 `@RestControllerAdvice` 吐 `{code,message,traceId}` JSON」+「无 token 必须 401」（D-29），**未考虑 `produces=text/event-stream` 下的内容协商失败** | **已修复（2026-11-08）**：原缺陷是异常响应与 `produces` 冲突 → `HttpMediaTypeNotAcceptableException: No acceptable representation` → **HTTP 500 + 空 body**（实例内 5 次）。修复按用户裁决走「`200` + `event: error`」：新增 `SseErrorResponder#writeError(SseEmitter, ErrorCode, String)`（载荷复用 `ApiResponse.fail(...)`：`code/message/data=null/traceId`、traceId 同源 `MDC`；事件名 `error`；**不发 `id:` 行**；`data(payload, APPLICATION_JSON)` → 前端 `JSON.parse` 直接可用；`IOException` 改 `completeWithError` 不外抛）；`GenTaskController#stream()` 新增私有 `reject(id,code,message)` 作**唯一拒绝出口**（空 token 短路 → `verify`/`require`/归属校验进 `try`、`catch (BizException) → reject`；`register`/`pushSnapshot`/终态 `complete` 严格在 `try` 之后，拒绝路径零注册）。**`E_TOKEN_INVALID(40102)` 也走 error 帧**（`verify()` 抛 `BizException`，漏掉就是"token 过期仍 500 空 body"） | **真容器 `curl -i` 实测（新 jar，同一 taskId）**：四条拒绝分支均 `HTTP 200` + 单帧 `event:error` + 立即关流 —— 无/空 token `40101`「缺少 token，无法订阅任务进度」、伪造/过期 `40102`「登录状态异常，请重新登录」、任务不存在 `40401`「任务不存在」、owner 不匹配 `40301`「无权订阅他人的任务进度」（仅单测，库内只有 admin）。示例 body：`{"code":40101,"message":"缺少 token，无法订阅任务进度","data":null,"traceId":"f91bd9ca8ed44435"}`。`Accept: */*` 与 `Accept: text/event-stream` 输出完全一致。**口径：此改动不是修重连**（`EventSource` 对非 200 本就是 `fail the connection`），而是让前端拿到 `code/message/traceId` | **已闭合（按 §11.3 第 5 条追加"已于 2026-11-08 修复"，编号保留）**。契约变更登记为 **D-37**，D-29「无 token 必须 401」被 D-37 取代。回归：`SseErrorResponderTest`(3) 锁载荷同形/不发 id/IO 不外抛；`GenTaskControllerStreamAuthTest` 扩到 9 例（新增 `invalidToken…` 40102、`missingTask…` 40401 走 error 帧）；`t06sse.py` 46/46（④ 段新增 7 条契约断言）、`t06negative.py` 61 PASS。**仍未覆盖**：`GenTaskControllerStreamAuthTest` 只测服务端 controller 逻辑，浏览器 `Accept` 协商那一层靠真容器 curl 实测兜住 |
| **D-36** | `testpoint/service/TestPointService`（`INSERT INTO test_point`）<br/>同步 T07 待办 | 设计未讨论「多 worker 并发为同一文档写 `test_point`」的插入死锁 | **观测项，未专门处理**：修复 D-34 后实例里仍有 **3 次** `Deadlock found` 落在 `INSERT INTO test_point`，由 item 级 `attempts` 重试吸收，**未观察到任务失败或 item 卡住** | 多 worker 并发 `INSERT` 同文档测试点，二级索引插入冲突 | **不写成"已解决"**。若要治，方向是给 `test_point` 插入加重试或按 `doc` 串行化；当前靠 `attempts` 自然重试兜住，无用户可见后果 |
| **D-37** | `generation/controller/GenTaskController#stream`（鉴权/归属/找不到失败分支）<br/>`generation/service/SseErrorResponder`<br/>同步 §4.3 SSE 端点、§6 T06 ③、D-29、D-35 | §4.3 / D-29 规定「SSE 端点鉴权失败 → 抛 `BizException` → 全局处理器吐 HTTP 401/403 + JSON」，即失败走 **HTTP 4xx + JSON body** | **已实施（契约变更，用户拍定）**：SSE 端点的鉴权/归属/找不到失败从「HTTP 4xx + JSON」改为 **「HTTP 200 + `event: error` 帧」**——事件名 `error`、`data` 为 `ApiResponse.fail(...)` 同形 JSON 对象（`code/message/data=null/traceId`）、不发 `id:` 行、写完立即关流；拒绝路径零 `register` | **触发原因**：D-35 的根因（`produces=text/event-stream` 下异常响应内容协商失败 → 500 空 body）。修 D-35 有两条路，用户选了「`200` + error 帧」，因为它让前端能拿到 `code`/`message`/`traceId`。**不是为修重连**（`EventSource` 对非 200 本就是 `fail the connection`）。**D-29 的「无 token 必须 401」被本条取代**（D-29 编号保留、在该行注明"已被 D-37 取代"） | **前端契约（T07 的 `useTaskStream.ts` 按此实现）**：`data.code ∈ {40101,40102}` → 跳登录页并置空 token；`40301` → 提示无权限；`40401` → 提示任务不存在；其余 code → 展示 `data.message` 并按"任务执行失败"处理（与 `ProgressPublisher` 推的执行失败 `error` 帧同形，靠 `code` 区分） |
| **D-38** | 包名：`backend/src/main/java/com/aittest/testcase/**`（`domain` / `dto` / `mapper` 三层）<br/>同步 §2.2、§6（T07/T08）、§10 | §2.2、§6 原本写 `case/domain/...`、`case/service/...`、`case/mapper/...`（沿用"实体名小写即包名"的直觉） | **改用 `com.aittest.testcase`**（`testcase/domain`、`testcase/dto`、`testcase/mapper`），**三层划分与类名全部不变**；`type-aliases-package: com.aittest` 与 `@Mapper` 扫描已覆盖，无需任何额外配置 | **`case` 是 Java 保留字**：`package com.aittest.case.domain;` 编译期直接报「需要<标识符>」（`case` 被当成 `switch` 语句的关键字），**没有替代写法**——不是"不推荐"，是**根本编译不过** | **纯命名变更，无行为差异**。两个副作用：① 一切按 `case/` 写的 grep / 文档 / 脚本会失效（本文档已全部改成 `testcase/`；§2.2 的 `case / execution` 注释、§6 T08 行、§10 难点4、§11.1 D-15 行内路径同步改）；② 命名反而与既有 `testpoint` ↔ `test_point` 惯例一致（包名单数、表名带下划线）。**→ 已回改 §2.2、§6、§10** |
| **D-39** | `test_case.confidence` 的列注释（`V1__schema.sql`）<br/>`CaseGenerateHandler#CONFIDENCE_NORMAL`、`testcase/dto/CaseDraft`<br/>同步 §3.2、§5.2、§6 T07 ③、§12 | §3.1 ER 只列 `decimal confidence`，**未定义语义**；`V1` 的列注释写的是"模型自评置信度" | **语义定为「解析保真度」**：`1.000` = 解析完整未截断、`0.500` = 降级解析（宽松兜底）、`NULL` = 未评估。本批只产 `1.000`（正常路径），`0.500` 留 T07-2 三档降级时落地。`CaseDraft` **刻意不加 `confidence` 字段** | **"模型自评置信度"这个语义在结构上不存在**：`schema/testcase.schema.json` 的 `items` 是 `additionalProperties: false` 且**没有 `confidence` 字段**，模型**写不出来**（写了直接 `50005`，报错路径形如 `[1].confidence`）。于是"用 draft 自带值"这个分支恒为空，在 DTO 里加一个永远为 `null` 的字段只会骗自己"模型会给" | **它是解析保真度，不是内容质量分——任何人不得用它做用例排序或抽检依据**（拿它排序等于"没降级的排前面"，与用例好坏无关）。**`V1__schema.sql` 里那行列注释已过时**（写的是"模型自评置信度"），本轮**不改迁移**（改注释要新增 V7，不值当），读代码的人必须以本节 + §3.2 为准。实测 9 个 item 的 17 条用例全部 `1.000`。**→ 已回改 §3.2、§5.2、§6 T07 ③** |
| **D-40** | `CaseGenerateHandler#stepsJsonOf`<br/>`schema/testcase.schema.json` → `items.properties.steps`<br/>同步 §3.2、§4.5、§12 | `test_case.steps` 的列注释要求 `[{"no":1,"action":"...","data":"..."}]`（带 `data`） | **有意的有损映射**：`no` 按 `1..n` 递增、`action` = 模型给的字符串、**`data` 恒空串**；schema 保持 `string[]`（1~30 条）不动 | 让模型输出"请求体/入参"只会得到**幻觉数据**——它没有真实接口的字段定义（`api_spec` 可能只是 `heading\n正文`）。要让 `data` 有值，正路是从前端补录或从 `api_operation` 的 parameters 派生，**不是**放宽模型输出 | 落库形如 `[{"no":1,"action":"调用接口","data":""},...]`。**任何断言 `steps[].data` 非空都会永远红**（这是设计，不是缺陷）。反过来，若有人"为了让它有值"去放宽 `testcase.schema.json`，会把模型编造的入参固化进用例库，而 T10 的执行结果导入会拿它当真实数据处理。**→ 已回改 §3.2、§4.5** |
| **D-41** | `common/ErrorCode.java`（新增 `E_LLM_EMPTY(50006)`）<br/>`CaseGenerateHandler` 空产出分支<br/>同步 §8.1、§4.5、§12 | §8.1 的"模型输出"族只有 `50001~50005`，**没有"结构合法但一条都没产出"的码** | 新增 `E_LLM_EMPTY(50006, "模型未产出任何内容", HttpStatus.OK)`，归入 `50001~50005` 同一族（都是"模型的锅"） | 模型返回 `[]` 时若记 `ok(0)`，任务会显示"跑完了但没产出"，而真实原因是模型没给东西；而 `40003 E_EMPTY_RESULT` 属 **4xxxx** 段（请求侧"没有可处理的数据"），归错段会让**上游模型问题显示成用户操作问题**，并且这类问题在监控里直接消失 | **可达性必须说清**：挂了 `testcase.schema.json`（`minItems: 1`）时空数组会**先**被判 `50005 E_SCHEMA_INVALID`，所以**线上看到的是 `50005`**；`50006` 只在"没有 schema 可校验"时兜底。**刻意不动 schema 的 `minItems`**——那条契约是"模型至少给一条"，改它等于把空产出变成合法结果。验收**不要**写"造空数组断言 `50006`"，那会得到一个绿色的错结论（见 §12）。**→ 已回改 §8.1、§4.5** |
| **D-42** | `generation/service/GenTaskWorker.java:351`（原 `String errorCode = failed > 0 ? "E_INTERNAL" : "";`）<br/>`generation/mapper/GenTaskItemMapper.java:88` + `resources/mapper/GenTaskItemMapper.xml:89`（新增查询）<br/>`test/.../GenTaskWorkerTest.java`（4 处既有断言改造 + 1 例新增）<br/>同步 §6 T07 ⑦、§12 | 设计只要求「任务详情页能看到逐 item 的耗时与错误码」，**未规定任务级 `error_code` 该取什么** | **已修（2026-11-17）**：任务级 `error_code` 改为**取首个失败 item 的码**——`failed > 0 ? safeErrorCode(genTaskItemMapper.selectFirstFailedErrorCode(task.getId())) : ""`；新增 mapper 查询 `SELECT error_code FROM gen_task_item WHERE task_id=? AND status='FAILED' ORDER BY id LIMIT 1`。取不到时 `safeErrorCode` 仍回退 `E_INTERNAL` | 硬编码 `failed > 0 ? "E_INTERNAL" : ""` —— 即使 3 个 item 全都是 `E_PARAM_INVALID`，任务级也是 `E_INTERNAL`。**判定与 D-25 同类**：账本（`gen_task_item.error_code` 三条都是 `E_PARAM_INVALID`）与用户看到的（"系统内部错误"）**两套码对不上**，只看台账的监控一切正常，**只有用户被误导** | 实测 NEG-2a：`gen_task_item` 三条 `E_PARAM_INVALID`、`gen_task.error_code` = `E_INTERNAL`，前端显示"系统内部错误"而真实原因是"任务子项未关联测试点"。**为什么取「首个」而不是「占比最高」**：占比最高要额外定并列 tie-break 规则，而现有代码与文档都没有这条规则——那是一次**新增决策**、不是修 bug；首个按 `id` 升序，语义确定可解释（`failed=1` 时两者必然同解，只在多码并列时才分叉）。<br/>**修的时候踩到一个「改了但测试不红」的假绿**：现有 7 条断言硬编码 `E_INTERNAL`，而 Mockito 对未 stub 的返回 `String` 方法给 `null`、`safeErrorCode` 回退 `E_INTERNAL`——**与旧断言同值**，改完一条都不会红。处置是**先改实现、再逐条补 stub**：4 处既有断言按各自用例的真实语义分别改断 `E_LLM_PARSE_EXHAUSTED` / `E_LLM_UPSTREAM` / `E_TASK_DEADLINE` / `E_LLM_UPSTREAM`，其中「执行的是成功 item、库里没有失败行」那一例**必须补 stub 才有判别力**（否则它守的是回退值）。另新增 1 例专测「首个」语义并 `verify(selectFirstFailedErrorCode(TASK_ID))`——**参数传错（null / 别的 id）同样会静默回退 `E_INTERNAL`，只断返回值抓不到**。<br/>**变异验证**：把 `:351` 退回硬编码，**6 例红**（`allFailedTaskStillFinalizes`、`expiredTaskConvergesAfterPendingAndRunning…`、`finalizeWithFailuresWritesChineseError`、`llmExceptionKeepsItsErrorCodeOnPermanentFailure`、`nonRetryableLlmFailureGoesPermanentImmediately`、`taskErrorCodeTakesFirstFailedItemCode`）——假绿已消除；改之前那 4 处不补 stub 的话，这一变异**一条都不会红**。<br/>**与 D-44 的边界（别混成一条）**：本条是**任务级聚合**（多条 item 的码怎么合成一个）；D-44 是 **item 级单点透传**。D-44 已修，本条现也修完 |

| **D-43** | `generation/service/SseEmitterRegistry#heartbeat()`（`@Scheduled(fixedDelay = 20_000)`）<br/>`AiTestApplication`（`@EnableScheduling`）<br/>`generation/controller/GenTaskController#stream()`<br/>同步 §4.3 心跳行、§12 | §4.3 只写「每 20s 发一次 `event: heartbeat`（防网关/浏览器空闲断连）」，**未规定心跳的触发机制**，也没说"终态之后的订阅收不到心跳帧"算不算缺陷 | **`heartbeat()` 是 `@Scheduled(fixedDelay = 20_000)` 的常驻定时任务**，`@EnableScheduling` 在启动类上（同注解的 `GenTaskDispatcher#poll` 实测在跑：任务能被认领并执行，就说明调度器活着）。**注解本身就是调用点**。心跳不与任何订阅起点对齐，凡跨过 tick 的流都会收到 `heartbeat` 帧；且只对"仍有订阅者"的任务发（空列表跳过，避免空转） | **本条的起点是一次判据错误，留痕以防重犯**：评审中曾按「`grep` 不到显式 Java 调用」推断该方法**从不执行**（"零调用点"），qa-2 举证推翻。Spring 的 `@Scheduled` / `@EventListener` / `@PostConstruct` 都是**注解驱动**的调用形态——**"grep 不到显式调用"不是"不执行"的充分条件**。这类误判会反复出现，因为它省事、且看起来有证据（一条 grep 命令 + 0 命中） | **§⑦（终态之后订阅）收不到心跳，原因不是"方法不执行"**，而是 `GenTaskController#stream()` 在 `return` **之前同步调用** `complete(id)`，流在毫秒级关闭、窗口 ≪ 20s；**§⑤（`MAIN_TIMEOUT = 45s`）窗口内必跨 2~3 个 tick，确实会收到心跳帧**，但断言全部按事件名过滤（`progress` / `done` / `error`），不受影响。**危害不在当前会红**（不会），而在**理由错了将来会反向排查**：一旦有人为别的目的让终态流保持打开（比如加"订阅后持续保活"），§⑦ 会立刻开始收到心跳帧，而文档告诉他"已确认不会混入心跳"，排查方向直接反。<br/>**→ 已回改 §4.3** |
| **D-44** | `generation/service/GenTaskWorker#executeAndSettle()`（异常分支）<br/>对照 `CaseGenerateHandler` 步骤 4（**有意不** catch `LlmException`）<br/>`GenTaskWorker#safeErrorCode()`<br/>同步 §6 T07 ③、§12 | 设计只要求「每条成功 item 对应 ≥1 条 `llm_call_log`」与「重试 item 按 `attempt_no` 递增可见」，**未规定"异常路径上的 item 级 `error_code` 取谁"** | **item 级 `error_code` 在异常路径丢失 `LlmException` 携带的错误码**：`executeAndSettle()` 原先只有一个宽 `catch (Exception ex)`，把 `LlmException` 一并兜成 `ItemOutcome.failed("E_INTERNAL", ...)`，`ex.getErrorCode()` 在此被丢弃；而 `safeErrorCode()` 只在 `null` / 空白时兜底、**不改写**，于是 `E_INTERNAL` 一路落库。<br/>**已修复（2026-11-08，commit `9334731`）**：在宽 `catch` **之前**插入 `catch (LlmException ex)`，用 `ex.getErrorCode().name()` 落码并带上 `latency`，日志同时打 `code` 与 `retryable`；**不改重试决策**（那是 D-45 的范围） | **两段代码各自都对，错在接缝**：`CaseGenerateHandler` 有意不 catch `LlmException`（注释写明"交给 worker 退避重试"），`LlmException` 的类注释也早预言过"业务层不要自己 try/catch 转码"；但 worker 的宽 `catch` 恰好把这个**故意抛给上层**的异常当成"未知异常"处理，于是"上游挂了"和"我们代码崩了"在库里长得一模一样，排障只能翻日志 | **实测**：`t07degrade.py` D 段（upstream-error）`FAIL D 上游失败 error_code 属 E_LLM_* → E_INTERNAL`；同段 `PASS D 上游失败 attempts=3`（说明**重试是对的、只是码丢了**，与 D-45 是两个问题）。**修复后经独立复跑验证**：`PASS D 上游失败 error_code 属 E_LLM_*`、`PASS D 上游失败 attempts=3`，`SUMMARY pass=60 fail=0 warn=0 inconclusive=1`。**`attempts` 仍是 3，证明错误码透传没有改动重试次数** —— 这正是 D-45 要守住的边界。<br/>**与 D-42 的边界（别混成一条）**：**D-42 = 任务级** `gen_task.error_code`，要聚合多条 item 的码，**聚合规则未定 → 本批不修、保持观测项**；**D-44 = item 级** `gen_task_item.error_code`，单条失败原因、语义唯一、**透传即可 → 本批修复**。两者**根因同族**（异常路径不认错误码）但一个是"聚合规则缺失"、一个是"单点透传丢失"；混写会让后来人以为修了 item 级就等于解决了 D-42 |
| **D-45** | `generation/service/GenTaskWorker.java`（`catch (LlmException)` 与重试决策）<br/>`aicore/LlmException#isRetryable()`<br/>`test/.../GenTaskWorkerTest.java`（+1 例）<br/>同步 §11.1 D-44、§12 | `LlmException` 携带 `retryable` 标记，设计意图写在类注释里：「401 鉴权失败 / 模板缺失重试一万次也不会好」 | **已修（2026-11-17）**：`catch (LlmException)` 里置 `boolean permanentFailure = !ex.isRetryable()`，重试判定改为 `if (permanentFailure || attempts >= MAX_ATTEMPTS)`，仍走 `failPermanentlyWithOutcome` | 修 D-44 时**刻意不动重试决策**，当时记录的理由是「`attempts` 口径被 T06 既有断言锁住（`t06negative` NEG-2a 与 `t07degrade` D 段都断言 `attempts=3`）」。**该理由经本轮 `grep` 核实不成立**：NEG-2a **没有任何 attempts 断言**（它断的是 `all(c=="E_PARAM_INVALID")`，而该码来自 `CaseGenerateHandler` 的 `ItemOutcome.failed(...)`、根本不是 `LlmException`）；`t07degrade:613` 那条 `attempts == 3` 走的是 `[[MOCK:upstream-error]]`，而 `MockLlmProvider:86` 抛的是 **`retryable=true`**，短路逻辑碰不到它。`backend/src/test` 里 9 处 `new LlmException(...)` **全部传 `true`**，一处 `retryable=false` 都没有 → **改本条需同步修改的既有断言 = 0 处**。<br/>**根因是"异常里带了重试建议、却没人消费"** —— 带了不用比不带更危险：读代码的人会以为"不可重试的错误已经被短路了" | 后果是**白烧配额与台账噪声**：`retryable=false` 的错误多打 2 次上游、`llm_call_log` 多 2 行、`cost_micro` 虚增，且「首次通过率 / 平均重试次数」被**必然失败**的调用污染。**本轮补上一项实测收益**：生产代码里 `retryable=false` 的真实抛点有 5 处（`LlmException.misconfigured`、`LlmProviderRouter:82/107`、`OpenAiCompatibleProvider:272`、`JsonSchemaValidator:264/281/285`），所以「没配 API Key / provider 名写错」此前要白等 **2s + 4s 两个退避周期**、重试满 3 次才失败，现在**第一次就收敛**——是可观测的等待时间，不只是语义整洁。**落点必须是 `failPermanentlyWithOutcome`**：它写 `latency_ms`，而 `failPermanently` 不写——走后者会让这批 item 的耗时从"有值"退化成 0，而这是一个看不见的降级。<br/>**变异验证**：把条件退回 `attempts >= MAX_ATTEMPTS`，`nonRetryableLlmFailureGoesPermanentImmediately` 红在 `never()).rescheduleForRetry(...)`，且捕获到的参数是 `attempts=1`——正是"它还是去排了一次重试"的铁证；其余 20 例绿，说明短路是唯一被改的行为。<br/>**覆盖边界见 `D-65`**：`LlmException` 只有 `CASE_GENERATE` 一条链路能到达 `GenTaskWorker`，抽点链路仍会重试满 3 次——**该边界已于 2026-11-18 修复**（见 `D-65` 行） |

| **D-46** | `t07degrade.py` E 段（few-shot 活性探针）<br/>对照 `CaseGenerateHandler#fewShotOf`（素材渲染格式）与同脚本 C 段的 `[[MOCK:schema-invalid]]` 标记机制<br/>同步 §12 | 设计只要求「三档降级可复现」，**未规定 few-shot 是否接线该怎么验** | **已修（2026-12-08）**：判据已废，改二值判别（见右列实施结果）。当时的实测——`prompt_tokens` 基线 **774** → 重跑 **810**、**增量 36**；判据是 `p2 > p1 + max(20, int(p1 * 0.15))`，p1=774 时 15% 分支要求 **+116**，故判"未见注入迹象" | **验收资产缺陷，不是产品缺陷；判据的形状错了**：`max(20, 15%)` 是"防 tokenizer 抖动"的常规写法，但 few-shot 单条素材的渲染格式是 `- [类型] 标题：…；预期：…`（`fewShotOf`），**本次实测一条素材约 36 token**——增量与阈值不在一个量级。素材越多、p1 越大，阈值越高，探针越钝 | 两次任务的输入**同文档、同测试点、同模板**，唯一差异是第二次之前把一条用例置 `ACCEPTED` 且标题加了标记，**差 36 与一条素材的渲染长度精确吻合**——这是"few-shot 已接入"的**强提示但不是证明**（探针无法排除其他来源），所以只能 INCONCLUSIVE。**危害**：这个探针**永远判不出** few-shot 接线失败（增量再小也到不了 116），等于这条能力**从未被验收**；而 `SUMMARY` 里它是 `fail=0`、`inconclusive=1`，很容易被读成"E 段也过了"。<br/>**建议改法（下批，属 QA 资产，待后续分配）**：不要靠 token 差值，改**二值判别**——把素材标题改成 `[[MOCK:schema-invalid]]`，若 few-shot 真进了提示词，mock 会扫到该标记 → 第二次生成必触发 repair → `llm_call_log` 出现 `scene = CASE_REPAIR` 行；C 段已证明该标记能稳定触发 repair。**在改掉之前，任何"few-shot 已验证"的说法都不成立**。<br/>**实施结果（2026-12-08）**：按"二值判别"落地，但**不是改脚本**——仓库里已无 `t07degrade.py`（历史临时脚本早已清理，`find . -name "*.py"` 只剩 `frontend/node_modules/flatted/python/flatted.py`），"改 E 段判据"这条路已不存在。改为仓库内的确定性集成测试 `backend/src/test/java/com/aittest/generation/service/FewShotWiringTest.java`（MySQL-only，`IT_DB_PASSWORD` 开关，与 T13 两条 IT 同一套开关、命名（D-67）与清理纪律）：造一条 `status=ACCEPTED` 的素材、标题写 `[[MOCK:schema-invalid]]`，跑一次真实 `CaseGenerateHandler#execute`。**对照组**（无素材）断言 `CASE_GENERATE=1` / `CASE_REPAIR=0` / `degraded=0`；**实验组**（只多这一条素材）断言 `CASE_REPAIR=1`、主调用 `degraded=1`、档位落 `REPAIRED`。同文档、同测试点、同模板，唯一变量是素材，所以"素材进提示词"是唯一解释；另加一条负控：`status=DRAFT` 的素材带同样标记时 `CASE_REPAIR` 必须为 0（证明 `selectFewShot` 的状态过滤确实是素材来源的唯一闸门）。**变异两格**：`fewShotOf` 把查询结果置空 → 实验组红在 `expected: 1`（返修 0 次）；`selectFewShot` 的状态过滤加进 `DRAFT` → 负控红在 `expected: 0`（返修 1 次）；均还原且 md5 一致。全量 **42 类 / 358 例 / 0 error / 0 failure / 12 skipped**（+2 例即本类；无 `IT_DB_PASSWORD` 时与另两条 IT 一样跳过并打 WARN，不静默） |
| **D-47** | `generation/service/ProgressPublisher#finish()` 的 `done` 分支<br/>同步 §4.3 事件 4、§12 | §4.3 事件 4 写：`done` → `{taskId,status,summary:{success,failed,totalCases,totalCostMicro,avgLatencyMs}}` | **推的是完整 snapshot**（`snapshotOf` 的 13 个字段，`progress` 现算），**没有 `summary` 子对象**，也没有 `totalCases`/`totalCostMicro`/`avgLatencyMs` | 实现时按"前端只要汇总"简化成了复用 `snapshotOf`，漏改文档 | **静默错**：照文档写 `payload.summary.totalCases` 恒 `undefined`（显示"产出 0 条"）；`status` 取不到 → 终态判不出 → 前端无限重连。`tsc` 不报错、`t06sse`（按事件名过滤）也不红 |
| **D-48** | `generation/service/ProgressPublisher#finish()`（失败分支）<br/>`generation/service/SseErrorResponder#writeError()`<br/>`generation/controller/GenTaskController#reject()`<br/>同步 §4.3 事件 5、§12 | §4.3 事件 5 写：执行失败与鉴权/归属/找不到失败"**都是这个帧、同形**"，前端靠 `code` 区分 | **两种形状**：① 执行失败 `{taskId,errorCode,errorMsg,summary}`；② 订阅被拒 `ApiResponse.fail` 同形 `{code,message,data:null,traceId}`。判别方式只能是 `'code' in payload` | `D-35` 把拒绝路径改成 error 帧时只改了拒绝侧，执行失败侧沿用旧载荷，文档被写成"同形" | 一个解析分支有一半读不到文案；更糟的是"有 `code` 才跳登录"的写法会把**执行失败**误判成鉴权失败，把用户踢回登录页 |
| **D-49** | `generation/dto/GenTaskCreateReq`<br/>同步 §4.2 #23、§6 T07-3、§12 | §4.2 #23 入参：`{docId, templateCode, provider, model, testPointIds?, timeoutSec?}` | 实际 `{scene(@NotBlank), docId, provider, model, unitRefs?, testPointIds?}`：**多必填 `scene`**、`unitRefs` 与 `testPointIds` 二选一（`@AssertTrue` 校验）、**无 `templateCode` / `timeoutSec`**；且 `JacksonConfig` 关了 `FAIL_ON_UNKNOWN_PROPERTIES` → 多传的 `templateCode` **被静默忽略** | 模板由 `scene` 决定（一个场景一个活跃模板），创建表单不该出现"选模板"；`timeoutSec` 未纳入本期 | 缺 `scene` → `40001`「场景不能为空」（建任务直接失败）；补了 `scene` 后"选模板"是**假控件**：用户以为选了，后端按 `scene` 自己取，界面上"选了没反应" |
| **D-50** | `testcase/controller/CaseController`<br/>`testcase/dto/{CaseUpdateReq,ReviewReq,BatchReviewReq,BatchReviewResult}`<br/>同步 §4.2 #30/#32/#33/#34、§6 T08 ⑥、§12 | §4.2 用例四行：`GET /api/cases` 筛选含 `docId/priority/caseType`；`PATCH /api/cases/{id}`；review 入参含 `content?`；batch 入参 `caseIds[]`、出参 `{updated, skipped}` | 实际：列表只有 `taskId/status/keyword`；编辑是 **`PUT`**；`ReviewReq` **无 `content`**（编辑走 PUT）；批量字段名 **`ids[]`**、出参 `{updated:int, skipped:[{id,reason}]}`、**只处理 `DRAFT`**、上限 200 条 | 编辑必须带内容才能写可 diff 的快照，所以拆成 PUT（与 review 分离）；`skipped` 带 `id` 是为了让前端按 id 标黄行 | 筛选栏 6 个控件有 3 个**永远不生效**；`PATCH` 会 **405**；按 `caseIds` 传 → 后端收不到 → `40002`；把 `skipped` 当数字渲染会在"全部成功"路径上 `TypeError` |
| **D-51** | `generation/dto/GenTaskVO`（18 字段）<br/>`generation/service/ProgressPublisher#snapshotOf()`<br/>同步 §4.2 #25、§12 | §4.2 #25 出参写"任务详情 + 汇总（items 计数、**tokens**、**cost**）" | `GenTaskVO` 与 `snapshotOf` 里**都没有 tokens / cost**（成本只在 `llm_call_log` 与 §4.2 #46 的指标接口里） | T06 只做到"计数聚合"，token/成本聚合落在 T11 的指标接口，未回写任务详情 | `TaskDetail` 顶部汇总**不能显示 token/成本**；照文档写会渲染空值，被误判成"后端没算成本" |
| **D-52** | `export/controller/ExportController.java` → `GET /api/export/junit.zip`<br/>同步 §4.2 #36、§12 | §4.2 #36 入参写 `taskId,packageName?`，**无 `statuses`**；§6 T09 ② 只约束 `cases.xlsx` 的默认导出口径 | #36 **增可选 `statuses`**，与 #35 同源（默认 `ACCEPTED,EDITED`、逗号分隔 + `CaseStatus` 白名单、非法值整单 `40001`），二者共用同一段校验逻辑 | 口径一致性：xlsx 按默认只导 4 条已采纳用例，zip 若默认全量会生成含 `DRAFT`/`REJECTED` 的 10 个 `.java`，同一任务两份产物条数对不上，T09-P1-2「xlsx 与 zip 条数一致」无从验收。**不改 §6 T09 ② 的验收文字**，只在本条登记实现增参（裁决 ⑥） | `CaseExportDialog` 的四状态勾选须同时作用于两个导出按钮；#35 与 #36 的 `statuses` 校验必须共用同一段白名单逻辑，否则两份产物再次分叉；§12 追加一行登记本依赖 |
| **D-53** | `frontend/src/components/charts/ChartCard.tsx`（+ `frontend/src/pages/metrics/{AcceptanceChart,CostChart}.tsx`）<br/>同步 `docs/07` §2.4、§4.2 #44/#46 | `docs/07` §2.4 把「图表壳」与「图表实现」并列列出，**未规定 recharts 由谁 import** | `ChartCard.tsx` **不 import recharts**（纯布局壳：标题 + 加载态 + 空态 + `children` 插槽），`AcceptanceChart` / `CostChart` 各自 import 所需的 `LineChart` / `BarChart` | 把图表库挡在壳外——看板 4 个 Tab 里只有 2 个真画图，壳若 import recharts，则「打开看板」这一动作会无条件拉起整个 `charts` chunk，懒加载边界失效 | **收窄 `docs/07` §2.4 的表述，不是行为偏离**（实现比设计更严格）；`vite.config.ts:47-51` 的 `charts` manualChunks 只有守住这条边界才生效（壳进 `charts` chunk 则拆包白做）；后续新增图表 Tab **必须自建组件、不得往 `ChartCard` 里塞 recharts** |
| **D-54** | `frontend/src/pages/Home.tsx`（`7f9591b`，**+6 行**）<br/>同步 `docs/07` §2.4、§6 T12 | 设计写 `Home.tsx` **零改动**——导出入口改挂 `CaseBoard.tsx:185-211` 的 `PageHeader.actions`，新增页面只加路由、不加首页入口 | `Home.tsx` 追加「生成任务 / 用例评审 / 指标与成本看板」三个按钮，分别指向 `/tasks` `/cases` `/metrics` | 原设计只覆盖了「导出入口挂在哪」，**漏了「页面怎么到达」**：`Home.tsx` 原本只有「需求文档（T03）」「提示词模板（T04）」两个入口，T07 / T08 / T11 三个页面**没有任何导航可达**，只能手敲地址。验收时人能找到页面，是以「脚本/URL 直连」为前提的，真实用户不行 | **「`Home.tsx` 零改动」这条不再成立，本条即订正**；三个按钮属**过渡期导航**，T12 真 `AppShell`（侧边栏/面包屑）上线后统一收口、届时删除；`routes/index.tsx` 仍须按 §4.2 纪律「新增页面 = 加一条路由 + 建组件」，**入口按钮不能替代路由注册**。**已闭合（`4ae14fd`，T12-1）**：侧栏接管导航后三个入口按钮已删除，`Home.tsx` 现只保留登录态与后端/数据库连通性展示（`grep '/tasks' /'/cases' /'/metrics'` 在该文件中零命中）。这条按「过渡期导航上线即写到到期日」的纪律登记——到期时它确实被删掉了，而且是 T12-1 的验收①（6 个模块全部可从侧栏进入）把「首页入口」变成了多余物，不是靠谁记得 |
| **D-55** | 分页排序方向取反，共 **5 处**：`generation/service/GenTaskService#applyTaskSort`（`429`，**已修 `5f73481`**）<br/>`testcase/service/CaseService#applySort`（`190`，**已修 `5f73481`**）<br/>`doc/service/DocService#applySort`（`740-744`，**已修 2026-11-17**）<br/>`testpoint/service/TestPointService#applySort`（`255-259`，**已修 2026-11-17**）<br/>`doc/service/DocService#operations`（`315-321`，**本轮新发现并修复**，形态不同，见实施结果②）<br/>同步 §8.1 `PageQuery`、§4.2 #30 | 设计只要求「分页查询的 `sort` / `desc` 入参生效」（§8.1 `PageQuery`），**未写默认排序方向**；四处实现统一取 `boolean desc = query.isDesc()` 后直传 `orderBy(...)` | ① **`orderBy(condition, isAsc, column)` 的第二参是 `isAsc` 不是 `isDesc`**：直传 `desc` 等于把方向**整体取反**——不传 `sort` 时落到 `created_at ASC`，最新的排到最后。四处已全部改为 `boolean isAsc = !desc`。<br/>② **`operations()` 是同一族但不是同一个错**：`ApiOperation.seq_no` 是文档里的**自然顺序**，默认必须升序，照抄 `!query.isDesc()` 会把默认翻成 DESC（`PageQuery` 未指定 `sort` 时 `isDesc()` 返回 `true`，那是「最新在前」的列表习惯），比原缺陷更糟——从「用户显式排序无效」变成「默认顺序也错」。最终按三态区分：`explicitSort = sort != null && !sort.isBlank()`，`orderBy(true, !(explicitSort && query.isDesc()), ...)` | 参数语义取反是**编译期与静态检查都看不见**的错误：不抛异常、`tsc` 与 `mvn compile` 全过，类型也对得上，只有肉眼比对列表首行才发现。已修的前两处是**因为新增排序断言先红才被发现**，不是设计发现的。<br/>`operations()` 那处更隐蔽：`seq_no` 与 `created_at` 的默认方向相反，**同一条「写 `!desc`」的修法照抄过去会引入新缺陷**，必须按列的语义分别定默认 | **判据订正（2026-11-17）**：本节原写「改了会翻转既有黑盒脚本的列表顺序断言（`t05*` / `t06negative.py` 取首行即最新那条）」——**该判据是推测，未经核对**。本轮对 T04~T09/T11 的黑盒脚本逐个 grep：`api/docs` / `api/testpoints` **只出现在 `POST` 上传与建点**、`sort=` **零出现**、读表一律直连 MySQL 且写死 `LIMIT 1` → **零顺序依赖**，不存在「改了脚本就红」。四处（`applySort` 类）逐条做过变异验证（退化回 `desc` 直传 → 对应用例红 → 恢复绿）。`operations()` 做了三轮变异（A / B / C 各一次），**3 例各锁一种退化、没有任何一例能单独覆盖全部**：<br/>· **A**＝`!query.isDesc()`（把「未传 sort」的默认语义当成「降序」）→ 第 1 例红、第 2/3 例绿；<br/>· **B**＝`false`（恒 DESC）→ 第 1、2 例红、第 3 例绿；<br/>· **C**＝`true`（恒 ASC）→ 第 1/2 例绿、第 3 例红。<br/>**三例的判别集互不重叠**：第 1 例只对 A 敏感（锁「默认值语义」——`PageQuery.isDesc()` 默认 `true` 与 `seq_no` 默认升序的冲突）、第 2 例只对 B 敏感、第 3 例只对 C 敏感。**A 正是那个真实缺陷的形态，只有第 1 例抓得住**，所以把第 1 例写松就等于没修；第 2、3 例对 A 零判别力，但它们分别锁住「恒 DESC」「恒 ASC」两类退化，不是摆设。<br/>**教训**：「会影响某处验收」这类结论必须先 grep 再写进技术债，否则一条凭想象编出来的成本会把已验收代码里的真实缺陷长期封存。<br/>**变异验证的操作口径（本批踩出来的）**：改动尚未提交时**不能用 `git checkout -- <file>` 撤探针**——它会把整批未提交的修复一起回滚到 HEAD，而且发生在全量测试之前，等于先把工作删掉再验证。固定做法是变异前 `cp` 备份、跑完覆盖还原，并以「备份与还原后文件 md5 一致 + 全量测试回到基线」两道校验收口，而不是只信一条 `grep`。<br/>新增任何 `orderBy` 必须写 `!desc`，**但默认升序的列（`seq_no` 这类自然顺序）例外** |
| **D-56** | `frontend/src/pages/docs/DocDetail.tsx`（删 `24-29` 本地表、`:103` 改调共享函数）<br/>`frontend/src/components/common/StatusChip.tsx`（新增未知码告警）<br/>`frontend/src/constants/docStatus.ts`（T12-2a 新建）<br/>同步 §6 T12 行、§11.1 汇总 | §6 T12 只要求「各页面接入统一组件」，**未规定「解析状态」这一域由谁承载**；`constants/status.ts` 的 `ALL_STATUS` 按设计只覆盖任务 / 用例 / 执行结果三域 | **裁决 B+C**：**A 否**（把 `PARSED` 塞进 `ALL_STATUS` 会让 `getStatusMeta('PARSED')` 命中、`PARSED` 变成三域之一的合法成员，语义污染）；**B 保留分离**——解析状态走独立的 `constants/docStatus.ts` + `getParseStatusMeta`，与三域并列而非并入；**C 给 `StatusChip` 加显式告警**——未知 code 首次出现时 `console.warn`，把「静默变灰」变成「有信号」。**根因是消费方数错**：重构时把「渲染解析状态的地方」数成 2 个（`DocList` + 新增落地页），实际 3 个（`DocList` / `DocDetail` / `TestPointPicker`）；同时又下了一条「除 `DocList` 外不动其他业务页面」的死约束，**数量数错 + 禁改范围写死，两条叠加必然漏** | **去重必须放 module 级 `Set<string>`**：`useRef` 是每实例一份，一屏 50 行脏状态就是 50 条 warn，被刷屏的护栏等于没有护栏。**三条边界刻意守住**：① 显示仍保留裸 code（排障唯一线索，换「未知状态」等于删线索）；② 不自动塞 tooltip（`tooltip?: string` 是调用方的表达权）；③ 告警**不放** `getStatusMeta()`（纯查表函数，未知返回 `null` 的契约写在 `status.test.ts:74`，塞副作用会污染所有消费者）。**不用 `import.meta.env.DEV` 门控**：vitest 的 mode 是 `test`、`DEV` 恒真，门控在 CI 上买不到任何东西；而生产恰恰是「后端加枚举、前端没同步」最先暴露的地方 | **已闭合（2026-11-13）**。`grep -c 'PARSE_STATUS_META\['` 从 **2 收敛到 1**（只剩 `docStatus.ts:59` 函数本体）。`grep` 核对 `StatusChip` **7 处调用点（5 个文件）**全部传运行时字符串（`c.status`/`item.status`/`task.status`），加告警后现有测试一条没响 → 证明当前无脏 code。补 4 例测试后前端 **86/86**。**变异实测**：把 `DocDetail` 退回本地拷贝表，正例与负例仍绿、**哨兵 `__SHARED_FN__` 变红** —— 证明前两例对「引用 vs 拷贝」零判别力，只有哨兵承重。**已知局限**：`getParseStatusMeta` 的未知码分支仍无直接单测（`DocDetail.test.tsx` 里它被 mock 包了一层，只间接走到），登记为 T12-3 的补测项 → **已闭合（2026-11-17）**：新增 `frontend/src/constants/__tests__/docStatus.test.ts` 7 例（三档 label/color 逐字段、表恰好三档、未知码回退裸 code、大小写敏感两例、空串/带空格不抛错、`PARSED` 不入三域 + 反向对照），前端 **18 files / 145 tests**。**判据订正（2026-11-17）**：本节原写「塞进 `ALL_STATUS` 会让 `isStatusKey('PARSED')` 对三个域都返回 `true`」——**这是错的**。`isStatusKey` 的实现是 `code in STATUS_COLORS`（`theme.ts` 色板 12 键），`ALL_STATUS` 是 `constants/status.ts` 的语义表，**两条独立实现**，并入语义表并不会改色板。真正的污染点是 `getStatusMeta('PARSED')` 命中、`StatusChip` 渲染成绿色「已解析」而非刻意保留的灰色裸码。该偏差由前端变异验证发现：把 `isStatusKey('PARSED')` 那条断言删掉，其余断言照样能抓住污染；反之把 `ALL_STATUS` 的键塞回去，只有 `getStatusMeta === null` 与属性断言变红。**教训**：一条形似严谨的推理把两条独立实现当成了同一条，会误导后来者去加固一条不承重的断言。<br/>**遗留（WARN，不阻塞）**：状态色现在分布在两处——`theme.ts` 的 `STATUS_COLORS`（任务/用例/执行三域，12 键）与 `docStatus.ts` 的 `PARSE_STATUS_META`（解析状态，3 键）。任何"把状态色统一"的诉求都绕不开一个前提：`ALL_STATUS` 是按 code 扁平合并的，文档域的 `PENDING` / `FAILED` 与任务域**同码不同义**（文档「待解析」vs 任务「排队中」），直接合并会让同一个 `PENDING` 在两个页面显示成两种含义。所以真要统一，得先给 `StatusChip` / `getStatusMeta` 补 domain 参数——那是一次契约重构，不是一次搬表 |
| **D-57** | `frontend/src/components/common/`<br/>同步 §6 T12 文件清单、§11.1 汇总 | §6 T12 的涉及文件列了 7 个公共组件：`{DataTable,StatusChip,EmptyState,ErrorBoundary,ConfirmDialog,JsonViewer,PageHeader}.tsx`，语义是「各页面接入统一组件」 | **只交付 3 个，另外 3 个不建**：`StatusChip` / `EmptyState` / `PageHeader` 已交付并被多页复用，`ErrorBoundary` 于 T12-3 补齐；**`DataTable` / `ConfirmDialog` / `JsonViewer` 刻意不建**。理由是三者都没有真正的复用面——8 个页面各自手写 `<Table>`，但列定义、行内操作、选中态语义完全不同（看板有键盘评审与批量选择，文档列表有解析状态与重解析按钮，模板列表左侧列表 + 右侧详情联动）；`<Dialog>` 出现 8 处，但只有 2 处是"确认删除"形态，其余是表单弹窗；JSON 预览只有模板试跑一处 | **抽通用组件的前提是"多处同形"，不是"多处都有"**。把 8 个不同形状的表格塞进一个 `DataTable` 的插槽式 API，会让每个调用点多出 3~5 个必需属性，而收益只是"文件名叫统一组件"。一旦某个页面需要特例，特例开关就会长在组件里，最后得到的是一个比手写更难读的抽象——这是 T12 唯一一处**主动偏离文件清单**，记在这里而不是假装交付 | 若将来出现**第三处**同形表格（同列结构、同操作集），再抽不迟，届时以那三处为样本定义 API。当前口径：**按 §6 的 6 条验收判完成度，不按文件清单数文件**；`grep -c '<Table '` = 8 处是现状而非缺陷。`ErrorBoundary` 属另一类，它是**正确性缺口**（渲染期抛错白屏）而不是重复代码，所以补 |
| **D-58** | `frontend/src/types/testpoint.ts`<br/>`frontend/src/api/testpoint.ts`<br/>`frontend/src/pages/testpoints/TestPointReviewPage.tsx`<br/>承 D-26 / D-28，同步 §6 T12-3 | `D-26` 起 `POST /api/testpoints/extract` 改为**异步**：立即返回 `{taskId, taskNo}`，进度走 `GET /api/tasks/{taskId}/stream`（§8.2 #31） | 前端类型仍留着 T05 同步时代的 `TestPointExtractReport`（含 `unitCount` / `results[]`），页面照旧 `report.results.map(...)`。回执里没有 `results`，`undefined.map` 在**渲染期**抛 `TypeError`，整页落到 `ErrorBoundary` 兜底页。`post<T>` 的 `T` 只是类型断言、不校验响应形状，`tsc --noEmit` 因此 0 错；`vitest` 侧也没有任何用例真的点过一次「开始抽取」，101 例全绿。 | **契约漂移发生在后端那一侧改异步时，前端只改了「拿 taskId 去轮询」的意图、没改类型与渲染**。更隐蔽的是：`TestPointController.java:73` 的返回类型是 `ApiResponse<Map<String, String>>`，编译期完全合法；`api/testpoint.ts` 声明的泛型与它不匹配也不会报错——**TS 的泛型在这里是注释，不是契约**。根本原因不是某一行代码写错，而是「异步化」这件事没有对应的验收动作：§6 T12 的 6 条验收里没有一条会说「点一下抽取按钮」 | 只要用户点「开始抽取」就整页崩，浏览器里表现为「页面渲染出错 / Cannot read properties of undefined (reading 'map')」。**后端其实一直是成功的**：第一次点击时 17 个单元全部 `SUCCESS`、12 条测试点已入库，用户完全看不到——**一个纯前端渲染缺陷把一次成功的后端调用呈现成了「功能坏了」**。**处置**：类型换成 `TestPointExtractAck { taskId, taskNo }` 并删掉两个旧类型；页面保存回执、订阅 `useTaskStream` 显示单元进度，终态失效 `['testpoints']` 查询并给出汇总（`failed > 0` 降级为 warning）；测试 2 例 → 4 例，覆盖「进行中（含任务号）」与「终态（含汇总）」两态。**验收方式定为「缺陷版回退自证」**：把页面 `git checkout` 回缺陷版再跑新用例，必须原样复现同一句报错并全红，恢复后转绿——否则新用例只证明了「现在不崩」，没证明「它抓得住崩」。同时把 `api/testpoint.ts` 里「T05 阶段是同步的…不要在这里加客户端轮询」的过期 JSDoc 改写成异步契约，**过期的注释比没有注释更危险**：下一个人会照着它去删掉轮询 |
| **D-59** | `backend/src/main/java/com/aittest/export/service/JunitRefWriter.java`（新建）<br/>`backend/src/main/java/com/aittest/testcase/domain/TestCase.java`（在 `contentHash` 后加 `junitRef`）<br/>`backend/src/main/java/com/aittest/export/controller/ExportController.java`<br/>`backend/src/main/resources/db/migration/V7__execution_task_ref.sql` | 执行结果导入按 JUnit 报告里的类名 `GeneratedCase_NNN` 反查用例，隐含假设是「序号可以从当前查询结果重算」——即 `JUnitNaming.simpleClassName(seq)` 的 `seq` 取「查询结果第 N 行」 | 在 `test_case` 新增 `junit_ref VARCHAR(64)`，**在导出那一刻**把「行号 → 用例」固化下来：`ExportController` 里 `junitExportService.write(snapshot)` 之后调 `junitRefWriter.persist(snapshot)`，导入时按 `(task_id, junit_ref)` 反查。同一任务**只保留最近一次导出**的编号：`persist` 先 `clearJunitRef(taskId)` 再按 500 条一批 `markJunitRef` | `seq` 是「查询结果第 N 行」，而导出之后用例可能被新增、被评审改状态（只有 `ACCEPTED` 才进导出），下一次导出时行号会整体错位。若导入端重算行号，**映射率依然是 100%**——它会把 `GeneratedCase_007` 静默映射到另一条用例上，比映射失败危险得多（失败是可见的，错位不可见）。固化编号把「不可见错位」换成了「可见的映射率下降」 | **trade-off 必须写清**：`junit_ref` 的语义是「**最近一次**导出」，不是「这一次导出」。重新导出后拿旧 `junit.zip` 的结果文件来导入，会**全部映射不上（映射率 0，可见失败）**，而不是错位。若要「一个批次永远对应自己那份 zip」，需在 import 时把当时的 `junit_ref` 快照进 `execution_result`（未做，登记为后续项）。**persist 的顺序也不能反**：先 `write(zip)` 后 `persist(junit_ref)`——反序时 write 失败会留下「库里编号已更新、用户没拿到 zip」，用户拿旧 zip 导入就是静默错位；正序失败则是映射率 0，可见 |
| **D-60** | `backend/src/main/resources/db/migration/V7__execution_task_ref.sql`<br/>`backend/src/main/java/com/aittest/execution/`（mapper / service / dto 全链）<br/>`frontend/src/pages/execution/{ExecutionList,ExecutionDetail}.tsx` | §4 的 `execution_run` 只有「批次号 / 名称 / 来源类型 / 文件名 / 计数 / 耗时」，**没有 `task_id`**——导入一份结果文件只需要文件本身，任务归属不在设计范围内 | V7 补 `execution_run.task_id BIGINT NULL` + 索引 + 外键 `fk_execution_run_task ... ON DELETE SET NULL`；`POST /api/executions/import` 增加可选 `taskId`，`POST /api/executions/{id}/remap` 依赖它 | 没有 `task_id` 时「这批属于哪个任务」无法回答，重跑映射也无从进行（映射必须限定在同一任务的用例集合内）。设计阶段把执行结果当成「独立于任务的外部事实」，这在只做统计时成立，一旦要做映射就不成立了 | **V7 之前的历史批次 `task_id` 恒为 NULL**，与「任务被删导致 SET NULL」是**两种成因、同一个表象**，所以前端文案不能说「任务已删除」——那是断言一件无法证明的事，只能用中性「未关联」加 tooltip 说明两种可能。**选 `ON DELETE SET NULL` 而非 `CASCADE`**：执行结果是外部跑出来的事实、不属于任务，删任务不该抹掉执行历史（与 `execution_result.case_id` 同口径）。SQL 注释里「为什么不能用 `seq_no` / `title` / `content_hash` 代替 `junit_ref`」的三条理由也一并写在迁移头，避免下一个人再推一遍 |
| **D-61** | `backend/src/main/resources/db/migration/V2__dict_and_config.sql:75`（注释）<br/>`backend/src/main/java/com/aittest/execution/service/FailureTriageRules.java`（实际规则表） | V2 种子数据注释写的是「规则归因覆盖：`TimeoutException`/TIMEOUT、`AssertionError`/ASSERTION、**NPE/ClassNotFound/ENV**、HTTP 4xx-5xx/DEPENDENCY…」 | 实际规则表：`ClassNotFoundException` / `NoClassDefFoundError` → **DEPENDENCY**（类或依赖缺失）；NPE **不在** ENV 里，落 **UNKNOWN**；`java.util.concurrent.TimeoutException` → TIMEOUT，而 `java.net.SocketTimeoutException` → **ENV** | 注释把「看起来像环境问题」直接当成了「环境问题」：NPE 是代码缺陷，类加载失败是依赖缺失，两者的排查动作完全不同（改代码 vs 补依赖）。同理两个 `TimeoutException` 同名不同义，按子串匹配会把它们永久混在一起（详见 `FailureTriageRules` 类注释里的两个反例） | 注释**改不了**：V2 已 apply，Flyway `validate-on-migrate=true` 把 checksum 锁死，改内容或改文件名都会让应用起不来。只能以 `FailureTriageRules` 的规则表为准并在此登记。**由此定一条规矩：迁移文件一旦 apply 就只读**，别把会过期的说明钉进不可变文件——规则写在代码里，迁移只写种子数据 |
| **D-62** | `backend/src/main/java/com/aittest/common/PageResult.java`<br/>`backend/src/main/java/com/aittest/config/JacksonConfig.java:73-74`<br/>`frontend/src/types/common.ts`（`total: number`）<br/>`frontend/src/pages/{cases/CaseBoard,docs/DocList,tasks/TaskList}.tsx`、`pages/testpoints/{TestPointPicker,TestPointReviewPage}.tsx` | §4.1 统一分页出参 `records/total/page/size/totalPages/hasNext`；`JacksonConfig` 为 `Long` / `long` 全局注册 `ToStringSerializer`，目的是**防止 Snowflake ID 超出 JS `Number.MAX_SAFE_INTEGER` 静默丢精度** | `PageResult.total` 是 `long`，被全局规则命中 → 实际输出 `"total":"1"`；而同一响应里的 `page` / `size` / `totalPages` 是 `int`、不受影响 → **同一个分页体自相矛盾**。前端 `types/common.ts` 声明 `total: number`，五个页面 `data?.total ?? 0` 直接塞进 MUI `TablePagination.count`，靠 JS 隐式转换"看起来还能用"；一旦有人 `.toFixed()`、字符串比较或 `total === 0` 就静默错 | 全局规则按「`Long`」一刀切，而它真正要保护的是**标识**、不是**计数**。计数永远到不了 2^53，却被同一条规则改成了字符串；声明与运行时从第一天就不一致，只是没有消费者做过能暴露它的运算 | 已修：`PageResult.total` 加**字段级** `@JsonSerialize` 覆盖全局注册（字段级注解优先于 `SimpleModule.addSerializer`），字段仍保留 `long`（改成 `int` 会引入 `(int) page.getTotal()` 的截断点）。**实现上踩了一个只有序列化时才炸的坑**：`NumberSerializers.LongSerializer` 没有无参构造，而 `@JsonSerialize(using = ...)` 走 `ClassUtil.createInstance`、只认无参构造，直接抛 `InvalidDefinitionException`；改为 `PageResult` 内嵌 `LongNumberSerializer extends JsonSerializer<Number>`。验收测试**同时断言两件事**：`total` 是 number 且等于 1、`records[0].id` 仍是 `"2119378105463029765"` 形态的字符串——只测前者会诱使后来者去删 `JacksonConfig:73-74` 那两行，那才是灾难。**口径定为「ID 走 String、计数走 Number」**；`durationMs` 按既有裁决保持 string，不在本条范围内 |
| **D-63** | `backend/src/main/java/com/aittest/common/enums/FailureCategoryCode.java`（由 `FailureCategory` 改名）<br/>`backend/src/main/java/com/aittest/system/domain/FailureCategory.java`（字典实体，先占用该简单类名） | 归因分类枚举，用于规则判定与出参 | **编译通过、325 条单测全绿，但服务起不来**：<br/>`The alias 'FailureCategory' is already mapped to the value 'com.aittest.system.domain.FailureCategory'`。MyBatis-Plus 自动配置把基础包下类型的**简单类名**注册成别名，字典表实体已占用；后果不止启动失败——即便侥幸启动，XML 里 `resultType="FailureCategory"` 也会指向不确定的那个类 | 「简单类名全局唯一」是一条**从未被声明过的隐式约束**：没人规定过它，但框架按它工作。编译期看不到（两个类各自合法）、纯单测也看不到（不起 Spring 上下文就不解析别名），只有真启动容器才炸 | 改名为 `FailureCategoryCode`，行为与签名不变。并对 `com.aittest` 全基础包做了简单类名重名扫描：**202 个主源码文件，0 处重名**（当前唯一冲突就是本条）。教训有两条：① 新增类型前先确认简单类名没被占用，尤其在 `system.domain` 已有一批同名概念实体的情况下；② **「跑过单测」不等于「起得来」**——存在一整类缺陷只能被「起一次 Spring 上下文」发现，§6 的验收必须包含启动，不能只包含 `mvn test` |
| **D-64** | 契约缺口，非实现缺陷：§4.2「分页入参」一行（`page` / `size` / `sort`）<br/>对照实现：`doc/service/DocService#sections`、`execution/service/ExecutionQueryService#results`（`:173`）、`#runs`（`:115`）<br/>同步 §4.2 分页入参说明 | §4.2 写「分页入参：`page` / `size` / `sort`（如 `createdAt,desc`）」，**没有限定 `sort` 在哪些端点生效**，读起来是「所有分页端点都支持排序」 | 这些方法签名收 `PageQuery`、也读进了 `query`，但**没有 `sort` 分支**：`sections` 恒 `seq_no ASC`、`results` 恒 `id ASC`、`runs` 恒 `created_at DESC, id DESC`。传 `?sort=duration,desc` 会**静默无效**：HTTP 200、分页体结构完好、`total` 也对，只有顺序不动 | **这三处的实现各自都是对的，缺的是文档没把范围说清**。<br/>`results` 恒 `id ASC` 是有理由的——同一次 `insertBatch` 的行 `created_at` 完全相同，按时间排序等于按随机顺序，翻页会重复/漏行（`ExecutionQueryService:143-144` 写明）；`runs` 固定"最近在前"也写进了 javadoc（`:74`）；`sections` 的 `seq_no` 升序是文档自然顺序，本身没有别的可排维度。问题在于**这些理由只在 javadoc 里、不在接口契约里**，照 §4.2 写排序 UI 的人拿不到，只会把静默无效当 bug 查 | **本轮不修实现，只把契约写准**：已在 §4.2 列出「`sort` 目前只在 4 个方法生效」的清单并点名这三处已知不生效。**未补的是 `results` 的排序能力**——按耗时/状态排序是真实可能的需求，但当前无页面传 `sort`、补它要新增未测排序路径，收益不明，留待有需求时再做（届时须同时改 `D-64` 此条与 §4.2 清单）。**与 `D-55` 同族**：都属「不抛异常、类型全对、接口 200」的静默错，`D-55` 错在方向，本条错在「根本没排」 |
| **D-65** | `generation/service/TaskItemHandler.java:83-85`（`ItemOutcome` record 无 `retryable` 字段）<br/>`testpoint/service/TestPointExtractService.java:282-289`（`safeExtract` 吞掉异常）<br/>对照 `generation/orchestrator/CaseGenerateOrchestrator.java`（不接 `LlmException`、故意抛给 worker） | `D-45` 的设计意图是「`retryable=false` 的错误不必重试」，读起来是**全局**行为 | `D-45` 修完后**只覆盖 `CASE_GENERATE` 一条链路**：`LlmException` 要先穿过 handler 才能到达 `GenTaskWorker` 的 `catch`，而 `ItemOutcome` 里没有 `retryable` 字段，`TestPointExtractService.safeExtract` 又在 service 层就把异常转成了 `TestPointExtractResult.failed(...)`（它要保住原有点，语义不同）。实测：`TestPointExtractHandler` 全文 **0 次**出现 `LlmException`；全仓 `implements TaskItemHandler` 只有 `CaseGenerateHandler` / `TestPointExtractHandler` 两个实现 → **抽点链路遇到 `retryable=false` 仍会重试满 3 次** | **这不是"修漏了"，是修到边界为止**：把 `retryable` 透传到 `ItemOutcome` 需要改 record 签名 + 两个 handler + 抽取链路的失败语义，改动面从一个 `catch` 扩到抽取全链路，而抽点的 `retryable=false` 场景（如 schema 未配置）本身也会在 `safeExtract` 里被转成"该单元失败"、不影响其它单元。风险在于**读文档的人会以为已经全局生效**——所以必须显式登记，而不是留一句"已修" | **已修（2026-11-18）**。落地路径即原登记的最小路径：给 `ItemOutcome` 加 `Boolean retryable`（可空，`null` 表示"未知/沿用次数上限"）、由两个 handler 各自填，worker 侧 `Boolean.FALSE.equals(outcome.retryable())` 才短路——**不要用基本类型 `boolean`**，否则所有既有 `ItemOutcome.failed(...)` 调用点都会被默认成 `false`，等于把所有失败一次性变成永不重试。修的时候须同时复核 `D-42`（任务级码取首个失败 item，与重试次数无关，不受影响）。**实施结果**：`Boolean retryable` 落在 `ItemOutcome` 末尾，三参 `failed(...)` 委托四参版本传 `null`（13 个既有调用点语义零变化）；`UnitOutcome` / `UnitResult` 同步加该字段，`safeExtract` 的 catch 分支传 `ex.isRetryable()`、成功分支传 `null`；`TestPointExtractHandler` 失败分支透传 `result.retryable()`。**两处刻意不动**：① `TestPointExtractResult` 一行未改——它是 `POST /api/testpoints/extract` 的响应体，加字段是契约变更（D-28 / D-58 同族）；② 错误码仍固定 `E_LLM_UPSTREAM`，schema/parse 真实码透传是另一条独立的债。**SSE 载荷零变化**：`ProgressPublisher.onItemDone` 是逐字段手写 `Map`，不序列化 `ItemOutcome`，前端无需跟改。<br/>**测试**：`mvn test` **346 / 0 / 0 / 7 skipped**（341 起，+5）；反向用例 `failedOutcomeWithoutRetryableStillRetries` 专防"把 `null` 当 `FALSE`"。**变异四格**：删 worker 新 `if` → 只红 `failedOutcomeWithRetryableFalseSkipsRetry`；改 `!Boolean.TRUE.equals(...)` → 红 **5** 例（含 4 个既有重试用例——正是 13 个调用点的真实后果）；`extractUnit` 转发丢字段 → 红 2 例（`isFalse` / `isTrue` 各自失败）；`safeExtract` catch 写死 `TRUE` → 只红 `carriesNonRetryableFlagOutOfExtractUnit`。<br/>**顺带坐实一条口径**：AssertJ 3.25.3 的 `isFalse()` 对 `Boolean null` 抛 `AssertionError: Expecting actual not to be null`（用项目实际依赖版本实测），所以"`null` 与 `FALSE` 被分开"不是口头断言——否则这条防线会是假绿 |
| **D-66** | `generation/service/TestPointExtractHandler.java:116`（失败分支固定 `E_LLM_UPSTREAM`）<br/>`testpoint/service/TestPointExtractService.java`（`safeExtract` 只把 `userFacingMessage(ex)` 写进 `TestPointExtractResult.error`，`ex.getErrorCode()` 到此为止） | §8.1 的错误码表把 `E_LLM_UPSTREAM` / `E_LLM_PARSE_EXHAUSTED` / `E_SCHEMA_INVALID` 分成三种失败；抽点链路对外只出一种 | **已修（2026-12-08）**：`D-65` 让 `retryable` 回来了，但**码回不来**——它在 `safeExtract` 把异常转成结果对象的那一刻就丢了，`retryable` 有 `UnitOutcome`/`UnitResult` 两个载体可走，错误码没有| 与 `D-42`（任务级取首个失败 item 的码）、`D-44`（item 级异常码透传）是**同一族**。三者合起来才完整：`D-42` 让任务级不再恒 `E_INTERNAL`，`D-44` 让 item 级异常码不丢，本条是抽点链路仍把码压平 | 影响**排障粒度**而非功能：`llm_call_log` 里仍能看到原始码（记账装饰器记的是异常本身），但对外的 `gen_task_item.error_code` 与任务级码一律 `E_LLM_UPSTREAM`，"上游 5xx"和"模型输出不合 schema"在页面上长得一样。<br/>**修它必须单独一批**：要同时动 ① `TestPointExtractResult.error` 的语义（现在放的是中文原因，改成码还是加字段牵 `D-28` 的对外契约）、② handler 落码、③ `t06`/`t07` 黑盒脚本里按 `E_LLM_UPSTREAM` 的断言——三者不同步就会出现"后端改了、脚本红、页面文案变成裸码"。**T13 追加 1 条（D-67）**：两条集成测试文件名由 `*IT.java` 改为 `*Test.java`——构建只有 surefire 无 failsafe，`*IT.java` 不进 `mvn test`，照设计命名会形成「文件在、测试没跑」的假绿（比 `@Disabled` 更隐蔽，连 skipped 都不显示）；验收内容逐条对齐 T13 ②⑤，真库实测通过并做两格变异验证。**实施结果（2026-12-08）**：按 A 方案（内部载体，与 D-65 同构）修复——`UnitOutcome`/`UnitResult` 加 `String errorCode`（末尾字段），`safeExtract` catch 传 `ex.getErrorCode().name()`（null 兜底 `E_LLM_UPSTREAM`、成功路径传 null），`TestPointExtractHandler` 用 `result.errorCode()` 落库（空码兜底）。**完全不碰 `TestPointExtractResult`（HTTP 响应体），零契约变更、零前端联动**。新增 4 例（service 2 + handler 2），全量 **41 类 / 356 例 / 0 error / 0 failure / 10 skipped**。**变异两格**：handler 写死码 → `executePropagatesErrorCodeFromUnitResult` 红在 `expected E_SCHEMA_INVALID but was E_LLM_UPSTREAM`；service 写死码 → 两条 service 测试同红；均还原 md5 一致。**旧顾虑证伪**：仓库已无任何 `t06*.py`/`t07*.py` 黑盒脚本（历史临时脚本早已清理），"牵动黑盒断言"在登记时成立、现已不成立。 |

| **D-67** | `test/api/ApiSmokeTest.java`<br/>`test/api/TimezoneTest.java`<br/>`test/resources/{application-test.yml,fixtures/*}`<br/>对照 `backend/pom.xml`（只有 maven-surefire-plugin，无 failsafe） | §6 T13 验收②⑤ 要求交付 `ApiSmokeIT.java` / `TimezoneIT.java` | **已交付（2026-12-08），文件名由 `*IT.java` 改为 `*Test.java`**：surefire 的默认 include 只收 `**/Test*.java` / `**/*Test.java` / `**/*Tests.java` / `**/*TestCase.java`，**不匹配 `*IT.java`**；照设计文件名建两个 IT，会出现「文件在、`mvn test` 全绿、但一行没跑」——比 `@Disabled` 更隐蔽的假绿（`@Disabled` 至少在报告里显示 skipped，`*IT.java` 连被发现的资格都没有）。改名为 `*Test.java` 后两者被 surefire 正常发现执行 | 偏离的只是**文件名**，验收内容与 T13 ②⑤ 逐条对齐：`ApiSmokeTest` 七步全链路断言关键数值；`TimezoneTest` DB 侧枚举所有 `DataSource` bean 裸连接断言、JVM 侧切 Asia/Shanghai 验审计字段仍 UTC；两者均 `@Tag("mysql")` + `@EnabledIfEnvironmentVariable` 开关，跳过打 WARN 不静默；**不切 H2**（T13 ⑥） | 两条均为 MySQL-only，未设 `IT_DB_PASSWORD` 时整类跳过并打 WARN，CI 默认绿但报告里可见 skipped 原因。真库实测：`ApiSmokeTest` 七步全过（上传 3 接口→抽点 5 点→生成 9 用例→评审→导出→导入 3/1/1/1→指标 acceptRate=1.0），数据按 docId/taskId 清理零残留；`TimezoneTest` DB 侧 `session.time_zone=+00:00 skew=0s`、JVM 侧 skew=0s。**变异验证两格**：审计填充换无 Zone `now()` → JVM 侧红；URL 摘 `forceConnectionTimeZoneToSession` → DB 侧红且 `[TZ-GUARD]` 同步亮；两次均还原且 md5 一致。后端 **41 类 / 352 例 / 0 error / 0 failure / 10 skipped**（+2 类 +3 例，跳过 7→10 即两条 IT 的 3 例默认跳过）
| **D-68** | `application.yml:26-29`（`spring.config.import` 载入 `.env`）<br/>`application-prod.yml`（`password: ${DB_PASSWORD}` 无默认值）<br/>新增 `config/ProdCredentialGuard.java` + `META-INF/spring.factories` | §6 T14 要求 `application-prod.yml`「无 `DB_PASSWORD` 必须启动失败」 | **已修（2026-12-09），但不是靠 yml**：先按最直觉的写法把 prod 的 `password` 改成 `${DB_PASSWORD}`（不给默认值），实测 `env -u DB_PASSWORD -u AUTH_TOKEN_SECRET SPRING_PROFILES_ACTIVE=prod mvn spring-boot:run` **照样启动成功**——公共配置里的 `spring.config.import: optional:file:./.env` 把密码从 `.env` 补了回来，占位符根本没机会失败。改为 `EnvironmentPostProcessor`（`ProdCredentialGuard`）：只认 OS 环境变量与 `-D` 系统属性，**不认 `.env` 载入的配置属性**，缺项直接抛异常并点名缺的是哪一个 | 「占位符不给默认值」这条闸门的前提是**没人给它兜底**；而本项目为了让「克隆即跑」成立，把 `.env` 的导入写在了公共配置里，等于给所有 profile 都装了一根旁路。这类缺陷的特征是**验收在开发机上永远绿**（`.env` 一直在），只有在没有 `.env` 的部署机上才红，而那时红的是"连不上库"这种二手症状，不是"配置缺了"这个根因 | 新增 1 个类 + 1 个 `spring.factories` + 5 例单测（非 prod 放行 / 缺一项拒绝且点名 / 空白值等同未配 / 齐全放行 / `dev,prod` 多 profile 仍校验）。**语义定调**：prod 的凭据只来自部署环境注入，`.env` 是本地开发物、已被 gitignore，部署机上不该存在。`${DB_PASSWORD}` 无默认值仍保留作为第二道闸门（`java -jar` 且无 `.env` 时由 Spring 先报占位符错误）。后端 **43 类 / 363 例 / 0 error / 0 failure / 12 skipped** |
| **D-69** | `docs/04-interview-notes.md` → **`docs/04-design-notes.md`**<br/>同步 §2.2 目录树、§6 T14 ④、README 文档索引 | §2.2 目录树与 §6 T14 ④ 都写 `04-interview-notes.md`，措辞是「四大难点的**口述稿**」 | **改名为 `04-design-notes.md`，标题与措辞统一为「设计决策 / 取舍与量化」**。内容结构一字未减：四大难点各一节，仍是「问题→方案→取舍→量化结果」四段式，量化数字与出处全部保留 | 仓库**对外公开**，产物命名与措辞必须与它的实际用途一致——这份文档的读者是**读代码的人**（要回答"为什么这么设计、代价是什么"），不是听汇报的人。「口述稿」这个词把它包装成了一份**对外陈述材料**，而它实际承担的是设计文档职责：与 §1.1 同一层内容、只是视角不同（§1.1 说"是什么"，本文说"为什么"）。命名与内容对不上，读的人会按错误的预期打开它 | §2.2 目录树、§6 T14 ④ 已同步改名，并把验收口径收紧为「每节须有可复核的量化数字与出处」；README 文档索引已加该条目。**这条不是"多写了一篇文档"，是"文件名与定位不一致"** |
| **D-70** | `backend/src/main/resources/mapper/MetricsMapper.xml`（`selectQuality` 的 `firstPassCount`）<br/>新增 `QualityFirstPassMysqlTest`<br/>同步 §8.3、`docs/02-api.md` §3.10 | §8.3 把首次通过率定义为 `count(item.attempts=1 and status=SUCCESS) / total_items`。`GenTaskWorker#completeItem` 成功时写的是 `attempts = item.attempts + 1`，所以 `attempts=1` 本来**准确**表示"一次就成" | **交付 `#28 retry` 之后这个等式不再成立**：重投把 item 的 `attempts` 归零，第二轮第一次尝试成功又写回 `attempts=1`，于是一个实际跑了 5 次才成功的 item 会被记成"首次通过"。处置：给 `firstPassCount` 加 `AND gt.retry_round = 0`，**`totalItems` 与 `successCount` 不动**——被重投过的任务仍要进分母、最终成功仍算生成成功，只有"首次通过"这一项必须排除它们 | 这是**新功能污染既有指标**，不是原有缺陷：retry 之前 `attempts` 与"尝试次数"严格等价，是重投打破了它。选任务级判据而不是给 `gen_task_item` 加"是否被重投过"的列，是因为**代价与收益不成比例**——为次级指标改表结构 + 迁移，而 `retry_round` 现成可用。代价是同任务里第一轮就成功的子项也被一起排除，**刻意偏保守**：宁可少算首次通过，也不多算 | 用**同构对照组**锁住：两个任务 item 组成完全相同，唯一差别是 `retry_round`，断言分子 2→0 而**分母与成功数不变**——后两列不变才是"只改了分子"的证明，否则区分不出"排除分子"与"整行被过滤"。变异一格：删掉 `retry_round=0` → 只红该条（`expected 0 but was 2`），`MetricsServiceTest` 10 例照绿，**正好坐实"mock 掉 mapper 的测试看不见 SQL"** |

| **D-71** | `backend/src/main/java/com/aittest/testpoint/service/TestPointService.java`（`mergeExtraction`）<br/>`backend/src/main/java/com/aittest/testpoint/domain/TestPointHasher.java`<br/>`backend/src/main/resources/db/migration/V1__schema.sql:125`（`uk_test_point_doc_hash`） | `content_hash = sha256(docId \0 title \0 category)`，**不含 `source_ref`**，唯一键 `uk_test_point_doc_hash (doc_id, content_hash)`——不同接口抽出的同名同分类测试点被判成同一个点；真实模型输出里"参数校验失败""创建成功"这类标题极常见，**跨接口碰撞不是理论问题** | **已止血（`9dff5ce`）**：并发撞键只跳过该条、继续处理剩余 draft，不再整单元回滚；**语义未修** | 改哈希组成要配 Flyway 迁移 + 重建唯一索引 + 全量数据回填，属**产品口径变更**而非缺陷修复；给 mock 标题加接口标识只会让测试看不见这个缺陷。**详见 `docs/04-design-notes.md` §7** | 止血由确定性 A/B 探针（真 MySQL 未提交插入 → 行锁 → `commit()` → 真 1062）验证；**语义修复未做、未验证**（修复后两轮全量里撞键分支命中 0 次，全量绿零证明力） |

**D-11 的自查命令**（新增/修改 §8.8 后跑一次，确认 **22** 个键一个不漏）：

```bash
# 必须先滤掉注释行，否则会多出一个 ENV——
# 那是 application.yml 第 3 行注释里讲解 ${ENV:默认值} 写法时出现的字面量，不是真占位符
grep -v '^\s*#' backend/src/main/resources/application.yml \
  | grep -oE '\$\{[A-Z_]+' | sed 's/\${//' | sort -u
```

当前期望输出 **22** 个键（T02 新增 `AUTH_*` 2 个与 `EXPORT_*` 4 个，T03 新增 `STORAGE_DIR` 1 个）：
`AI_API_KEY AI_BASE_URL AI_MODEL AI_PROVIDER AI_TEMPERATURE_GENERATE AI_TEMPERATURE_REPAIR AI_TEMPERATURE_TESTPOINT AI_TIMEOUT_SECONDS AUTH_TOKEN_SECRET AUTH_TOKEN_TTL_HOURS DB_HOST DB_NAME DB_PASSWORD DB_PORT DB_USERNAME EXPORT_JUNIT_PACKAGE EXPORT_JUNIT_TIMEOUT_SECONDS EXPORT_MAX_ROWS EXPORT_TEMP_DIR SERVER_PORT SPRING_PROFILES_ACTIVE STORAGE_DIR`

> 对照表现在 **17 行覆盖 22 个键**（`AI_TEMPERATURE_*` 三键合一行、`DB_HOST/PORT/NAME/USERNAME` 四键合一行）。**加 `STORAGE_DIR` 时又验证了一次这张表的用途**：实现里先有了 `storage.dir: ${STORAGE_DIR:uploads}`，表里却没有——这类漏项不会报错，只会在下一个人配 `.env` 时被无声忽略。

### 11.2 一条与指令不符的说明（必须留痕）

指令要求补写全局约定"**所有表**均有 `created_at`"。核对实际 DDL 后**并非如此**，因此 §3.2.1 按事实写成三档，而不是一句"所有表都有"：

> **处置已确认**：项目负责人已同意按三档口径执行，字典表（`reject_reason` / `failure_category`）**保持不加时间戳**。此条不再是待决项，留档原因仅为说明"为什么不照字面执行"。

| 事实 | 张数 | 说明 |
|---|---|---|
| 有 `created_at` + 有 `updated_at` | 9 | 可变业务表 |
| 有 `created_at` + **无** `updated_at` | 6 | 只追加表（`doc_section` `api_operation` `case_review` `llm_call_log` `execution_result` `metric_snapshot`）——不设 `updated_at` 是**在表结构上承诺不可变** |
| **无** `created_at`、**无** `updated_at` | 2 | 静态字典表（`reject_reason` `failure_category`），随 Flyway 发版，不随时间演化 |

合计 17 张，与 §0「17 张表（15 业务 + 2 字典）」一致。若后续 T02 给字典表补了时间戳，请回来同步本表与 §3.2.1。

### 11.3 追加本节的纪律

1. 只在**任务验收通过后**追加，不预先写"计划中的偏差"。
   **唯一例外——「开放项」**：当**文档新增或收紧了要求、而已交付的实现未满足**时，必须**立即**登记，并在「影响范围」首词标 **未闭合**（D-21 即此例）。理由：这不是"计划中的偏差"，而是**已实测的不一致**；而文档一旦写下要求却不登记，"文档写 A、代码是 B"就没人仲裁了——按本节开头那句话，读者会「以文档为准并视为 bug」，也就是**读到一条读起来像已满足的要求**，比不写更危险。开放项修好后照第 5 条追加"已于 X 修复"，编号不回收。
2. 每条必须能被一条命令验证（`grep` 表名/字段名/版本号即可），不写无法验证的模糊描述。
3. 「原因」必须回答"如果不这么做会怎样"，而不是复述"做了什么"。
4. 偏差若推翻了原设计的**结论**（而不只是细节），要同时回改对应章节正文，并在本节标注 `→ 已回改 §x.y`。
5. 本节只增不改：已发生的偏差不因后来修好而删除，只在「影响范围」追加"已于 X 修复"。
6. **追加/修改本节任一条后，必须去 §12 验收依赖索引搜一遍依赖对象名**（如 `D-16`）：偏差记录的结论一旦变了，挂在它上面的验收条目可能变成"测了个不成立的前提"，而那种失败**不会红**。

---

## 12. 验收依赖索引

> **为什么单开一节**：验收条目写的是"要看到什么"，但很多条目背后压着一个**没有写进条目的前提**——某个口径、某个偏差记录、某个配置。前提一旦被人"顺手改好"，条目就会**以错误的方式变绿**（或红得莫名其妙，修的人去改测试而不是改实现）。这一节把隐性依赖显式登记：**改 §11 的某条、或改 §8 的某个口径之前，先查这张表，看会牵连哪些验收条目。**
>
> **依赖方式只有三个取值**，不要自创：
> - **约束**：条目本身是"不许那么做"，依赖对象就是那条约束的出处。
> - **口径**：条目的期望值/字段定义抄自依赖对象，对象改了口径，期望值必须同步改，否则断言是错的。
> - **前置条件**：依赖对象不成立时，该条目**测不到它说要测的东西**（最危险的一类——它不会红，只会测了别的）。

| 任务号 | 验收条目（摘要） | 依赖对象 | 依赖方式 | 若依赖对象失效的后果 |
|---|---|---|---|---|
| T01 | ② 建出 17 张表（15 业务 + 2 字典） | §3.1 ER、§11.2 三档表分类 | 口径 | 张数与文档不符时，后续 13 个任务全按错的表结构写代码。**注意**：数字 17 有两个来源（ER 图 / `V1__schema.sql`），改一处不改另一处就先红在 T01 ②，而不是红在真正错的地方 |
| T01 | ③ `GET /api/health` 返回 `{code:0}` | §8.1 响应体（`data` 必须始终存在） | 口径 | `data` 被改成 `NON_NULL` 后 `code:0` 仍成立，但前端 `data.xxx` 抛 `TypeError`。本条**测不出**这个回归，只能靠 §8.1 的约定与 T02 ④ 兜 |
| T02 | ① 三个 ★ 文件保留 T01 已有行为 | T01 交付物 | 前置条件 | 覆盖式重写后 T01 的 `X-Trace-Id` 回写静默消失，而 T02 自己的条目全绿 |
| T02 | ⑤ Long 型 ID 序列化为字符串 | §8.2 主键约定 | 口径 | 去掉 `ToStringSerializer` 后前端 `typeof id === 'string'` 立刻红，属**可发现**；但如果同时改了前端 TS 类型为 `number`，两侧一起错、一起绿 |
| T02 | ⑧ 字典与公开配置在鉴权白名单内 | §11.1 D-15（字典归属 `system`） | 约束 | 白名单漏登记 → 登录页拿不到字典 → 页面空白，且日志只有 `40101`，排查方向会先怀疑 token |
| T02 | ⑨ 12 个枚举 `code()` 与 DDL 取值一一对应 | §11.1 D-14（枚举单一真源） | 约束 | 在业务包内另建同义枚举后，本条仍能通过（它只数 `common/enums`），而 `42002` 会在某些入口失效 |
| T03 | ③ 非白名单扩展名返回 `42002` | §11.1 D-14（`DocType` 扩展名白名单） | 约束 | `DocService` 里再写一份 if-else → 两处白名单漂移，扩展名放行的入口不一致 |
| T03 | ⑤ 同 `file_hash` 命中缓存返回 `reused:true` | §3.2.2 ①（`file_hash <> ''`） | 约束 | 去掉 `<> ''` 后空 hash 行互相命中，恢复逻辑把 A 的内容覆盖到 B 上**且不报错**；条目本身仍绿 |
| T03 | ⑦ 软删后重传：`docId`/`doc_no` 不变、子表覆盖不追加 | §3.2.2 与 §4.2.1 四态去重矩阵 | 口径 | 若把 `PENDING` 纳入"可重复解析"，两个并发请求会互相删掉对方的子行；本条不覆盖 `PENDING`，靠 §4.2.1 的矩阵约束 |
| T03 | ⑧ 会话时区由 DB 侧自证（禁断言 `created_at`） | §3.2.1.1 两个时间来源、§11.1 D-16 | 前置条件 | **这是本节存在的典型理由**：改成断言 `created_at` 后，会话漂成 `+08` 依然绿（因为 `created_at` 由 JVM 时钟写入），护栏名存实亡 |
| T03 | 上传落盘到 `storage.dir`（`STORAGE_DIR`） | §8.8 ① 第 ③ 条、§11.1 D-21（**已落实**） | 前置条件 | `.env` 写成 `STORAGE_DIR=` 时 Spring 绑出**空串**、**不**回落到 `:uploads`，`Path.of("")` 等于工作目录**且不抛异常**，文件静默落到 `backend/docs/…`；纯空白串则抛 `InvalidPathException`（**不是** `IOException`）→ `50000`。上传与解析全程成功，**没有任何条目会红**。已在 `StorageProperties.setDir` 兜住，判据：空值/空白值启动后首次落盘日志仍为 `…/uploads` |
| T03 | `storage_path` 的相对路径语义与双模式读取 | §3.2 `doc_source` 行、§11.1 D-22 | 口径 | 若有人"顺手"把绝对路径写回去（手写 SQL、脚本导入、旧代码残留），本机能跑、换机器全失效，**且上传/解析/列表全部正常**，只有换机器重解析才暴露 |
| T03 | 复用分支的文件自愈与脏路径降级 | §11.1 D-23 | 前置条件 | 去掉自愈后"行在、字节丢"永久不可恢复：重传只得 `reused:true`，只有主动重解析才报错；去掉脏值降级后 `InvalidPathException` 落 `50000` 并带英文文案 |
| T03 | 重解析直接读磁盘原始文件（不要求用户重传） | §11.1 D-19（`storage.dir` 持久落盘目录） | 前置条件 | 落在 `java.io.tmpdir` 时，机器重启或系统清理任务跑过一次后重解析**永久失败**，现象是「文件不存在」——会被当成代码 bug 查很久，而上传与首次解析**全程正常**，没有任何条目会红 |
| T03 | ⑨ `TimezoneGuard` 启动自检 | §3.2.1.1 两条护栏、T14 ⑧（日志级别） | 前置条件 | 日志级别被调到 `error` 后 WARN 被吞，"有时区自检"退化为"有个类叫 TimezoneGuard"，且**没有任何条目会红** |
| T04 | ② `api_key` 支持 `${ENV}` 占位、代码零写死 | §8.8 ② 键名 ↔ 占位符对照表 | 前置条件 | 新增配置项忘记登记对照表 → 缺省值静默生效（如 `AI_MODEL` 空串），`llm_call_log.model` 与 `model_price.model` 关联不上，**成本恒为 0 且分不清"算对了"还是"没算"** |
| T04 | ⑦⑧ 每次调用（含异常）恰好 1 条台账、重试 `attempt_no` 递增 | §11.1 D-10（`LoggingLlmProvider` 装饰器） | 约束 | 记账逻辑漏到 T07 编排层后，mock 与真实 provider 各写一遍、口径分叉；T11 ③ "成本与台账求和完全相等"随即失去意义 |
| T04 | ③④ 四类坏输出修完仍过 schema；失败必须带字段路径 | `structured/JsonRepairer` + `StructuredOutputParser`（§8.3 解析失败率口径） | 口径 | 修复器若对**已配平**的 JSON 也跑"截断补全"，会把尾字段切掉而输出**依然合法**、依然能解析，只是静默少字段——本项实测抓到过一次（`failure_triage` 的 `reason` 消失，schema 报"未找到所需属性"）。这是"半个用例被当成完整用例入库"的成因，且**没有任何异常会抛** |
| T04 | ⑥ 缺变量一次列全、且值不二次展开 | `prompt/PromptRenderer`（单趟 `appendReplacement` + `quoteReplacement`） | 约束 | 退回 `String.replace` 循环替换后：① 缺一个变量只报第一个，用户要试 4 次才能填完；② 变量值里出现 `{{x}}` 会被二次展开、出现 `$`/`\` 会被当成组引用，渲染结果与模板作者看到的不是一回事 |
| T04 | 新增 `POST /api/prompt-templates/{id}/preview` 试跑端点 | §11.1 **D-24**、§4.2 端点表 | 口径 | 删掉试跑后，模板质量的三个独立信号（`schemaValid` / `repaired` / `truncated`）只能等 T05 出结果后靠"生成得不好用"反推，届时无法区分是提示词差、模型差、还是解析吃字段 |
| T04 | ⑨ `40004` / `40902` 在本期页面**不可达**，定位是"最后一道网" | §8.1 错误码表、`common/ColumnWhitelist`、§11.1 D-17 | 口径 | **这是本条要防的具体误动作**：发现"没有 HTTP 路径能产出 40004"，很容易顺手删掉 DTO 的 `@Size`/解析器的 `requireFitsColumn` 来"让它可达"。那等于把校验从"进库前、能给出字段名和上限"降级成"进库后、只能靠 1406 猜列名"——用户拿到的修复信息更少，且超长内容已经在事务里跑了一半。`40902` 在本期唯一可达路径是并发新建同版本（`MAX(version)+1` 撞 `uk_prompt_template_code_version`），窗口在毫秒级，验收时用外部行锁把窗口撑开才复现（详见 §11.1 D-25 同批实测记录） |
| T04 | 模型失败的对外码必须是 `50001~50005`，不能是 `50000` | §11.1 **D-25**、`aicore/LlmExceptionHandler` | 前置条件 | 去掉该 advice 后 `LlmException` 落进兜底分支：**HTTP 仍是 200、台账仍记 `E_LLM_UPSTREAM`**，只有用户看到"服务器开小差了"。任何只看台账/只看 HTTP 状态的检查都不会红——实测修复前正是 `50000` |
| T05 | 去重与取代必须分两个时间尺度 | §11.1 **D-26**、`TestPointService#mergeExtraction` / `#supersedeMissing` | 前置条件 | 合回 `applyExtraction` 一个方法后，多单元文档的单元互相踩：第 1 个单元处理完就标掉后面 N-1 个单元的产出，第 2 个再救回来并反手标掉第 1 个的，**ACTIVE 数随机**（实测第二轮 `insertedCount=0` 而 ACTIVE 从 4 掉到 3）。不抛异常、不报错，只有数字悄悄变，且 **N=1 时永远复现不了** |
| T05 | 抽取失败的单元，其原有点必须躲过取代 | §11.1 **D-26**、`TestPointService#keptHashesOfUnit` | 前置条件 | 去掉后一次上游超时就把该单元的测试点整批置 `SUPERSEDED`——**取代的语义是"原文里没有了"，而超时给不出这个确认**。症状是"模型抖一下，评审页上少几条"，且下一轮模型若仍漏抽就永久埋掉 |
| T05 | 失败隔离边界 `safeExtract`：失败收成 `failed(...)` 不抛 | §11.1 **D-27**、`TestPointExtractService` 类注释、`TestPointExtractServiceTest` | 口径 | 去掉 catch 后模型返回一次坏 JSON 就炸掉整篇抽取：响应体只有 `{"retryable":true}`，**前面已落库的单元白干**，用户只看到"请重试"看不出是哪个接口抽挂了。而 `llm_call_log` 里调用都在——**只看台账的检查不会红**（与 D-25 同一种"两套观测对不上"）。本条**必须由单测锁住**（3 条），端到端要起服务连库、回归时最容易被跳过 |
| T05 | 验收脚本必须自清理上一轮产物 | `t05e2e.py` 开头的 cleanup 块、`DocService` 的"命中缓存秒回" | 口径 | `DocService` 对同名同哈希文件**复用 `docId`**，脚本第二轮跑时上一轮的 `test_point`（手补点 `source_ref=''`、幽灵点 `id=900000000000000001`）全串进本轮断言：`GROUP_CONCAT(source_ref)` 冒空前缀、主键撞车、ACTIVE 计数失真。**断言的是历史残留而不是本轮行为**，且失败信息指向完全错误的方向 |
| T05 | ⑦ 抽点与用例生成共用异步引擎 | §9 决策 5 | 前置条件 | 改回同步接口后本条无从验收，且 T06 的 SSE/重试逻辑要写两遍 |
| T06 | ② 8 个并发线程不重复消费同一 item | MySQL 8 行锁 + §11.1 D-18 | 前置条件 | 把这条并发测试迁到 H2 上，H2 的 `SKIP LOCKED` 语义是"失败即静默跳过" → **测不出重复**，永远绿。这是"假绿灯"最贵的一次 |
| T06 | ⑧ 认领条件 `next_run_at <= #{nowUtc}`，SQL 内不求时间 | §3.2.1.1（JVM 时钟与会话时区是两个来源） | 约束 | 改回 `NOW(3)` 后，"写入用会话时区、比较用应用时钟"变成双轨，表现为**任务迟迟不被认领或一次认领过量，日志里看不出来** |
| T06 | ⑨ `next_run_at` 每次写入显式赋值，断言**等于**注入的 `Clock` | §3.2.1「数据库时间」、⑧ | 口径 | 断言写成"接近当前时间"后，双轨下也能通过——与 T03 ⑧ 是同一类"测了个宽松到必然成立的条件" |
| T06 | ⑩ `AuditMetaObjectHandler` 与 `IdGen` 注入同一个 `Clock` bean | §11.1 D-17（`IdGen` 热修） | 前置条件 | `Clock` 只注入给填充器、`IdGen` 仍用 `LocalDateTime.now()`，则 T06 ⑨ 的确定性断言覆盖不到单号生成里的日期前缀 |
| T06 | ①⑦ 抽取端点立即返回 `taskId`，SSE 订阅进度 | §11.1 **D-28**、`D-28`/`D-32`、`t05e2e_async.py`（进行中） | 口径 | 端点若退回同步报告，§6 验收⑦ 无从成立；`t05e2e.py` 的同步断言会以 `KeyError` 红掉，**失败原因指向脚本而非实现** |
| T06 | ② 认领的行锁必须包在事务里 | §11.1 **D-18**、`GenTaskService#claimBatch` 的 `@Transactional`、`GenTaskItemMapper.xml#claimPending` | 约束 | `FOR UPDATE SKIP LOCKED` 的行锁在**语句结束即释放**；漏掉事务注解时两个 worker 会拿到同一批 id，且 H2 上「失败即静默跳过」的方言差异会给出**假绿灯** |
| T06 | ③ SSE 首帧快照 + `?token=` 自验 | §11.1 **D-29**（**已被 D-37 取代**）、**D-37**、`WebMvcConfig.AUTH_WHITELIST`、`GenTaskController#stream` | 前置条件 | 把 stream 路径从白名单摘掉 → 连上就 401，浏览器只报一个无上下文的 `EventSource error`；放整条 `/api/tasks/**` → 创建与取消一起失去鉴权。**两种失效都不会让服务端报错** |
| T06 | ⑤ / D-26 失败单元保全按 `unitRef` 匹配 | §11.1 **D-30** / **D-31**、`V5__gen_task_item_unit_ref.sql`、`TestPointService#keptHashesOfUnitRef` | 前置条件 | 曾把两个 FK 传 null 导致保全集合恒为空 → 一次模型超时就静默把该单元的活动测试点整批置 `SUPERSEDED`；去重与取代的时间尺度再次被混淆 |
| T06 | ⑧⑨⑩ 时间参数化与 `Clock` 注入 | §11.1 **D-33**（**代码已落地、独立复验待补**）、§3.2.1.1 两个时间来源 | 前置条件 | 改前 `nowUtc` 硬取 `LocalDateTime.now(ZoneOffset.UTC)`、无 `Clock` bean，只验"SQL 里没有 `NOW()`"会绿而"同源"没被测到——**这条判据仍成立，是把 `Clock` 注入当成必做项的理由**；改后已有唯一 `Clock` bean、`now(clock)` 18 处 / 10 文件，`next_run_at` 断言为 `FIXED_NOW.plusSeconds(2)` 等值。独立 QA 复验未回，不写「已闭合」 |
| T06 | ② 建任务子项插入的单一事务边界 + 有界重试（D-34） | §11.1 **D-34**、`GenTaskService#insertItems` 的 `TransactionTemplate`、`GenTaskItemMapper#selectTaskIdsByItemIds` | 约束 | `insert` 逐条 autocommit（60 个提交点）与 `claimBatch` 的 `UPDATE ... 子查询` 锁序交叉 → InnoDB 死锁兜成 50000（修复前 30 次建任务 2 次失败）。用 self-invocation 的 `@Transactional` 不生效，必须走 `TransactionTemplate`/代理 |
| T06 | ③ 无 token / 鉴权失败的错误响应不能退化成 500 空 body（D-35） | §11.1 **D-35**（**已闭合**）、**D-37**、`SseErrorResponder`、`GenTaskControllerStreamAuthTest`（9 例） | 前置条件 | 浏览器 `EventSource` 发 `Accept: text/event-stream`，异常响应用 `@RestControllerAdvice` 吐 JSON 会内容协商失败 → **500 空 body**；`curl`（`Accept: */*`）看不到，只有真实浏览器/真容器能复现。修后改走 `200` + `event: error` |
| T06 | ⑤ 多 worker 并发写 `test_point` 的死锁由 `attempts` 吸收（D-36） | §11.1 **D-36**、`TestPointService` 的 `INSERT INTO test_point` | 口径 | 观测项：修复 D-34 后仍有 3 次死锁落 `INSERT INTO test_point`，由 item 重试吸收、无任务失败。**不写成"已解决"**；若要治需给插入加重试或按 `doc` 串行化 |
| T06 | ③ SSE 鉴权/归属/找不到失败必须以 `200` + `event: error` 表达，前端靠 `data.code` 分支（D-37） | §11.1 **D-37**、`SseErrorResponder#writeError`、`GenTaskController#stream#reject` | 约束 | 改回"抛异常吐 4xx JSON"会重新踩 D-35（`produces=text/event-stream` 下 500 空 body）；前端若按 HTTP 状态码判断，则 `200` 下所有失败都进不了 `onerror`，鉴权过期/无权限/任务不存在三类全部变成"静默无反应" |
| T06 | ③ error 帧载荷必须与 `ApiResponse` 同形（`code/message/data/traceId`），且不发 `id:` 行（D-37） | §11.1 **D-37**、§8.1 统一响应体 | 口径 | 载荷若与 `/api/*` 不同形，前端要为 SSE 错误单写一套解析；若发了 `id:` 行，会污染 `Last-Event-ID` 重连语义（服务端从不发 id 是既有契约，D-37 沿用） |
| T06 | 验收证据与脚本路径 | `t06preflight.py`（8/8）/ `t06smoke.py`（12/12）/ `t06sse.py`（46/46）/ `t05e2e_async.py`（106/106）/ `t06negative.py`（61 PASS/0 FAIL/1 WARN/3 INCONCLUSIVE）/ `t06deadlock_stress.py`（8/8、16/16）<br/>全量单测 **170 / 0 fail / 0 error / 7 skipped** | 口径 | 冒烟只覆盖主链路成功路径；即便有验收实录，`t06negative` 仍有 1 WARN + 3 INCONCLUSIVE，且超时扫描器/认领并发/P95 **仍无实测**，据此写「测试全绿」就是把未验证结论写进文档 |
| T07 | ④ 部分 item 失败时任务终态是 `PARTIAL` 而非 `FAILED` | §3.3 三个核心状态机 | 口径 | 状态机新增状态后本条期望值不同步，就会出现"实现对了、测试红了"或反之 |
| T07 | ③ 三档降级可复现（宽松解析落库 `confidence=0.500`） | §11.1 **D-39**（`confidence` = 解析保真度，非模型自评置信度） | 口径 | 若按 `V1__schema.sql` 的旧列注释理解成"模型自评置信度"，验收会去断言模型输出里的这个字段——而 schema 里根本没有它（`additionalProperties: false`），只能靠 mock 造假数据，真实链路永远拿不到，于是这条**只测了 mock**。更坏的是有人拿它做用例排序或抽检，把"降级标记"当成"质量分" |
| T07 | ⑥ 用例落库的 `steps` 结构 | §11.1 **D-40**（`steps` 有损映射，`data` 恒空串） | 口径 | 断言 `steps[].data` 非空会**永远红**（恒空串是设计）；反过来若为了"让 data 有值"去放宽 `testcase.schema.json`，模型编造的入参会被固化进用例库，且 T10 执行导入会把它当真实数据处理 |
| T07 | ③ 空产出分支（想看 `50006`） | §11.1 **D-41**（`E_LLM_EMPTY` 线上不可达） | 前置条件 | 挂了 `testcase.schema.json`（`minItems: 1`）时空数组**先**被判 `50005`。若把验收写成"造空数组断言 `50006`"，要么永远红、要么先摘掉 schema —— 而摘 schema 就是改契约，`50005` 这道闸门随之失效，此后模型返回任何不合规结构都会被当成功 |
| T07 | ⑦ 任务详情页的**任务级**错误码 | §11.1 **D-42**（任务级 `error_code` 恒 `E_INTERNAL`） | 前置条件 | item 级错误码是对的、任务级是硬编码常量。只看任务级会把"3 个 item 全 `E_PARAM_INVALID`"读成系统故障；更危险的是该断言在**任意**失败场景下都绿（它永远是同一个值），等于没测 |
| T07 | ③ 上游失败分支的 **item 级** `error_code` 必须属 `E_LLM_*` | §11.1 **D-44**（item 级错误码透传） | 口径 | 期望值来自 D-44 的定论：异常路径要保住 `LlmException` 携带的码。若把断言写成"`error_code` 非空"或"等于 `E_INTERNAL`"，这条就退化成**测一个恒成立的常量**——而它恰恰是"上游挂了"与"我们代码崩了"在库里唯一的分辨手段 |
| T07 | ③ 上游失败的 `attempts=3`（退避重试耗尽） | §11.1 **D-45**（`isRetryable()` 已接上短路，**已于 2026-11-17 修复**） | 前置条件 | **本轮实测推翻了本行的原判据**（原写「一旦有人用 `isRetryable()` 短路，这条断言必须同步改」）：`t07degrade.py:613` 那条 `attempts == 3` 走的是 `[[MOCK:upstream-error]]`，而 `MockLlmProvider:86` 抛的是 **`retryable=true`**，短路逻辑**根本不会触发**——D-45 修完这条断言照样绿，**不需要改**。真正的含义要反过来说：**正因为 mock 没有 `retryable=false` 分支，D-45 目前没有任何黑盒覆盖**，只有 `GenTaskWorkerTest` 的一例单测。要给它补黑盒，必须先给 `MockLlmProvider` 加一个新模式（如 `[[MOCK:non-retryable]]`）——在补之前，任何"重试次数"相关的黑盒结论都不能被读成"验证过 D-45" |
| T07 | 验收证据与脚本路径（T07-1） | `t07smoke.py`（24 PASS / 0 FAIL / 0 INCONCLUSIVE）/ `t07upsert.py`（7 PASS / 0 FAIL）/ `t06negative.py`（63 PASS / 0 FAIL / 1 WARN / 3 INCONCLUSIVE）/ `t06preflight.py`（8/8）<br/>全量单测 **176 / 0 fail / 0 error / 7 skipped** | 口径 | 冒烟只覆盖"正常产出"这一条路径：**三档降级（repair 重试 / 宽松解析）、PARTIAL 组合、前端页面均无实测**，据此写"T07 测试全绿"就是把未验证结论写进文档。`t07upsert.py` 补的是 Mockito 单测够不着的真 MySQL 撞键分支（mapper 被 mock 掉时那条分支从未真跑过） |
| T07 | 验收证据与脚本路径（T07-2） | `t07degrade.py`（**60 PASS / 0 FAIL / 0 WARN / 1 INCONCLUSIVE**，退出码 2）/ `t06preflight.py`（GATE 0，8/8）/ `t07smoke.py`（24 PASS）/ `t07upsert.py`（7 PASS）/ `t06negative.py`（**66 PASS / 0 FAIL / 0 WARN / 3 INCONCLUSIVE**）<br/>全量单测 **194 / 0 fail / 0 error / 7 skipped**（T07-1 基线 176，+18 = 三档降级 / few-shot / `LlmException` 透传相关） | 口径 | **1 条 INCONCLUSIVE 是"没验到"，不是"验过了"**：`t07degrade.py` E 段（few-shot 活性探针）判别力不足（D-46），**不得折算成 PASS**；该脚本已不在仓库，判别自 2026-12-08 起由 `FewShotWiringTest` 承担（D-46 已修）；`t06negative` 的 3 条 INCONCLUSIVE 沿用 T06 的确定性单测替代，不因本次复跑而变成"已验证"。另：`SUMMARY` 的 `fail=0` 只说明"没有失败断言"，不说明"能力都验到了" |
| T07 | ③ 三档降级里 few-shot 是否真的接线 | §11.1 **D-46**（few-shot 探针判别力不足） | 口径 | `SUMMARY` 的 `fail=0` 不等于"验过了"；在探针改掉之前，任何"few-shot 已验证"的说法都不成立<br/>**改进方向**：当前探针靠 `prompt_tokens` 增量超阈值判定，而单条素材实测约 36 token、阈值在 p1=774 时是 116，**结构上永远判不出来**。若把 E 段的 INCONCLUSIVE 当通过，等于宣称"few-shot 已验证"——而它恰是 T07-2 的主要产出之一；正确做法是按 D-46 改成 `[[MOCK:schema-invalid]]` 的二值判别（已于 2026-12-08 落地为 `FewShotWiringTest`，见 D-46 实施结果） |
| T08 | 验收证据与脚本路径（T08） | `t08review.py`（**57 PASS / 0 FAIL / 0 INCONCLUSIVE**，退出码 0）<br/>全量单测 **226 / 0 fail / 0 error / 7 skipped**（T07-2 基线 194，+32 = 评审闭环三分支 + 批量 + 快照相关）<br/>`t07smoke.py`（25 PASS）/ `t07upsert.py`（7 PASS）/ `t07degrade.py`（60 PASS / 1 INCONCLUSIVE）/ `t06negative.py`（66 PASS / 3 INCONCLUSIVE）均在**同一 jar**（`c0f19eb`）上复跑 | 口径 | ①~⑤ 全部黑盒验实：三动作落台账 + status 同步、驳回两档错误码（40002 缺码 vs 40001 码不存在且**不落库**）、old/new 快照字段集一致可 diff、批量 `{updated, skipped}` 带中文原因、多次评审只追加。**⑥（A/R/E 快捷键）属前端，未验** |
| T08 | ② 驳回必须选字典原因码，不传返回 `40002` | §8.1 错误码表、§11.1 D-15 | 约束 | 若把驳回原因改成自由文本为主，T11 ② 的"按 code 聚合、未知归 `OTHER`"整条失效 |
| T08 | ⑤ 同一用例多次评审只追加不覆盖 | §3.1 `case_review`（只追加表） | 口径 | 改成"就地更新"后，`old_content/new_content` 的 diff 能力与"当前状态取最后一条"同时崩 |
| T09 | 导出产物落盘到 `EXPORT_TEMP_DIR`（默认 `exports`） | §8.8 ③ 第 ④ 步、§11.1 D-20 | 前置条件 | `exports/` **已补**（D-20），此处登记的是**规则本身**：新增任何写盘目录若不同步进 `.gitignore`，导出/上传功能**照常成功**，只是产物出现在 `git status` 里、被 `git add .` 带进仓库——不会有任何测试变红 |
| T11 | ① 采纳率口径（分母不含 `DRAFT`） | §8.3 指标口径（唯一真源） | 口径 | 两边口径分叉是本章最贵的漂移：文档 4/6、代码 4/10 时，看板"越生成越差"，却不报错 |
| T11 | ⑦ 指标 SQL 在 `ONLY_FULL_GROUP_BY` 下直接可执行 | §8.2 `sql_mode` | 前置条件 | 用 `SET sql_mode=''` 绕过时，开发机绿、策略更严的托管实例报 `1055`；而本条若在关掉 `sql_mode` 的会话里验收，**同样绿**。**本批实证（2026-11-13，`t09t11.py` T11⑦ 会话闸）**：`@@SESSION.sql_mode` = `ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION`，`@@GLOBAL` 与之一致，**全程未做 `SET SESSION sql_mode` 绕过**；`MetricsMapper.xml` 的 11 个 `<select id>` × 2 个 `<if>` 分支 = **22 条 SQL 在同一会话内实跑**，rc=0、均返回结果集、无 `ERROR 1055`。**负例对照**：同一会话执行违规 `GROUP BY`（非聚合列既不进 `GROUP BY` 也不 `ANY_VALUE()`）确实抛 `ERROR 1055 (42000) ... not in GROUP BY clause`——没有这条负例，就分不清「真绿」与「宽松模式下的假绿」 |
| T12 | ④ 表格分页/排序/筛选与后端 `PageQuery` 严格对齐 | §8.1 `PageQuery` 截断（`size>100 → 100`） | 口径 | 前端按"传多少返多少"断言，后端截断到 100 → 前端看起来"少返了"，而 `total` 又是对的 |
| T12 | ② 三态完整、③ 提示统一（含 §6 T12-3 的页面级验收） | §11.1 **D-58**、`POST /api/testpoints/extract` 的异步回执形状（`D-26`/`D-28`） | 前置条件 | 「三态齐全」只保证**加载/错误/空**三种**页面态**画得对，**不保证按钮按下去不崩**——D-58 就是这种盲区：四个页面三态全有、`tsc` 0 错、101 例测试全绿，点一次「开始抽取」照样整页白屏。所以 T12 的验收必须包含**至少一次真实的按钮点击链路**（jsdom 里 mock 掉 `useTaskStream` 也算，但必须从「点按钮」走到「拿到回执、渲染进度」），而不是只验收渲染分支。`post<T>` 的泛型不校验响应，**任何「后端改了返回结构」的变更都必须有一条从前端调用点出发的用例**，否则这类缺陷永远只在用户手里出现 |
| T13 | ⑤(I) 会话被钉住（`@@session.time_zone='+00:00'`） | §3.2.1.1、§11.1 D-16 | 前置条件 | 只断言 `created_at` → 会话侧无人看管（同 T03 ⑧） |
| T13 | ⑤(I)(b) 枚举所有 `DataSource` 且不得用 `JdbcTemplate` | §3.2.1.2（连接池占用） | 前置条件 | 用 `JdbcTemplate` 取连接会把池占满再向自己要连接，30s 后抛 `SQLTransientConnectionException` —— 测试以**与时区无关的异常**红掉，修的人会去查连接池 |
| T13 | ⑤(II) 翻转 JVM 默认时区后 `created_at` 仍是 UTC | `AuditMetaObjectHandler` 的 `ZoneOffset.UTC` | 前置条件 | (I) 与 (II) 只做一条就是"换了个空洞"：(I) 管 DB 侧、(II) 管 JVM 侧，**互不替代** |
| T13 | ⑤(III) 跳过必须 WARN，不许静默 skip | §11.1 D-18 | 约束 | 静默 skip 会让"测试是绿的"变成"根本没跑过"，而 CI 上恰好是它唯一会发生的事 |
| T13 | ⑥ 时区与行锁用例不许切 H2 | §11.1 D-18 | 约束 | H2 缺 `@@session.time_zone` / `UTC_TIMESTAMP(3)`，且 `SKIP LOCKED` 语义不同 → 假绿灯 |
| T14 | ⑥ `prod` profile 缺 `DB_PASSWORD` 必须启动失败 | §11.1 D-09（prod profile 由 T14 交付） | 前置条件 | 加了默认值兜底后本条会红，这是**设计意图**；但若把校验写成"启动打 WARN"，条目形同虚设 |
| T14 | ⑦ 运行手册「手工修数据」一节 | §3.2.1.2、§11.1 D-16 | 约束 | 缺这一节，T13 ⑤ 的覆盖缺口（绕过连接池的写入）就彻底无人承接 |
| T14 | ⑧ `root` 日志级别不得调到 WARN 以上 | T03 ⑨ `TimezoneGuard` | 前置条件 | 级别压掉后自检静默失效，且 T03 ⑨ 仍绿 |
| T14 | ⑨ 运行手册「只能跑真实 MySQL」清单 | §11.1 D-18 | 口径 | 与 T13 ⑥ 同源：代码侧是约束、手册侧是给人看的，漏一处就会有人把并发测试搬回 H2 |
| §9 已知局限 | 业务单号"播种 + 撞键重试"的上限 | §11.1 D-17、§8.2 | 口径 | 上多实例后若不回改 §8.2，单号不保证全局单调、首号必撞一次，而**没有任何验收条目会因多实例而红** |
| T06 | ③ `progress`/`item`/`done` 事件齐全 | §11.1 `D-47`（`done` 帧实际是完整 snapshot，无 `summary`） | 口径 | 照文档写 `summary.totalCases` 恒 `undefined`，把"产出 0 条"当真实结果；`status` 判不出 → 终态判不出 → 前端无限重连 |
| T06 | ③ 同上（`error` 帧） | §11.1 `D-48`（`error` 有两种形状） | 口径 | 单一解析分支有一半读不到文案；"有 `code` 才跳登录"会把执行失败误判成鉴权失败 |
| T07 | T07-3 建 `CASE_GENERATE` 任务 | §11.1 `D-49`（入参多必填 `scene`、无 `templateCode`） | 前置条件 | 请求体缺 `scene` → `40001`，**任务建不出来**，后续 FAILED/PARTIAL/降级断言全部无从谈起 |
| T07 | ⑦ 任务详情页逐 item 耗时与错误码 | §11.1 `D-51`（任务级 VO 无 tokens/cost） | 口径 | 顶部汇总显示空值，被误判成"后端没算成本"，进而去查 T11 的接口 |
| T08 | ⑥ A/R/E 快捷键 + 自动下一条 | §11.1 `D-50`（`PUT` 不是 `PATCH`；`ids` 不是 `caseIds`；只 3 个筛选） | 前置条件 | `PATCH` → 405、`caseIds` → `40002`，评审走不通，快捷键无从验收 |
| T09 | ⑤ 空集/超限返回 `40003` 且**不产生可下载文件** | §8.1 错误码表、`E_EMPTY_RESULT(40003,HttpStatus.OK)`、`http.ts` blob 判别 | 前置条件 | 若按 HTTP 4xx 断言，或前端盲设 `responseType:'blob'` 直接下载，错误 JSON 会被当 xlsx 存下来，「没有产生文件」这条**不会红**（测错对象，同 D-46）；`E_EMPTY_RESULT` 的 `HttpStatus.OK` 被改动则整条口径漂移 |
| T09 | ⑤ 导出端点失败响应真的是 `application/json` | `GlobalExceptionHandler.build()`、`ExportController` **不声明 `produces`**、§11.1 D-35 | 前置条件 | 声明固定二进制 `produces` 后 `@RestControllerAdvice` 吐 JSON 会内容协商失败 → **500 空 body**，前端拿不到 `code`，blob 判别无从谈起；`Accept: */*` 的 curl 复现不出，只有真实 axios 请求能暴露 |
| T09 | ③ JUnit `.java` 真编译且中文 `@DisplayName` 转义正确 | `javax.tools.JavaCompiler` + classpath **方案 A（纯 JDK + 极简 runner + zip 内注解桩）**（`docs/07` §1.5）、`JUnitCompileSupport` | 前置条件 | 只断言「文件已生成 / 文件名合法」在 fat-jar 下恒绿；编译单元清单为空也能「无 ERROR」就是 `0=0` 假绿（故断言 units ≥ 用例数+3、有 `.class` 产出、负例能报 ERROR）。**禁止**只断言文件生成 |
| T09 | ② #36 与 #35 用例条数一致（`statuses` 同源） | §4.2 #35/#36、§11.1 `D-52`（实现增可选 `statuses`） | 口径 | xlsx 默认只导 4 条已采纳、zip 若默认全量会生成含 DRAFT/REJECTED 的 10 个 `.java`；两份产物条数对不上且**不报错**，属于静默口径分叉 |
| T09 | ① 「统计」sheet 与「用例」sheet 同一批快照 | `docs/06` §4.2(4)、`CaseSnapshotBuilder` 单次查询 | 约束 | 二次查库时两次查询之间有人评审，统计行数与明细行数对不上；**不会有任何断言变红**，只有拿到文件的人发现 |
| T11 | ③ 成本严格 `SUM(llm_call_log.cost_micro)`、不现算 | §8.3 1483、`docs/07` §6.6、§11.1 D-10（台账唯一真源）、`docs/06` ⑤-12 | 口径 | 读取侧按 `model_price` 现算会拆成两套口径，现算值≠落库值时「三视角差值 0」必红；且违反 §6 T11 ③ 原样验收标准 |
| T11 | ③ 验收样本含 `cost_micro != 0` 的行 | `docs/06` T11-P0-12 / 4.3(3) fixture 最小集、§11.1 D-46 | 前置条件 | 当前库 158 行台账 `SUM(cost_micro)=0`，不用非 0 fixture 则「差值 0」退化为 `0=0` 假绿，与 D-46 few-shot 探针同型 |
| T11 | ④ 分母 0 比率/单用例成本返回数值 `0` | §8.3 1483/1486、`docs/07` §6.7 | 口径 | SQL `NULLIF` 除法在分母 0 时得 `NULL`，前端拿到 `null` 后 `toFixed` 抛异常；而「暂无评审数据」正是本批默认窗口的常态 |
| T11 | 分母 0 前端不渲染「采纳率 0%」 | `docs/06` T11-P0-11 / 4.3(2) B 类、`docs/07` §4.8 | 口径 | 把「人还没评审」渲染成 0% 会被读成「模型全错了」，与 §8.3 1486「未评审不代表模型失败」立场直接相反；**口径正确但表达误导**，且不报错 |
| T11 | ⑦ 指标 SQL 不加通用 `deleted=0` | PRD v1.2 ✅-6 / 1.6、`V1__schema.sql:48`（**只有 `doc_source` 带软删**）、`docs/07` §6.4 | 约束 | `gen_task` / `gen_task_item` / `test_case` / `case_review` / `llm_call_log` **五张指标源表均无 `deleted` 列**，写 `WHERE deleted=0` 直接 `Unknown column 'deleted' in 'where clause'`；PRD v1.1 ⑤-7 后半句是事实错误，v1.2 已订正；现有断言**不覆盖新 XML**，排查方向会跑偏 |
| T11 | ⑦ `docId` 过滤须两级 `JOIN gen_task → doc_source`（台账无 `doc_id`） | PRD v1.2 1.6 ①、`V1__schema.sql:168/245/303-325`、`docs/07` §6.5 | 前置条件 | 直接写 `l.doc_id` 报 `Unknown column`；`docs/01:834` 称「都挂在 `doc_id` 上」与 DDL 不符，不作 SQL 依据；为省事给台账表加 `doc_id` 列会违反 PRD「不改既有表结构」并拆出第二套 docId 口径 |
| T11 | 成本 0 三成因显式标注、`deepseek-flash` 记为配置缺口 | `docs/06` T11-P0-10 / ⑤-13、`ModelPriceCache.priceOf()`、`docs/07` §3.2 | 口径 | 隐藏 0 或按 `model_price` 伪造会得到一条无解释的贴地 0 线；把配置缺口误判成代码缺陷会把排查方向引向 `MockLlmProvider`，而真正方向是 `.env` 的 `AI_MODEL` 或历史验收脚本传参 |
| T11 | #48 跳过边界（T11 部分交付） | `docs/06` §4.1、§4.2 #48「待 T10」标注、`CHANGELOG.md` | 前置条件 | 不显式登记则 #48 会被后来人误读成「已实现」，且 `execution_*` 两表 0 行（表在、导入链路未交付）会被朝 schema/迁移方向排查；§6 T11 依赖列**不改**，本条只登记边界 |

**维护规则**：新增/修改 §11.1 的任一偏差记录、或改动 §8.1/§8.2/§8.3 的任一约定后，先在本表搜依赖对象名（如 `D-16`、`§8.3`），把受影响的条目逐条复核一遍。**表里没有登记的依赖，视为不存在**——所以"我觉得这条不依赖任何东西"时，请回去读第三列的定义：多数时候它依赖的是**前置条件**，而不是某个具体的数。

SELF_CHECK: PASS