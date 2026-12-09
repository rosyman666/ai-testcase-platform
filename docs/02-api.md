# 02 · 接口契约（实现态）

> 本文是 `01-architecture.md` §4.2 的**实现态对照版**：§4.2 回答"设计上应该是什么"，本文回答"现在真正能调的是什么"。
>
> 两者的差异不是疏漏，而是 T08 之后陆续登记的一批契约偏差（`D-24`、`D-47`~`D-52`、`D-62`、`D-64`）。**写前端代码、写黑盒脚本、写联调文档时以本文为准**；§4.2 已被逐批就地订正为实现的形状，保留它作端点编号与设计意图的溯源。改动任一端点时，本文与 §4.2 必须同批更新——只改一处就会出现"文档说 A、代码是 B"，而这类偏差的共同特征是 **`tsc` 不报错、现有测试也不红，表象在网络层、根因在契约层**。
>
> 校验方式：本文的每一条路径都可用 `backend/src/main/java/**/*Controller.java` 的注解逐条核对；每个字段名都可在对应的 `dto/*VO` 里找到。**没有一条来自设计文档的转抄。**

---

## 0. 与设计文档的差异（先看这一节）

**先说清一件事**：`01-architecture.md` §4.2 的端点表在每批交付后都被**就地订正**过——今天去看 `#32`，写的就是 `PUT`；看 `#34`，写的就是 `ids[]`。所以拿 §4.2 与本文逐条对比，会发现它们**已经一致**。

那是因为 **§4.2 改过**，不是因为本文抄了它。原始偏差的权威记录在 §11.1 的 `D-47`~`D-52`，下表「设计原文」一列即取自那里。

| 编号 | 设计原文（初版 §4.2） | 实现 | 后果 |
|---|---|---|---|
| `D-24` | 模板只有「CRUD + 版本激活」4 条 | 多一个 `POST /api/prompt-templates/{id}/preview` 试跑端点 | 设计表 #19–#22 共 4 条，实现是 5 条 |
| `D-49` | #23 入参 `{docId, templateCode, provider, model, testPointIds?, timeoutSec?}` | `{scene(必填), docId, provider, model, unitRefs?, testPointIds?}`；**无 `templateCode` / `timeoutSec`** | 缺 `scene` → `40001`；多传的 `templateCode` 被**静默忽略**（`FAIL_ON_UNKNOWN_PROPERTIES` 已关），界面上"选了没反应" |
| `D-50` | #30 筛选含 `docId/priority/caseType`；#32 是 `PATCH`；#33 入参含 `content?`；#34 字段名 `caseIds[]` | 列表只有 `taskId/status/keyword`；编辑是 **`PUT`**；`ReviewReq` **无 `content`**；批量字段名 **`ids[]`** | 6 个筛选控件有 3 个**永远不生效**；`PATCH` 会 **405**；按 `caseIds` 传 → `40002` |
| `D-51` | #25 出参"任务详情 + 汇总（items 计数、**tokens**、**cost**）" | `GenTaskVO` **不含 tokens / cost** | 任务详情页不能显示 token/成本；照设计写会渲染空值 |
| `D-52` | #36 入参 `taskId, packageName?`，无 `statuses` | 实际**增可选 `statuses`**，与 #35 同源 | 两个导出端点必须共用同一段白名单校验，否则两份产物条数分叉 |
| `D-64` | §4.1「分页入参：`page`/`size`/`sort`」读起来是"所有分页端点都支持排序" | `sort` **只在 4 个方法生效**（见 §1.5） | 其余端点传 `sort` **静默无效**：HTTP 200、分页体完好、`total` 也对，只有顺序不动 |
| `D-47` | #27 SSE `done` 帧是 `{taskId,status,summary:{...}}` | `done` 帧是**完整 snapshot**，**没有 `summary`** | 读 `payload.summary` 会拿到 `undefined` |
| `D-48` | #27 SSE `error` 帧只有一种形状 | **两种形状**，靠有无 `code` 字段判别 | 把执行失败（无 `code`）当订阅被拒处理，会把用户踢回登录页 |
| `D-62` | §4.1「所有 `Long` 型 ID 序列化为字符串」 | 全局 `Long` → 字符串，**但 `PageResult.total` 显式改回 number** | 分页体的 `total` 是数字，业务 ID 是字符串，别统一按一种处理 |

> 这 9 条的共同特征是 **`tsc` 不报错、现有测试也不红，表象在网络层、根因在契约层**。照设计原文写代码，得到的是"一直转圈"或"显示 0 条"，而排查方向会跑偏到网络、缓存、权限上去。

---

## 1. 通用约定

### 1.1 基址

| 环境 | 前端基址 | 说明 |
|---|---|---|
| 开发 | `/api`（vite dev proxy → `localhost:8080`） | `frontend/vite.config.ts` 的 proxy |
| 生产 | `/api`（同源反代） | 不需要 CORS；`WebMvcConfig#addCorsMappings` 只对 `http://localhost:*` / `http://127.0.0.1:*` 放开 |

端口由 `app.port` 控制（默认 8080）。**注意 `SERVER_PORT` 环境变量在 `mvn spring-boot:run` 下无效**——`backend/pom.xml` 配了 `<jvmArguments>-Dserver.port=${app.port}</jvmArguments>`，系统属性优先级高于环境变量，所以脚本一律用 `APP_PORT` 传 `-Dapp.port`（见 `README.md` 与 `scripts/_lib.sh`）。

### 1.2 统一响应体

```json
{ "code": 0, "message": "ok", "data": {}, "traceId": "b7c1e0f2a3d4" }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `code` | number | 业务码，`0` = 成功，其余见 §1.4 |
| `message` | string | 可直接 toast 的中文文案；部分码的文案由抛出方覆盖（如 `44001` 带行号） |
| `data` | any | **恒存在**（`@JsonInclude(ALWAYS)`），无业务数据时为 `null` |
| `traceId` | string | 链路 ID，取自 MDC；报障时提供给后端查日志。**取不到时是空串，不是 `null`** |

三条硬约束：

1. **字段恰好这四个**。`ApiResponse` 刻意不提供任何 `isXxx()` 访问器——曾经有过 `isSuccess()`，Jackson 把它当 bean 属性序列化，所有响应凭空多出 `"success":true`，**不报错**，只在肉眼比对 JSON 时才发现。判断成功请用 `code === 0`。
2. **前端拦截器会解包 `data`**：`frontend/src/api/http.ts` 在 `code === 0` 时直接返回 `payload.data`，所以 `api/*.ts` 里的泛型 `T` 指的是**业务数据**，不是响应体。`responseType: 'blob'` 的请求例外，返回完整 `AxiosResponse`（导出端点要靠 `headers` 取文件名）。
3. **`traceId` 只在错误路径有用**：成功响应的 `traceId` 前端不消费，排查时要主动去响应头/日志里拿。

### 1.3 HTTP 状态码策略

**业务错误统一 HTTP 200 + `code != 0`**，只有四类用真实 HTTP 状态码（为了兼容网关、浏览器与 `EventSource` 的行为）：

| HTTP | 何时 | 对应码 |
|---|---|---|
| `401` | 未登录 / token 失效 | `40101` / `40102` |
| `403` | 无权限操作该资源 | `40301` |
| `404` | 资源不存在 | `40401` |
| `429` | 上游限流（模型服务） | `50003` |

**`50000` 的 HTTP 仍是 200**。所以前端**只能按 `code` 判断**，不能按 HTTP 状态码判断成败——这是 `http.ts` 错误拦截器里同时处理"HTTP 层失败"与"业务层失败"两个分支的原因。

两个刻意的例外：

- **导出端点（#35/#36）不声明固定二进制 `produces`**。失败时返回 `application/json` 的 `ApiResponse`，前端必须按 `blob.type` / `Content-Type` 判别再解包（`utils/download.ts#unwrapBlobRejection`）。若声明了 `produces=application/octet-stream`，`BizException` 转 JSON 时内容协商失败 → **500 空 body**（与 `D-35` 的 SSE 陷阱同源）。
- **SSE 端点（#27）的拒绝不走 HTTP 4xx**，一律 `200` + `event: error` 帧（`D-37` 取代 `D-29`）。浏览器 `EventSource` 收到非 200 只会抛一个不带上下文的 error，前端拿不到原因。

### 1.4 错误码总表

码值与 `common/ErrorCode.java` 严格一致，**前端按码值分支，禁止改动**。

| 码 | 枚举 | 默认文案 | HTTP | 典型触发 | 处置 |
|---|---|---|---|---|---|
| `0` | `OK` | ok | 200 | 成功 | — |
| `40001` | `E_PARAM_INVALID` | 参数校验失败 | 200 | Bean Validation 不通过、JSON 结构错、`statuses`/`groupBy`/`packageName` 非法、`scene` 非法、review 传 `EDIT` | 前端按字段内联提示；不要重试 |
| `40002` | `E_REQUIRED_MISSING` | 必填参数缺失 | 200 | 驳回未选原因、批量评审 `ids` 为空、导出缺 `taskId`、字典 `type` 为空 | 补参数后重试 |
| `40003` | `E_EMPTY_RESULT` | 没有可处理的数据 | 200 | 导出无匹配用例、导出超单次上限（默认 5000 条） | 加筛选条件；不要重试 |
| `40004` | `E_FIELD_TOO_LONG` | 字段内容超出长度限制 | 200 | DB `1406 Data too long` 的应用侧映射 | 缩短字段；**前提是 `sql_mode` 含 `STRICT_TRANS_TABLES`**，没有 strict 模式时 MySQL 静默截断、此码永不触发而脏数据已进库 |
| `40101` | `E_UNAUTHORIZED` | 登录已失效，请重新登录 | **401** | 缺 token / token 为空 | 清 token → 跳登录（带回跳地址） |
| `40102` | `E_TOKEN_INVALID` | 登录状态异常，请重新登录 | **401** | token 过期或被篡改 | 同上 |
| `40301` | `E_FORBIDDEN` | 没有权限执行该操作 | **403** | 订阅他人任务的 SSE | 提示无权限；不要跳登录 |
| `40401` | `E_NOT_FOUND` | 请求的资源不存在 | **404** | 文档/任务/用例/批次不存在 | 返回列表页刷新 |
| `40901` | `E_STATE_ILLEGAL` | 当前状态不允许该操作 | 200 | 对 `SUCCESS` 任务 cancel、对非 `FAILED` 行做归因纠正 | 刷新状态后再判断按钮可用性 |
| `40902` | `E_DUPLICATE` | 数据已存在，请勿重复提交 | 200 | 手动补点撞去重键 | `data.conflictOn` 只给**冲突类型**（`doc_no`/`file_hash`/`other`），**不回显键值** |
| `42001` | `E_DOC_PARSE_FAILED` | 文档解析失败 | 200 | `reparse` 解析失败；文档已软删时 `message` = "文档已删除，请重新上传" | 看 `message`；**`upload` 不会返这个码**（见 §3.3） |
| `42002` | `E_DOC_UNSUPPORTED` | 不支持的文件格式或文件超出大小限制 | 200 | 上传扩展名不在白名单、文件为空、超 20MB | 换文件；**连行都不建**，无 `data` |
| `42003` | `E_DOC_NOT_PARSED` | 文档尚未解析完成 | 200 | 文档未 `PARSED` 就发起生成 | 等解析完成 |
| `43001` | `E_TASK_NOT_RETRYABLE` | 当前任务状态不支持重试 | 200 | 对非 `PARTIAL`/`FAILED` 任务调 `retry`；或任务态在重投期间被并发改走（`message` = "任务状态已被并发修改，请刷新后重试"） | 刷新任务详情后再判断按钮可用性。**与 `40901` 不是一回事**：`40901` 是"这次状态流转非法"（内部不变式），`43001` 是"这个任务当前不支持重试"（用户侧前置条件） |
| `43002` | `E_TASK_DEADLINE` | 任务已超时，请重新发起 | 200 | 任务超 deadline | 重新发起 |
| `44001` | `E_RESULT_PARSE_FAILED` | 执行结果文件解析失败 | 200 | XML 语法错、CSV 某行 `status` 非法 | `message` 带行号；**不复用 `40001`**，因为失败的是文件内容不是表单字段，展示位置在导入弹窗 |
| `44002` | `E_RESULT_UNSUPPORTED` | 不支持的执行结果文件格式，仅支持 JUnit XML 与 CSV | 200 | 导入非 xml/csv | 换文件；**不复用 `42002`**，两个入口不同页面 |
| `50000` | `E_INTERNAL` | 系统内部错误，请稍后重试 | **200** | 未预期异常、落盘失败（磁盘满/权限） | 拿 `traceId` 查日志 |
| `50001` | `E_LLM_UPSTREAM` | 模型服务异常，请稍后重试 | 200 | 上游 5xx / 网络错误（重试耗尽） | 稍后重试或切模型 |
| `50002` | `E_LLM_TIMEOUT` | 模型调用超时 | 200 | 调用超时 | 稍后重试或切模型 |
| `50003` | `E_LLM_RATE_LIMIT` | 模型服务限流 | **429** | 上游限流 | 退避后重试 |
| `50004` | `E_LLM_PARSE_EXHAUSTED` | 模型输出无法解析为有效结构 | 200 | 3 轮结构化修复仍失败 | 看 `llm_call_log`；多为提示词问题 |
| `50005` | `E_SCHEMA_INVALID` | 模型输出未通过结构校验 | 200 | JSON Schema 不通过（含 `minItems: 1` 的空数组） | 同上；`[n].field` 给出路径 |
| `50006` | `E_LLM_EMPTY` | 模型未产出任何内容 | 200 | 结构合法但产出为空 | **挂了 schema 时不可达**（空数组先被判 `50005`），只在无 schema 可校验时兜底 |

> **`40004` / `40902` 是 DB 异常的应用侧映射**：它们存在的前提是 `sql_mode` 含 `STRICT_TRANS_TABLES`，且唯一索引真的建了。H2 下这两条语义不成立——见 `docs/03-runbook.md` 的「只能跑真实 MySQL 的清单」。

### 1.5 分页

请求：`page`（从 1 开始，默认 1）、`size`（默认 20，**上限 100**，超了静默截到 100）、`sort`（如 `createdAt,desc`）。

响应 `PageResult<T>`：

```json
{ "records": [], "total": 0, "page": 1, "size": 20, "totalPages": 0, "hasNext": false }
```

| 字段 | 类型 | 备注 |
|---|---|---|
| `records` | array | 恒为数组，空结果时 `[]`，**不是 `null`** |
| `total` | **number** | 全局 `Long` → 字符串规则在这里被**显式豁免**（`PageResult.LongNumberSerializer`），否则 `total` 是字符串而 `totalPages` 是数字，同一响应里自相矛盾（`D-62`） |
| `page` / `size` | number | 回显实际生效值（`size` 已被截到 ≤100） |
| `totalPages` | number | 服务端算好的总页数 |
| `hasNext` | boolean | `page < totalPages` |

**`sort` 的生效范围（`D-64`）**——只有这 5 个方法真读了 `sort`：

| 方法 | 端点 | 备注 |
|---|---|---|
| `GenTaskService#applyTaskSort` | `GET /api/tasks` | 默认 `created_at DESC` |
| `CaseService#applySort` | `GET /api/cases` | 默认 `created_at DESC` |
| `DocService#applySort` | `GET /api/docs` | 默认 `created_at DESC` |
| `TestPointService#applySort` | `GET /api/testpoints` | 默认 `created_at DESC` |
| `DocService#operations` | `GET /api/docs/{id}/operations` | **只认方向不认列**：`seq_no` 是文档自然顺序，不传 `sort` 时升序 |

**以下分页端点收下 `sort` 但不生效、也不报错**（HTTP 200、分页体结构完好、`total` 也对，只有顺序不动）：

- `GET /api/docs/{id}/sections` —— 恒 `seq_no ASC`
- `GET /api/executions/{id}/results` —— 恒 `id ASC`（同一次 `insertBatch` 的行 `created_at` 完全相同，按时间排等于随机顺序，翻页会重复/漏行）
- `GET /api/executions` —— 恒 `created_at DESC, id DESC`

> 判据：**新增排序 UI 之前先确认目标方法在不在上面这份"生效"清单里**。不在就先实现、再接 UI，否则表现为"点了排序没反应"，而接口一切正常——最难查的一类。

`sort` 的列名会被 `PageQuery#sortColumnOrDefault` 过滤成 `[A-Za-z0-9_]` 并转下划线，注入串（`createdAt; drop table`）会被削成合法列名后落到默认值。

### 1.6 时间与 ID

| 项 | 规则 |
|---|---|
| 出参时间 | ISO-8601 UTC，**固定 3 位毫秒 + `Z`**：`2026-11-07T02:30:00.123Z`。`LocalDateTime` 与 `Instant` 走两套序列化器，但输出格式一致 |
| 入参时间 | 宽松解析：`...SSSZ` / `...SSS` / 无毫秒 / `yyyy-MM-dd HH:mm:ss` 都收 |
| 存储 | 全链路 UTC。MySQL 会话时区必须是 `+00:00`——写歪了只有"手工修数据"时才暴露，见 `docs/03-runbook.md` |
| 业务 ID | `Long` 全局序列化为**字符串**（雪花 ID 超 2^53，JS `Number` 会精度丢失）。**唯一例外是 `PageResult.total`** |
| 业务单号 | 前缀 + 日期 + 6 位序号：文档 `D20261209-000001`、任务 `T20261209-000007`、执行批次 `R20261209-000003`。**单号只用于展示与对账，不要拿它当 ID 回传**——`force` 物理删除后单号可能被复用 |
| 计数/枚举/布尔 | 保持原生类型（number / boolean），不转字符串 |

> 前端 `types/*.ts` 里 ID 一律声明 `string`。**不要**写 `Number(id)` 或 `id === 123` 这类比较——`D-62` 的教训就是"共享类型声明 `number` 从第一天起就是假的，五个页面靠 JS 隐式转换撑着"。

### 1.7 鉴权

- 登录后拿 `token`，除白名单外所有 `/api/**` 都要求 `Authorization: Bearer <token>`。
- 白名单**只在 `WebMvcConfig.AUTH_WHITELIST` 声明一处**，清单：`/api/health`、`/api/auth/login`、`/api/config/public`、`/api/dict/**`、`/api/tasks/*/stream`、`/actuator/**`、`/v3/api-docs/**`、`/swagger-ui/**`、`/swagger-ui.html`、`/error`。
- **`/api/tasks/*/stream` 不是"免鉴权"**：`EventSource` 无法自定义请求头，token 只能放 `?token=`，所以拦截器放行、改由 `GenTaskController#stream` 自己调 `TokenService.verify(token)`。把它从白名单摘掉会得到"连上就 401"，浏览器控制台只报一个不带上下文的 error。
- `auth.token.ttl-hours` 默认 168（7 天）。`AUTH_TOKEN_SECRET` 缺省时启动期生成一次性随机密钥——**克隆即跑，但重启失效**，生产必须注入（`ProdCredentialGuard` 会拦）。

---

## 2. 端点索引

共 **50 个** = 49 个 REST + 1 个 SSE。其中 47 个来自 §4.2 设计表（46 REST + 1 SSE），**3 个是设计表未列的**（编号列标 ✚）。

> 编号列直接用 **§4.2 的端点编号**，方便与设计文档互跳；`✚` 表示设计表里没有这一条。**编号不连续是正常的**——`#28`、`#48` 未交付（见 §5）。

| §4.2 | 模块 | 方法 | 路径 | 鉴权 | 一句话 |
|---|---|---|---|---|---|
| 1 | 鉴权 | POST | `/api/auth/login` | 白名单 | 登录换 token |
| 2 | 鉴权 | GET | `/api/auth/me` | 需要 | 当前用户（校验 token 是否仍有效） |
| 3 | 系统 | GET | `/api/health` | 白名单 | 健康检查（含 DB 连通性） |
| 4 | 系统 | GET | `/api/config/public` | 白名单 | 枚举字典 + 应用信息 + 限制值 |
| 5 | 系统 | GET | `/api/dict/reject-reasons` | 白名单 | 驳回原因字典 |
| 6 | 系统 | GET | `/api/dict/failure-categories` | 白名单 | 失败分类字典 |
| ✚ | 系统 | GET | `/api/dict/{type}` | 白名单 | 通用字典（14 种 type） |
| 7 | 文档 | POST | `/api/docs` | 需要 | 上传并解析（multipart） |
| 8 | 文档 | GET | `/api/docs` | 需要 | 文档列表 |
| 9 | 文档 | GET | `/api/docs/{id}` | 需要 | 文档详情（内嵌章节/接口各 ≤200） |
| 10 | 文档 | GET | `/api/docs/{id}/sections` | 需要 | 章节分页（含正文） |
| 11 | 文档 | GET | `/api/docs/{id}/operations` | 需要 | 接口分页（**不带 schema**） |
| 12 | 文档 | POST | `/api/docs/{id}/reparse` | 需要 | 重新解析 |
| 13 | 文档 | DELETE | `/api/docs/{id}` | 需要 | 删除（默认软删） |
| 14 | 测试点 | POST | `/api/testpoints/extract` | 需要 | 触发抽取（**异步**，返回 taskId） |
| 15 | 测试点 | GET | `/api/testpoints` | 需要 | 测试点分页 |
| ✚ | 测试点 | GET | `/api/testpoints/{id}` | 需要 | 测试点详情 |
| 18 | 测试点 | POST | `/api/testpoints` | 需要 | 手动补点 |
| 16 | 测试点 | PATCH | `/api/testpoints/{id}` | 需要 | 更新测试点 |
| 17 | 测试点 | POST | `/api/testpoints/batch-status` | 需要 | 批量启停 |
| 19 | 模板 | GET | `/api/prompt-templates` | 需要 | 模板列表（不含正文） |
| 20 | 模板 | GET | `/api/prompt-templates/{id}` | 需要 | 模板详情（含正文） |
| 21 | 模板 | POST | `/api/prompt-templates` | 需要 | 新建版本（同 code 自增 version） |
| 22 | 模板 | PUT | `/api/prompt-templates/{id}/activate` | 需要 | 激活指定版本（幂等） |
| ✚ | 模板 | POST | `/api/prompt-templates/{id}/preview` | 需要 | 试跑（**会产生真实调用**） |
| 23 | 任务 | POST | `/api/tasks` | 需要 | 创建任务 |
| 24 | 任务 | GET | `/api/tasks` | 需要 | 任务分页 |
| 25 | 任务 | GET | `/api/tasks/{id}` | 需要 | 任务详情（**无 tokens/cost**） |
| 26 | 任务 | GET | `/api/tasks/{id}/items` | 需要 | 逐 item 明细（**不分页**） |
| 28 | 任务 | POST | `/api/tasks/{id}/retry` | 需要 | 重投失败/跳过的子项（**原地重投，不新建任务**） |
| 29 | 任务 | POST | `/api/tasks/{id}/cancel` | 需要 | 取消任务 |
| 27 | 任务 | **GET** | `/api/tasks/{id}/stream` | `?token=` | **SSE** 进度流 |
| 30 | 用例 | GET | `/api/cases` | 需要 | 用例分页（**仅 3 个筛选**） |
| 31 | 用例 | GET | `/api/cases/{id}` | 需要 | 用例详情（含评审历史） |
| 32 | 用例 | **PUT** | `/api/cases/{id}` | 需要 | 编辑用例（→ `EDITED`） |
| 33 | 用例 | POST | `/api/cases/{id}/review` | 需要 | 单条评审（ACCEPT / REJECT） |
| 34 | 用例 | POST | `/api/cases/batch-review` | 需要 | 批量评审（只处理 `DRAFT`） |
| 35 | 导出 | GET | `/api/export/cases.xlsx` | 需要 | 导出 Excel（双 sheet） |
| 36 | 导出 | GET | `/api/export/junit.zip` | 需要 | 导出 JUnit 骨架 zip |
| 37 | 执行 | POST | `/api/executions/import` | 需要 | 导入执行结果（multipart） |
| 38 | 执行 | GET | `/api/executions` | 需要 | 批次分页 |
| 39 | 执行 | GET | `/api/executions/{id}` | 需要 | 批次详情（含两个分布） |
| 40 | 执行 | GET | `/api/executions/{id}/results` | 需要 | 明细分页 |
| 41 | 执行 | PATCH | `/api/executions/results/{id}` | 需要 | 人工纠正失败归因 |
| 42 | 执行 | POST | `/api/executions/{id}/remap` | 需要 | 重跑用例映射 |
| 43 | 指标 | GET | `/api/metrics/overview` | 需要 | 首屏 6 卡片 + p50/p95 |
| 44 | 指标 | GET | `/api/metrics/acceptance` | 需要 | 采纳率趋势（`groupBy=day`） |
| 45 | 指标 | GET | `/api/metrics/reject-reasons` | 需要 | 驳回原因分布 |
| 46 | 指标 | GET | `/api/metrics/cost` | 需要 | 成本三视角 |
| 47 | 指标 | GET | `/api/metrics/quality` | 需要 | 质量三指标 |

**设计表里有、实现里没有的 1 个**：`GET /api/metrics/execution`（#48，待 T10 数据）。见 §5。

---

## 3. 分模块详述

### 3.1 鉴权（2）

#### `POST /api/auth/login`

白名单。请求：

```json
{ "username": "admin", "password": "admin123" }
```

`username` ≤64、`password` ≤128，均 `@NotBlank`。响应 `data`：

```json
{
  "token": "eyJhbGciOiJIUzI1NiJ9...",
  "expiresAt": "2026-12-15T09:51:29.000Z",
  "displayName": "管理员",
  "userId": "1",
  "username": "admin"
}
```

`userId` 是字符串（Long → string）。`expiresAt` 是 `Instant`。

#### `GET /api/auth/me`

无入参。响应 `data` = `UserVO`：`{id, username, displayName, enabled, createdAt}`。

前端用它做"token 是否仍有效"的探活；`401` 会被拦截器统一处理成跳登录。

### 3.2 系统（5）

#### `GET /api/health`

白名单，运维探针不带 token。响应 `data`：

```json
{ "status": "UP", "dbOk": true, "provider": "mock", "model": "mock-model", "time": "2026-12-09T02:30:00.123Z" }
```

- `status` ∈ `UP` / `DEGRADED`（`dbOk=false` 即 `DEGRADED`）。
- `dbOk` 由 `Connection#isValid(2)` 实测，**不是查配置**。
- `time` 用系统时间而非注入的 `Clock`：健康检查答的是"此刻服务活着吗"，冻结时钟会让它自证活着（`D-33`）。
- **即使 `DEGRADED`，HTTP 仍是 200**——探针按 `data.status` 判，别按状态码判。

#### `GET /api/config/public`

白名单。响应 `data` = `PublicConfigVO`：

```json
{
  "app": { "name": "...", "version": "...", "aiProvider": "mock", "aiModel": "mock-model", "serverTime": "..." },
  "docTypes": [], "parseStatuses": [], "caseTypes": [], "priorities": [],
  "caseStatuses": [], "taskStatuses": [], "taskScenes": [], "riskLevels": [],
  "testPointStatuses": [], "executionStatuses": [], "triageSources": [],
  "limits": { "pageSizeMax": 100, "uploadMaxMb": 20, "exportMaxRows": 5000 }
}
```

11 个字典数组，元素均为 `CodeLabel`：`{code, label, sortNo}`。**`limits` 是只读限制值**，不含任何密钥；前端据此做上限提示，不要自己写死 100/20/5000。

#### `GET /api/dict/reject-reasons` · `GET /api/dict/failure-categories`

查询参数 `enabledOnly`（boolean，默认 `true`）。响应 `data` = `CodeLabel[]`。

驳回原因字典（V2 种子 12 个）：`EXPECT_UNCLEAR`、`EXPECT_WRONG`、`STEP_INCOMPLETE`、`PRECONDITION_MISSING`、`NOT_ALIGNED`、`SCENE_MISSING`、`DUPLICATE`、`OUT_OF_SCOPE`、`DATA_UNREALISTIC`、`PRIORITY_WRONG`、`FORMAT_INVALID`、`OTHER`。

> 统计口径**只按 `code` 聚合**，`label` 仅展示；`reason_text` 永不参与聚合（`GET /api/metrics/reject-reasons` 同此口径）。

#### ✚ `GET /api/dict/{type}`

`type` 会被归一化：去空白 → 转小写 → 下划线转中划线。所以 `case_types`、`caseTypes`（不认驼峰）、`CASE-TYPES` 都能落到 `case-types`。

支持的 14 种：`reject-reasons`、`failure-categories`、`doc-types`、`parse-statuses`、`case-types`、`priorities`、`case-statuses`、`task-statuses`、`task-scenes`、`risk-levels`、`test-point-statuses`、`execution-statuses`、`execution-source-types`、`triage-sources`。

非法 type → `40001`「不支持的字典类型：xxx」；空 type → `40002`。

### 3.3 文档（7）

#### `POST /api/docs`

`Content-Type: multipart/form-data`，表单字段 `file`（**只有这一个**，设计表写的 `docType?` 未实现——类型由后端按扩展名判定）。

> **前端必须显式声明 `Content-Type: multipart/form-data`**。`http.ts` 的 axios 实例默认 `application/json`，而 axios 1.x 检测到 `application/json` + `FormData` 时会走 `transformRequest` 里的 `formDataToJSON`，**把表单转成 JSON 字符串、文件就丢了**。显式声明后浏览器适配器会自动补 boundary（axios 内部会 `setContentType(false)`）。`api/execution.ts` 的 `importExecution` 是同一写法，**别自创第二种**。

响应 `data` = `DocService.UploadResult`：

```json
{ "docId": "9001", "docNo": "D20261209-000001", "parseStatus": "PARSED", "sectionCount": 12, "operationCount": 6, "reused": false }
```

**两种返回形态并存，判据是 HTTP 语义**：

| 情形 | `code` | `data` | 为什么 |
|---|---|---|---|
| 扩展名不在白名单 / 文件为空 / 超 20MB | `42002` | **无 `data`**，连行都不建 | 请求目的（接收并落盘建行）**没达成** |
| 内容拿到了但解析不出来 | **`0`** | `parseStatus=FAILED` + `parseError` | 请求目的**已达成**，解析失败是**这个资源的状态** |
| 落盘本身失败（磁盘满/权限） | `50000` | 无 | 不是 `42001` |

**查重命中的四态（`reused` 的真实语义）**：

| 命中行状态 | 动作 | `reused` | `docNo` | 返回 `parseStatus` |
|---|---|---|---|---|
| `deleted=1` | 恢复 `deleted=0` + 重新解析 | `true` | **不变** | 新结果 |
| `deleted=0` + `PARSED` | **秒回**，不解析、不花钱 | `true` | 不变 | `PARSED` |
| `deleted=0` + `FAILED` | 原地重新解析 | `true` | 不变 | 新结果 |
| `deleted=0` + `PENDING` | **不得重复解析**，直接返回当前状态 | `true` | 不变 | `PENDING` |

> `reused` 只表达"**没有新建文档行**"，**不表达"没有做事"**。前端不得把 `reused:true` 当成"无需刷新"。
>
> `PENDING` 态必须"不动"：解析入库是"先删子表再批量插"，两个解析并发交错会删掉对方刚插的行，而这个损坏要到抽点时才表现为"少了几条"，极难反查。

#### `GET /api/docs`

参数：`page`、`size`、`sort`、`keyword`（模糊匹配文件名/单号）、`docType`、`parseStatus`。响应 `data` = `PageResult<DocSourceVO>`。

`DocSourceVO` 字段：`id, docNo, fileName, docType, fileSize, parseStatus, parseError, sectionCount, operationCount, createdAt, updatedAt`。

**不带** `storagePath`、`deleted`、`createdBy`，也不带任何 `MEDIUMTEXT`——列表页不需要正文。

#### `GET /api/docs/{id}`

响应 `data` = `DocDetailVO` = `DocSourceVO` 全部字段 + `sections[]` + `operations[]` + `totalSectionCount` + `totalOperationCount`。

**内嵌各取前 200 条**（`DocDetailVO.EMBED_LIMIT`，SQL 的 `LIMIT` 与 VO 的截断共用同一个常量）。内嵌时 `sections` 是 `fromPreview`（正文为预览）、`operations` 是 `fromDetail`（**带已截断的 schema 三兄弟**）。

`totalSectionCount` / `totalOperationCount` 是**单独 `COUNT(*)`** 拿的——内嵌列表被截断时前端靠它判断"还有多少没显示"。所以"`sections.length` 就是全部"这个假设在 >200 条的文档上不成立。

#### `GET /api/docs/{id}/sections`

参数：`page`、`size`（`sort` 收下但不生效，恒 `seq_no ASC`）。响应 `PageResult<DocSectionVO>`，正文是**全文**（`fromFull`）。

`DocSectionVO`：`id, heading, level, seqNo, content, contentLength`。

#### `GET /api/docs/{id}/operations`

参数：`page`、`size`、`sort`（**只认方向不认列**，三态：没传 `sort` → 升序、`asc` → 升序、`desc` → 降序）。响应 `PageResult<ApiOperationVO>`。

`ApiOperationVO`：`id, method, path, summary, tags, seqNo, requestSchema, responseSchema, paramSchema, schemaTruncated`。

**本端点走 `fromList`，schema 三兄弟恒为 `null`**——`requestSchema` / `responseSchema` / `paramSchema` 三个字段**仍在响应里，但值是 `null`**（全局 `default-property-inclusion: always`，null 不会被省略），`schemaTruncated` 恒 `false`。要看 schema 请走 `GET /api/docs/{id}` 的内嵌 `operations`（走 `fromDetail`，**带已截断的 schema**，`schemaTruncated=true` 说明原文超长被切）。

> 同一个 `ApiOperationVO` 类型有两种填充方式，**靠 `null` 区分**而不是靠字段有无。`frontend/src/types/doc.ts:53-55` 把这三个字段声明为可选 `?: string`，实际运行时值是 **`null` 而不是 `undefined`**——所以 `requestSchema ?? '—'` 与 `requestSchema?.length` 都正常，但 `requestSchema === undefined` 这种判断永远为 `false`。要判"有没有 schema"请用 `!= null`。

#### `POST /api/docs/{id}/reparse`

无入参。响应 `data` 同 `UploadResult`。

**这个端点里解析失败 = 请求失败**，所以返 `42001`（与 `POST /api/docs` 相反）。若该行已软删，`message` = "文档已删除，请重新上传"。

#### `DELETE /api/docs/{id}`

查询参数 `force`（boolean，默认 `false`）。响应 `data` = `null`。

- 默认**软删**（`deleted=1`），可被"重传同一文件"恢复，`doc_no` 不变。
- `force=true` **物理删除**，且 `doc_no` 可能被后续分配复用——所以默认值必须是 `false`。

### 3.4 测试点（6）

#### `POST /api/testpoints/extract`

查询参数 `docId`（**必填，在 query 里不在 body 里**）。响应 `data`：

```json
{ "taskId": "12345", "taskNo": "T20261209-000007" }
```

**自 T06 起是异步的**：只立即返回受理回执，抽取在后台任务里跑，进度经 `GET /api/tasks/{taskId}/stream` 订阅。

> **不要期待这里有抽取结果**。T05 时代它同步返回 `TestPointExtractReport`（含 `unitCount` / `results[]`），那是后端改异步后**再也不会出现**的结构。曾经因为页面还按旧结构渲染而整页崩过一次（`undefined.map`，`D-58`）。教训是**契约变更必须同时改三处——后端返回、前端类型、前端渲染**，少改任何一处都会以"后端成功、前端白屏"的形式出现。

#### `GET /api/testpoints`

参数：`docId`（**必填**）、`status`、`category`、`page`、`size`、`sort`。

响应 `PageResult<TestPointVO>`：`id, docId, operationId, sectionId, title, category, riskLevel, description, sourceRef, status, promptVersion, contentHash, createdAt, updatedAt`。

**默认只返回 `ACTIVE`**；`SUPERSEDED` 需显式传 `status` 才能看到。

#### ✚ `GET /api/testpoints/{id}`

响应 `data` = `TestPointVO`。

#### `POST /api/testpoints`

请求 `TestPointCreateReq`：

| 字段 | 必填 | 约束 |
|---|---|---|
| `docId` | ✅ | `@NotNull` |
| `title` | ✅ | 4~500 字符 |
| `category` | ✅ | ≤32 |
| `riskLevel` | — | ≤16 |
| `description` | — | ≤4000 |

响应 `data` = `TestPointVO`。与 AI 抽的点**共用同一张表**；重复点 → `40902`。

#### `PATCH /api/testpoints/{id}`

请求 `TestPointUpdateReq`：`{title?, category?, riskLevel?, description?, status?}`，全部可选，`null` = 该项不改。

响应 `data` = `TestPointVO`。

> **改 `title` 或 `category` 会重算去重键**，下次重抽视为换了一个点（老点会被 `SUPERSEDED`）。人工修订的 `description` / `riskLevel` **不进哈希**，重抽后原样保住。

#### `POST /api/testpoints/batch-status`

请求 `BatchStatusReq`：`{ids: Long[]（1~500 条）, status?: string}`。

响应 `data` = **number**（实际变更条数），不是对象。

### 3.5 提示词模板（5）

#### `GET /api/prompt-templates`

参数：`scene`、`activeOnly`（默认 `false`）。响应 `data` = `PromptTemplateVO[]`（**不含正文**）：

`id, code, version, scene, name, outputSchema, modelHint, active, createdAt, updatedAt`

> `active` 是**布尔**（`true`/`false`），不是 `0`/`1`——VO 转换时已归一化。前端不要写 `active === 1`。

#### `GET /api/prompt-templates/{id}`

响应 `PromptTemplateDetailVO` = 上述字段 + `content`（含 `{{var}}` 占位符）。

#### `POST /api/prompt-templates`

请求 `PromptTemplateCreateReq`：

| 字段 | 必填 | 约束 |
|---|---|---|
| `code` | ✅ | ≤64，`^[a-z0-9_]+$`（**只允许小写字母、数字、下划线**） |
| `name` | ✅ | ≤200 |
| `scene` | ✅ | ≤32（`TESTPOINT_EXTRACT` / `CASE_GENERATE` / `CASE_REPAIR` / `FAILURE_TRIAGE`） |
| `content` | ✅ | 正文 |
| `outputSchema` | — | ≤255，classpath 路径 |
| `modelHint` | — | ≤64，**仅供参考，不参与路由** |

同 `code` 自动 `version + 1`。响应 `PromptTemplateVO`。

#### `PUT /api/prompt-templates/{id}/activate`

无 body。幂等。同 `code` 的其他版本自动置 `inactive`。响应 `PromptTemplateDetailVO`。

#### ✚ `POST /api/prompt-templates/{id}/preview`

请求 `PromptPreviewReq`：`{variables: {k: v}, attemptNo?, validateSchema?}`。

- `variables` 的 key 必须与模板里的 `{{var}}` **完全一致**。
- `attemptNo` 默认 1；传 2/3 可验证 `llm_call_log.attempt_no` 递增而不是覆盖。
- `validateSchema` 默认 `true`。

响应 `PromptPreviewVO`：

```json
{
  "provider": "mock", "model": "mock-model", "content": "...",
  "promptTokens": 820, "completionTokens": 460, "latencyMs": 1830,
  "repaired": false, "truncated": false,
  "schemaValid": true, "schemaError": null, "parsedCount": 8
}
```

三个退化信号各有含义，**都能让正式链路绿着跑完、只有采纳率悄悄下滑**：

| 信号 | 含义 | 归因 |
|---|---|---|
| `schemaValid=false` | 没通过 `output_schema` 校验 | 模板/schema 的问题（`schemaError` 带字段路径如 `[2].priority`） |
| `repaired=true` | 输出被修复过 | 模型没按"只输出 JSON"来 |
| `truncated=true` | 发生截断补全 | `max_tokens` 太小，或一次要太多条 |

> **会产生真实费用**（`ai.provider=openai-compatible` 时），页面上必须给出提示。它**不落库、不改任何业务表**，只产生一条 `llm_call_log`（与正式调用同一条记账路径）。

### 3.6 任务（7 + SSE）

#### `POST /api/tasks`

请求 `GenTaskCreateReq`：

| 字段 | 必填 | 约束 | 备注 |
|---|---|---|---|
| `scene` | ✅ | `@NotBlank` | `TESTPOINT_EXTRACT` / `CASE_GENERATE`；**缺了直接 `40001`「场景不能为空」** |
| `docId` | — | Long | |
| `provider` | — | string | 空则用全局配置 |
| `model` | — | string | 空则用全局配置 |
| `unitRefs` | — | ≤200 | 与 `testPointIds` **二选一**（`@AssertTrue`） |
| `testPointIds` | — | ≤200 | 同上 |

**没有 `templateCode` / `timeoutSec`**（`D-49`）。模板由 `scene` 决定（一个场景一个活跃模板）；`timeoutSec` 未纳入本期。多传的未知字段被**静默忽略**（`FAIL_ON_UNKNOWN_PROPERTIES` 已关）——所以"传了 `templateCode` 却无效"不会报错，只会表现成"选了没反应"。

响应 `data`：

```json
{ "taskId": "12345", "taskNo": "T20261209-000007" }
```

#### `GET /api/tasks`

参数：`scene`、`status`、`docId`、`page`、`size`、`sort`。响应 `PageResult<GenTaskVO>`。

#### `GET /api/tasks/{id}`

响应 `GenTaskVO`（**18 字段**）：

`taskId, taskNo, scene, status, progress, done, total, success, failed, produced, provider, model, docId, errorCode, errorMsg, startedAt, finishedAt, createdAt`

- `progress` 是 `0~100` 的整数，由 `done/total` 现算。
- **不含 tokens / cost**（`D-51`）。成本只在 `llm_call_log` 与 `GET /api/metrics/cost` 里。任务详情页不能显示 token/成本，照设计表写会渲染空值。
- `errorCode` 取**首个失败 item 的码**（`D-42`），不是恒 `E_INTERNAL`。

#### `GET /api/tasks/{id}/items`

**无分页参数**（`status` / `page` / `size` 设计表写了但未实现）。响应 `data` = `GenTaskItemVO[]`，按 `id ASC` = 插入顺序。

`GenTaskItemVO`：`id, testPointId, unitRef, status, attempts, caseCount, degraded, promptTokens, completionTokens, costMicro, latencyMs, errorCode, errorMsg, startedAt, finishedAt`

> **这是逐 item 明细的唯一权威来源**。SSE 是有损通道（`send` 失败只清理连接、**不重投**），渲染顺序必须是"**先拉全量再叠 SSE 增量**"。

#### `POST /api/tasks/{id}/cancel`

无 body。响应 `data` = `{ "skipped": 3 }`（被跳过的未认领 item 数）。

语义：**不中断正在执行的 item 的当前调用**，只是不再认领新 item。对 `SUCCESS` 任务 → `40901`。

#### `POST /api/tasks/{id}/retry`

**整个 body 可省略**，省略等价于 `{ "onlyFailed": true }`。

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `itemIds` | `string[]` | 无 | 指定要重投的子项。**必须属于该任务**，且只允许 `FAILED` / `SKIPPED`；`SUCCESS` 与 `RUNNING` 一律拒绝 |
| `onlyFailed` | `boolean` | `true` | 未给 `itemIds` 时的筛选条件。`false` 表示 `FAILED` + `SKIPPED` 一起重投 |

响应 `data` = `{ "requeued": 2 }`，是**实际重投的条数**。

> **`itemIds` 与 `onlyFailed` 同时传时，前者优先、不做交集。** `onlyFailed` 回答的是"没指定清单时按什么条件挑"，一旦点名了具体子项，筛选条件就没有作用对象；取交集会让"我选了这三条、只重投了两条"变成需要读代码才能解释的事。

**只允许 `PARTIAL` / `FAILED`**，其余状态 → `43001`。这是设计 §3.3 状态图里那两条 `PARTIAL/FAILED → RUNNING: 重试失败项` 的边；`SUCCESS` 与 `CANCELED` **仍然不可重投**（它们的出边在状态机里依旧非法）。

**副作用**（一次调用会改两张表，同一事务）：

- `gen_task`：`status` → `RUNNING`、`retry_round` + 1、`finished_at` / `error_code` / `error_msg` 清空、`deadline_at` **重置为 now + 30 分钟**、`failed_items` 与 `done_items` 相应扣减、`progress` 重算
- `gen_task_item`：被选中的行 `status` → `PENDING`、`attempts` → 0、`next_run_at` → now、`error_code` / `error_msg` / `worker_id` / `started_at` / `finished_at` 清空、`latency_ms` 与 `degraded` 归零
- **刻意不清零**：`prompt_tokens` / `completion_tokens` / `cost_micro` / `case_count`——重投前那几次调用是真花了钱的，清零会让成本看板少算

> **`deadline_at` 必须重置**，否则一个创建超过 30 分钟的任务一点重试就会被 `recycleExpiredTasks` 判超时（它的筛选条件是 `deadline_at < now AND status IN ('PENDING','RUNNING')`，而重投后状态正好是 `RUNNING`）。

**并发**：两个请求同时重投同一批时，后到的返回 `40001`（没有可重投的子项），**不是**成功 0 条——否则前端会显示"重投成功"却什么都没发生。

**不推 SSE 事件**：任务进入终态时 `SseEmitter` 已 close，此刻推给谁都没人收。前端在重投成功后必须**重新订阅** `GET /api/tasks/{id}/stream`，否则页面会停在"已失败"不动。

#### `GET /api/tasks/{id}/stream`（SSE）

见 §4。

### 3.7 用例（5）

#### `GET /api/cases`

参数：**只有 `taskId` / `status` / `keyword` 三个筛选** + `page` / `size` / `sort`。

> `docId` / `priority` / `caseType` **未实现**（`D-50`）。做了就是"筛选条件不生效"——接口 200、列表正常返回，只是条件没被应用，最难查。

响应 `PageResult<TestCaseVO>`。列表里 **`reviews` 恒为空数组**（详情才带评审历史）；`steps` 已解析成 `[{no, action, data}]`。

`TestCaseVO`：`id, taskId, taskItemId, testPointId, docId, seqNo, title, precondition, steps[], expected, priority, caseType, status, confidence, promptVersion, model, contentHash, createdAt, updatedAt, reviews[]`

- `Step`：`{no, action, data}`。
- `ReviewItem`：`{id, action, rejectReasonCode, reasonText, reviewerId, createdAt, oldContent, newContent}`，`oldContent` / `newContent` 是 `JsonNode`（任意 JSON）。
- `confidence` 语义是「**解析保真度**」不是「模型自评置信度」（`D-39`）——schema 里没有该字段，模型结构上写不出来。

#### `GET /api/cases/{id}`

响应 `TestCaseVO`，`reviews` 按 `created_at` **升序**。

#### `PUT /api/cases/{id}`

> **是 `PUT` 不是 `PATCH`**（`D-50`）。`PATCH` 会 **405**。

请求 `CaseUpdateReq`：`{title?, precondition?, steps?, expected?, priority?, caseType?}`，全部可选，**`null` / 省略 = 该项不改**。

| 字段 | 约束 |
|---|---|
| `title` | ≤500 |
| `precondition` | ≤500 |
| `steps` | ≤30 条，单步 `action` ≤300 |
| `expected` | ≤1000 |
| `priority` | ≤16 |
| `caseType` | ≤32 |

- **只提交用户真正改过的字段**。全量回传会把服务器上别人刚改的字段覆盖回去。
- `steps` 的 `no` 由服务端按数组顺序**重排**，前端传的 `no` 不作数。
- 成功后**状态自动置 `EDITED`** 并写 `old_content` / `new_content` 快照——这是"编辑后采纳"的唯一入口。
- 不可改 `id` / `seqNo` / `status` / `contentHash`。

响应 `TestCaseVO`。

#### `POST /api/cases/{id}/review`

请求 `ReviewReq`：`{action, rejectReasonCode?, reasonText?}`。

| 情形 | 结果 |
|---|---|
| `action=ACCEPT` | 置 `ACCEPTED`；**传了 `rejectReasonCode` 会被忽略并落 NULL** |
| `action=REJECT` 且带合法 `rejectReasonCode` | 置 `REJECTED` |
| `action=REJECT` 缺 `rejectReasonCode` | `40002` |
| `rejectReasonCode` 不存在 / 已停用 | `40001` |
| `action=EDIT` | `40001` —— **编辑必须带内容，走 `PUT /api/cases/{id}`** |
| 对已评审的用例再评审 | **允许"改主意"**，台账只追加不覆盖 |

`action` ≤16、`rejectReasonCode` ≤32、`reasonText` ≤1000。

响应 `data` = **`TestCaseVO`**（不是状态字符串）。用返回的 `.status` 直接替换本地行。

#### `POST /api/cases/batch-review`

请求 `BatchReviewReq`：`{ids: Long[], action, rejectReasonCode?, reasonText?}`。

> 字段名是 **`ids`** 不是 `caseIds`（`D-50`）。按 `caseIds` 传 → 后端收不到 → `40002`。

- 上限 **200 条**（`@Size(max=200)`）。
- `ids` 为空 → `40002`（语义是"必填缺失"，**不是 `40001`**）。
- **不支持 `EDIT`**。
- **只处理 `DRAFT`**，非 `DRAFT` 计入 `skipped` 并带中文原因。

响应 `data`：

```json
{ "updated": 8, "skipped": [{ "id": "900123", "reason": "已评审（当前状态 ACCEPTED）" }] }
```

`skipped` **永不 `null`**，`reason` 只有三种取值：

| `reason` | 何时 |
|---|---|
| `用例不存在` | `id` 查不到行 |
| `已评审（当前状态 XXX）` | 该行不是 `DRAFT` |
| `已被其他评审人抢先处理，请刷新后重试` | 条件更新 `affected rows = 0`——**乐观抢锁**，只有仍处于 `DRAFT` 的那一次能改成功 |

前端要**按 `skipped[].id` 把跳过的行标黄**——不能按数组下标对，因为 `skipped` 里只有被跳过的那几行，下标跟原始顺序对不上。

### 3.8 导出（2）

两个端点**共用同一个 `statuses` 校验**（`ExportQuery#normalizeStatuses`），保证"同一任务下 xlsx 与 zip 的用例条数一致"（`D-52`）。

| 参数 | 必填 | 说明 |
|---|---|---|
| `taskId` | ✅ | 缺 → `40002`「缺少必填参数：taskId」 |
| `docId` | — | 再按文档收窄 |
| `statuses` | — | 逗号分隔 + `CaseStatus` 白名单（`DRAFT`/`ACCEPTED`/`EDITED`/`REJECTED`）；**未传/空串回落 `ACCEPTED,EDITED`，不是全量**；非法值整单 `40001` |
| `packageName` | — | **只对 `junit.zip` 生效**；非法 Java 包名 → `40001`；默认 `com.aittest.generated` |

**成功**返回二进制流，`Content-Disposition` 带任务号 + 时间戳：

- `cases.xlsx` → `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet`，「用例」+「统计」双 sheet。
- `junit.zip` → `application/zip`，用例 `*.java` + 注解桩 + 极简 runner + `README.txt`，中文 `@DisplayName` 已转义。

**失败**返回 `application/json` 的 `ApiResponse`（HTTP 200 + `code != 0`）：`40002` 缺 taskId、`40001` 非法入参、`40003` 空集或超单次上限（默认 5000 条）、`40401` 任务不存在。

> 前端必须走 `utils/download.ts#downloadOrThrow`：先按 `blob.type` 判别，是 JSON 就解包成 `ApiError`，**绝不盲设 blob 直接下载**——否则用户会下到一个内容是 JSON 错误信息的 `.xlsx`，打开才报"文件损坏"。

### 3.9 执行结果（6）

#### `POST /api/executions/import`

`multipart/form-data`，字段：`file`（必填）、`taskId`（必填，`@RequestParam`）、`name`（可选）。

> `name` 留空时**不要 append 空串**——后端按"字段缺失"取文件名，传空串会落成空批次名。

响应 `data` = `ExecutionImportResult`：`{runId, runNo, taskId, taskNo, total, passed, failed, skipped, mappedCount}`。

- 支持 **JUnit XML** 与 **CSV**。格式不对 → `44002`；内容解析失败 → `44001`（`message` 带行号）。
- **映射不到用例不阻断导入**，`mappedCount` 如实返回。

#### `GET /api/executions`

参数：`sourceType`（`JUNIT_XML`/`CSV`）、`keyword`、`page`、`size`。

> **空串筛选必须转成 `undefined` 再发**：`sourceType=''` 后端按"等于空串"过滤，结果是空列表——界面上看起来像"这个来源一条都没有"，排查方向完全错。

响应 `PageResult<ExecutionRunVO>`：`id, runNo, taskId, taskNo, name, sourceType, fileName, totalCount, passedCount, failedCount, skippedCount, mappedCount, mappedRate, durationMs, createdAt`

`mappedRate` 是 `BigDecimal`，**0~1 的比例**（不是百分数）。

#### `GET /api/executions/{id}`

响应 `ExecutionRunDetailVO` = `ExecutionRunVO` 全部字段 + `statusCounts[]` + `categoryDistribution[]`。

- `statusCounts` 元素：`{status, label, count}`，**三值恒返回 `PASSED`/`FAILED`/`SKIPPED`，0 也保留**（否则前端画不出稳定的三根柱子）。
- `categoryDistribution` 元素：`{category, label, count}`，按条数倒序。

#### `GET /api/executions/{id}/results`

参数：`status`、`category`、`page`、`size`（`sort` 收下但不生效，恒 `id ASC`）。

响应 `PageResult<ExecutionResultVO>`：`id, runId, className, caseName, status, durationMs, failureMessage, stackTrace, caseId, failureCategory, failureLabel, triageSource, createdAt`

- `status` ∈ `PASSED` / `FAILED` / `SKIPPED`（**不是 `PASS`/`FAIL`/`SKIP`**）。
- `stackTrace` **只返回前 500 字**，完整堆栈留在库里。
- `caseId` 为 `null` 表示没映射到用例。

#### `PATCH /api/executions/results/{id}`

> 路径到 `/results/{id}` 为止，`id` 是**结果记录 ID 不是批次 ID**。

请求 `ExecutionTriageReq`：`{failureCategory?}`（只有这一个字段）。

- **只有 `FAILED` 行可纠正**，否则 `40901`。
- `triageSource` 由后端**强制置 `MANUAL`**，不接受前端传。
- 响应 `data` = **更新后的整行 `ExecutionResultVO`**（不是 204）——前端拿它就地替换表格那一行，不用为改一格而重拉整页（重拉会让滚动位置和筛选上下文一起闪掉）。

#### `POST /api/executions/{id}/remap`

无 body。按所属任务**最近一次导出**固化的 `junit_ref` 重新匹配用例。

- 只更新映射关系，**不动已有的失败分类与人工纠正**。
- 未关联任务的批次 → `40001`；UI 侧应提前把按钮禁掉（理由确定，不是"先禁了再说"）。
- 响应 `data` = `{mappedCount, totalCount, mappedRate}`。

> 重新导出会重写 `junit_ref`，**旧 zip 再导入会映射率归零**——这是刻意的（`D-59`）：把"不可见的错误"换成"可见的失败"。

### 3.10 指标（5）

**公共参数**：`from`、`to`（严格 `yyyy-MM-dd`，格式错 → `40001`）、`docId`、`taskId`（都可选，收窄统计范围）。

缺省回落规则（`MetricsQuery#parse`）：`to` 缺省 = "今天"（按 Asia/Shanghai 民用日算），`from` 缺省 = `to - 6 天`——所以默认窗口是 **7 个自然日（含首尾）**，不是 6 天。`DEFAULT_RANGE_DAYS = 6` 是**差值**不是**天数**，这是最容易写错的一处。

- `from`/`to` 一律按 **Asia/Shanghai 民用日**（固定 UTC+8）解释，用固定 `+8` 偏移算术转 UTC（**不引入 `ZoneId`/`Clock`**），区间**左闭右开** `[from, to+1day)`。
- `to < from` → `40001`。
- 空窗口返回**全 0 的 VO / 空数组**，前端用空态展示，**不放假数据**。

| 端点 | `groupBy` 白名单 | 说明 |
|---|---|---|
| `/overview` | — | 不接 `groupBy` |
| `/acceptance` | `day`（唯一） | 传其他 → `40001` 并列出可选值 |
| `/reject-reasons` | — | 不接 `groupBy` |
| `/cost` | `task,day,model` | **三视角全 P0**，默认第一项 `task` |
| `/quality` | `day`（唯一） | |

> `template` / `category` **未实现**，放进白名单等于交付一个不生效的筛选，所以白名单里没有它们。前端下拉不得出现不可用选项。

#### `GET /api/metrics/overview`

响应 `OverviewVO`：

| 字段 | 说明 |
|---|---|
| `generatedCount` | 生成用例数（**含 `DRAFT`**） |
| `reviewedCount` | 已评审数 = `ACCEPTED + EDITED + REJECTED`（**不含 `DRAFT`**） |
| `draftCount` / `acceptedCount` / `editedCount` / `rejectedCount` | 四状态计数 |
| `acceptRate` | `accepted / reviewed`，**分母 0 返回 `0` 不是 `NaN`** |
| `editedRate` | `edited / reviewed` |
| `rejectRate` | `rejected / reviewed`，中文标签「**驳回率**」，**不引入第三个失败率** |
| `strictAcceptRate` | `accepted / generated`（严格口径，把 `DRAFT` 也算进分母） |
| `totalCostMicro` / `totalPromptTokens` / `totalCompletionTokens` | 严格 `SUM(llm_call_log.cost_micro)` |
| `unitCostMicro` | `totalCostMicro / max(acceptedCount, 1)` |
| `p50Ms` / `p95Ms` | item 耗时（**不用 avg**） |
| `costZeroReasons` | 成本为 0 时的三成因标注（`{label}`） |
| `hasReviewData` | `reviewedCount > 0`；`false` 时前端显示「暂无评审数据」，**不渲染 0%** |

> **采纳率分母只算已评审的**。把 `DRAFT` 算进分母会让"模型生成得好不好"和"人有没有去评审"两件事混在一个数字里——demo 数据下 `acceptRate=0.727`（12/22）与 `strictAcceptRate=0.545`（12/30）差得很远，就是这个原因。

#### `GET /api/metrics/acceptance?groupBy=day`

响应 `data` = `AcceptancePointVO[]`：

`key`（日期，`yyyy-MM-dd`）, `generatedCount, reviewedCount, acceptedCount, editedCount, rejectedCount, acceptRate, editedRate, rejectRate, hasReviewData`

- 口径与 `/overview` 同源。
- **分母 0 的点比率返回 `0` 且 `hasReviewData=false`**，前端显示「暂无评审数据」，**不渲染 0%**——0% 会被读成"一条都没采纳"，与"没人评审"是两件事。

#### `GET /api/metrics/reject-reasons`

响应 `data` = `RejectReasonPointVO[]`：`{code, label, count, ratio}`。

- **只按 `code` 聚合**，未知归 `OTHER`，`reason_text` **永不参与**。
- **0 行返回 `[]`**（不是 `null`），前端空态「暂无驳回记录」。

#### `GET /api/metrics/cost?groupBy=task|day|model`

响应 `CostVO`：

```json
{
  "groupBy": "task",
  "points": [{ "key": "...", "taskNo": "...", "promptTokens": 0, "completionTokens": 0, "costMicro": 0, "callCount": 0 }],
  "totalCostMicro": 0, "totalPromptTokens": 0, "totalCompletionTokens": 0,
  "unitCostMicro": 0, "acceptedCaseCount": 0,
  "costZeroReasons": [{ "label": "..." }]
}
```

- 严格 `SUM(llm_call_log.cost_micro)`，**不在读取侧按 `model_price` 现算**。
- 三视角求和与直接求和的差值必须为 `0`。
- 成本 `0` 但 token ≠ `0` 时带成因标注（`model_price` 为 0/0、模型未登记价格、mock provider 等）。
- `llm_call_log` **没有 `doc_id`**，`docId` 筛选须 `JOIN gen_task`。

#### `GET /api/metrics/quality?groupBy=day`

响应 `QualityVO`：

| 字段 | 口径 |
|---|---|
| `firstPassRate` | `count(attempts=1 AND status='SUCCESS' AND task.retry_round=0) / total_items` |
| `parseFailRate` | `count(error_code LIKE 'E_LLM_PARSE%') / count(llm_call_log)` |
| `p50Ms` / `p95Ms` | `gen_task_item.latency_ms` 的 p50/p95（**不用 avg**） |
| `generateSuccessRate` | 生成成功率（附赠项） |
| `totalItems` / `totalCalls` | 两个分母，便于前端展示"样本量太小"的提示 |

> **`firstPassRate` 里的 `retry_round=0` 不是笔误。** 人工重投会把 item 的 `attempts` 归零，第二轮一次成功又变成 `attempts=1`，不排除就会把"跑了 5 次才成功"记成"首次通过"。代价是**同一任务里第一轮就成功的子项也被一起排除**（`retry_round` 是任务级不是子项级），这是刻意偏保守。所以用户会看到"我明明有 6 条一次就成，为什么显示 4"——答案是那 2 条属于被重投过的任务（`D-70`）。
>
> **分母 `totalItems` 与 `generateSuccessRate` 不受此影响**：被重投过的任务仍计入分母，最终成功了也仍算生成成功。只有"首次通过"这一项要排除它们。

数据源仅 `gen_task_item` + `llm_call_log`，**不依赖 T10 执行结果**。

---

## 4. SSE 契约（`GET /api/tasks/{id}/stream`）

```
GET /api/tasks/12345/stream?token=<jwt>
Accept: text/event-stream
```

| 项 | 约定 |
|---|---|
| 鉴权 | `?token=`（`EventSource` 无法自定义 header）。**失败不走 HTTP 4xx**，一律 `200` + `event: error` 帧（`D-37`） |
| 超时 | `SseEmitter` timeout = 30 min；每 **20s** 发一次 `event: heartbeat` |
| `id:` 行 | **从不发**。所以浏览器手里永远没有 `Last-Event-ID`，**不可能靠事件 id 补增量** |
| 恢复 | 每次订阅必先推一帧**从 DB 现读的 `snapshot`**（单机内存不保存完整事件历史，这是刻意的简化） |
| 逐 item 明细 | **不在 snapshot 里**，恢复只能走 `GET /api/tasks/{id}/items` |

### 4.1 六种事件

| 事件 | 载荷 | 说明 |
|---|---|---|
| `snapshot` | `{taskId, taskNo, scene, status, progress, done, total, success, failed, produced, startedAt, finishedAt, errorCode, errorMsg}` | 首帧全量，从 DB 现读。客户端据此渲染，**不依赖增量拼装** |
| `progress` | **与 `snapshot` 同形**（同样 14 个字段），只是 `progress` 被按 `done/total` 现算覆盖 | `done` 变化时推，服务端节流 ≥200ms 一次 |
| `item` | `{itemId, testPointId, unitRef, status, caseCount, attempts, errorCode, errorMsg, latencyMs}` | 单个 item 终态。**`SKIPPED` 的 item 帧只有 `{itemId, unitRef, status}`**，其余字段缺失 |
| `done` | **完整 snapshot**（字段同 `snapshot`） | `status` ∈ `{SUCCESS, PARTIAL}`，随后服务端 `complete()` |
| `error` | **两种形状**，见 §4.2 | |
| `heartbeat` | `{ts}`（epoch 毫秒） | 仅用于刷新前端静默计时器 |

> **`done` 帧没有 `summary` 子对象**（`D-47`），也没有 `totalCases` / `totalCostMicro` / `avgLatencyMs` 三个字段。设计表写的是 `{taskId,status,summary:{...}}`，照那个写会拿到 `undefined`。
>
> **`progress` 帧不是精简体**：它直接复用 `snapshotOf()` 再覆盖 `progress` 一个字段。设计表写的是 `{taskId,done,total,progress,success,failed}` 六个字段，按那个写类型会漏掉 `status`/`scene`/`errorCode`——虽然不崩，但"`progress` 帧能不能用来判断终态"这个问题的答案会答错。
>
> **`snapshot` 帧的 `progress` 读的是 DB 冗余列**，执行期间该列**刻意保持 0**（只在终态落一次，避免每个 item 都写一次库）。所以运行中的 `snapshot.progress` 会是 0，**真实的进度只在 `progress` 帧里**。前端进度条应以 `progress` 帧为准，或自己按 `done/total` 算——**不要读 `snapshot.progress` 当运行进度**。

### 4.2 `error` 帧的两种形状（`D-48`）

判别方式**只有一种**：看有没有 `code` 字段。

| 形状 | 判别 | 载荷 | 来源 |
|---|---|---|---|
| ① **执行失败** | 有 `errorCode`、**无** `code` | `{taskId, errorCode, errorMsg, summary:<snapshot>}` | `ProgressPublisher#finish`，`status` ∈ `{FAILED, CANCELED}` |
| ② **订阅被拒** | 有 `code`、**无** `errorCode` | `ApiResponse.fail(...)` 同形 `{code, message, data:null, traceId}`，`code` ∈ `{40101, 40102, 40301, 40401}` | `GenTaskController#reject` → `SseErrorResponder` |

**两者都有或都没有 → 判 `unknown`，不猜。**

> **绝对不能**用 `payload.code === 0` 或 `'code' in payload` 以外的任何方式判别。把执行失败（无 `code`）当订阅被拒处理，会走 `handleAuthExpired` **把用户踢回登录页**——而任务其实只是失败了。
>
> `40101`/`40102` 必须复用 `http.ts#handleAuthExpired`（两个"token 失效出口"必须同源）；`40301` 报无权限、`40401` 报不存在，**都不跳登录**。

### 4.3 前端重连纪律

| 约束 | 原因 |
|---|---|
| **终态后必须 `es.close()`** | 服务端推完 snapshot 就 `complete()`，浏览器 `EventSource` 在 EOF 后**自动重连** → 无限循环。`onerror` 里也要判 `closed` |
| **不用 `Last-Event-ID`** | 服务端从不发 `id:`，浏览器手里永远是空值 |
| **不依赖浏览器自带重连** | 它无法退避、也分不清"断线"和"401"。自己 close、自己退避、自己 new |

退避序列：**1s → 2s → 4s → 8s → 8s → 8s → 放弃**（总尝试 6 次），放弃后置 `connection='lost'` 并停止重试。

静默超时阈值 = **2 × 服务端心跳 tick**（40s），不写字面量。取 1 倍会在正常连接上误杀——心跳与订阅起点不对齐，最坏情况订阅后要等满 20s 才收到第一帧。

### 4.4 已知限制

`SseEmitterRegistry` 是**进程内** `ConcurrentHashMap`，多实例部署下必须换成 Redis Pub/Sub 或网关广播。本项目单机部署，**明确列为已知限制而非缺陷**。

---

## 5. 未交付端点

| # | 端点 | 状态 | 原因 | 前端当前行为 |
|---|---|---|---|---|
| #48 | `GET /api/metrics/execution` | **未交付** | 待 T10 数据；表在 V1 已建但 0 行 | 看板不出现该 Tab |

`#28 POST /api/tasks/{id}/retry` 已交付（见 §3.6），原先登记的"缺 item 级重投状态机语义"已随 §3.3 那两条 `PARTIAL/FAILED → RUNNING` 边落地而闭合。

`metrics/execution` 是**刻意的**，不是遗漏：交付即空态，且不满足任何一条验收。

---

## 6. 枚举取值速查

| 枚举 | 取值 |
|---|---|
| `DocType` | 见 `GET /api/dict/doc-types` |
| `ParseStatus` | `PENDING` / `PARSED` / `FAILED` |
| `CaseType` | 见 `GET /api/dict/case-types` |
| `CasePriority` | 见 `GET /api/dict/priorities` |
| `CaseStatus` | `DRAFT` / `ACCEPTED` / `EDITED` / `REJECTED` |
| `TaskStatus` | `PENDING` / `RUNNING` / `SUCCESS` / `PARTIAL` / `FAILED` / `CANCELED` |
| `TaskScene` | `TESTPOINT_EXTRACT` / `CASE_GENERATE` |
| `ItemStatus`（`gen_task_item.status`） | `PENDING` / `RUNNING` / `SUCCESS` / `FAILED` / `SKIPPED`（**没有 `PARTIAL`**） |
| `TestPointStatus` | `ACTIVE` / `DISABLED` / `SUPERSEDED` |
| `RiskLevel` | 见 `GET /api/dict/risk-levels` |
| `ExecutionStatus`（`execution_result.status`） | `PASSED` / `FAILED` / `SKIPPED` |
| `ExecutionSourceType` | `JUNIT_XML` / `CSV` |
| `TriageSource` | 见 `GET /api/dict/triage-sources`（含 `MANUAL`） |
| `ReviewAction` | `ACCEPT` / `EDIT` / `REJECT`——**接口层只接受前两个** |

> 上表里写"见字典接口"的，**不要在前端硬编码**——用 `GET /api/config/public` 或 `GET /api/dict/{type}` 取。字典是唯一真源，硬编码一份等于制造第二份真源。
>
> `gen_task.status` 有 `PARTIAL`，`gen_task_item.status` **没有**。`PARTIAL` 是任务级聚合结果（部分 item 失败），不是 item 的状态。

---

## 7. 前端调用纪律

1. **所有请求走 `api/http.ts`**。组件里**不得**出现裸 `axios.get` 或自己拼 `API_BASE`——只有走统一出口才拿得到 401 处理、`code !== 0` 归一化与 `traceId` 透出。
2. **`code === 0` 时拦截器已解包 `data`**，所以 `api/*.ts` 的泛型 `T` 是业务数据。`responseType: 'blob'` 例外（返回完整 `AxiosResponse`）。
3. **multipart 必须显式声明 `Content-Type: multipart/form-data`**（两个上传端点，同一写法）。
4. **空串筛选一律转 `undefined` 再发**（`sourceType`、`category`、`status` 等）。传空串是"等于空串"过滤，结果必然是空列表。
5. **字典接口必须容忍失败**：下拉退化为只有「全部」，**不能整页报错**——列表数据本身还是能看的。
6. **`post<T>` 的泛型是断言不是契约**。`tsc` 通过不代表后端真返回这个形状——`D-58` 的整页崩就是这么来的。契约变更必须同时改三处：后端返回、前端类型、前端渲染。
7. **导出必须走 `downloadOrThrow`**，不能盲设 blob 直接下载。
8. **`Long` ID 是字符串**，`PageResult.total` 是数字。不要统一按一种处理。

---

## 8. 参考

| 文档 | 用途 |
|---|---|
| `01-architecture.md` §4.2 | 端点表的设计意图（含本文档已订正的偏差） |
| `01-architecture.md` §8.1 | 统一响应体、错误码、HTTP 状态码策略的设计原文 |
| `01-architecture.md` §11.1 | `D-01`~`D-69` 全部实施偏差的登记与裁决 |
| `03-runbook.md` | 每个错误码的处置动作、手工修数据、只能跑真实 MySQL 的清单 |
| `frontend/src/types/*.ts` | 前端侧的类型声明（已按实现修正过，可作二次校验） |
