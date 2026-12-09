# 03 · 运行手册（Runbook）

> 面向两类人：**第一次跑起来的人**（§1–§2）和**出事时在排查的人**（§3–§6）。
>
> 排查时先看 §4「症状 → 根因」表，定位不到再按错误码查 §3。**§5「手工修数据」和 §6「只能跑真实 MySQL 的清单」不要跳过**——这两节记的都是"看起来一切正常、实际上已经坏了"的情形。

---

## 1. 启动与停止

### 1.1 前置条件

| 依赖 | 版本 | 为什么卡这个版本 |
|---|---|---|
| MySQL | **8.0+** | 用到 `FOR UPDATE SKIP LOCKED`、`DATETIME(3)`、`utf8mb4_0900_ai_ci`。5.7 起不来，MariaDB 未验证 |
| JDK | 17+ | Spring Boot 3 要求 |
| Node | 18+ | Vite 5 要求 |
| Maven | **3.6.3+** | Spring Boot 3 的下限；实测 3.9.9。仓库**未带 mvnw wrapper**，需自行安装（`mvn -v` 确认） |

**MySQL 必须显式设置 `sql_mode`**，不能依赖版本默认值：

```sql
-- 连上 MySQL 后执行，确认输出含 STRICT_TRANS_TABLES 与 ONLY_FULL_GROUP_BY
SELECT @@GLOBAL.sql_mode;
```

缺 `STRICT_TRANS_TABLES` 的后果不是报错，而是**静默截断**：120 个字符写进 `VARCHAR(100)` 会被悄悄砍成 100 后返回成功，应用层以为存好了，前端展示却少了尾巴。这类脏数据只有等导出 Excel 被业务发现。`40004` / `40902` 两个错误码**整套映射都建立在 strict 模式上**，没有它这两个码永不触发。

需要显式设置时（写进 `my.cnf` 的 `[mysqld]` 段，不要只在会话里 `SET`）：

```ini
[mysqld]
sql_mode = STRICT_TRANS_TABLES,ONLY_FULL_GROUP_BY,NO_ZERO_IN_DATE,NO_ZERO_DATE,ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION
default-time-zone = '+00:00'
```

> **`default-time-zone = '+00:00'` 也建议显式写**。应用侧已经用 `forceConnectionTimeZoneToSession=true` 把每个会话钉在 `+00:00`，但**人工连库的连接不受它管**（见 §5）。

### 1.2 配置 `.env`

仓库根有 `.env.example`，复制成 `.env` 后填 `DB_PASSWORD`：

```bash
cp .env.example .env
```

`.env` 已被 `.gitignore` 忽略。它由 `application.yml` 里的 `spring.config.import: optional:file:./.env` 载入，**这是"克隆即跑"的关键**，也是 `D-68` 的成因：`.env` 存在时会给 `${DB_PASSWORD}` 之类的占位符兜底，所以 prod profile 的"缺密码必须启动失败"在开发机上**永远绿**——为此单独加了 `ProdCredentialGuard`，只认 OS 环境变量与 `-D` 系统属性。

### 1.3 一键启动（推荐）

```bash
scripts/init-demo.sh
```

它做五件事：建库（若不存在）→ 探测 demo 配置 → 启动后端 → 等健康检查通过 → 打印入口地址。

**换端口用 `APP_PORT`，不是 `SERVER_PORT`**：

```bash
APP_PORT=18080 scripts/init-demo.sh
```

> 为什么 `SERVER_PORT` 无效：`backend/pom.xml` 给 `spring-boot:run` 配了 `<jvmArguments>-Dserver.port=${app.port}</jvmArguments>`，**系统属性优先级高于环境变量**，`SERVER_PORT` 会被这个 `-D` 直接覆盖。这个坑的表现是"脚本去 18080 等健康检查，后端却起在 8080，90 秒后超时"。

### 1.4 手动四步（等价流程）

```bash
# 1) 建库（只需一次）
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS ai_testcase DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"

# 2) 起后端（Flyway 自动建表 + 载入 demo 数据）
cd backend && SPRING_PROFILES_ACTIVE=dev,demo mvn spring-boot:run

# 3) 起前端（另开一个终端）
cd frontend && npm install && npm run dev

# 4) 打开 http://localhost:5173 ，默认账号 admin / admin123
```

`dev,demo` 两个 profile 的分工：`dev` 是常规开发配置，`demo` **只做一件事**——把 Flyway 的 `locations` 从 `classpath:db/migration` 扩到加上 `classpath:db/demo`，让 `V100__demo_data.sql` 被执行。

**不加 `demo` 不是空库**：业务迁移（`V1`~`V7`）里自带种子数据——默认账号（`V3`）、枚举字典与 `model_price`（`V2`）。所以能登录、能上传文档、能跑全链路，只是没有现成的文档/用例/任务/执行结果，指标看板全 0。**要"打开就有曲线"必须加 `demo`。**

### 1.5 停止与重置

```bash
# 停后端：Ctrl-C。若进程残留（timeout 杀掉脚本但 mvn 子进程还在）
netstat -ano | grep LISTENING | grep ":8080"     # 找到 PID
taskkill //PID <pid> //F                          # Windows
# 或
lsof -ti:8080 | xargs kill -9                     # macOS / Linux

# 回到干净状态（要求手输库名确认）
scripts/reset-db.sh

# 跳过确认（CI / 演示前重置）
scripts/reset-db.sh --yes

# 同时清掉 uploads/ 与 exports/
scripts/reset-db.sh --yes --purge-files
```

> **为什么 `--purge-files` 要单独给**：`doc_source.storage_path` 指向 `uploads/` 下的真实文件。只清库不清文件，会留下"库里有行、文件也在，但没人引用"的孤儿文件；反过来只清文件不清库，会让所有文档的"重新解析"永久失败（现象是"文件不存在"，很容易被当成代码 bug 查很久）。两种都要清时才用 `--purge-files`。

---

## 2. 启动自检清单

启动完成后按顺序跑这四条，**四条都过才算真的起来了**。

### 2.1 时区自检：`[TZ-GUARD]` 期望 0 条

```bash
grep -c '\[TZ-GUARD\]' <启动日志>
```

**期望 `0`。** 配置正确时这条 WARN 根本不该出现。

**反向验证（必须做一次，否则等于没验证）**：把 JDBC URL 里的 `forceConnectionTimeZoneToSession` 删掉，重启，`grep -c` **期望 ≥ 1**，日志形如：

```
[TZ-GUARD] session.time_zone=SYSTEM expected=+00:00 -> 时间字段可能整体偏移，请检查 connectionTimeZone/forceConnectionTimeZoneToSession
```

验证完记得改回去。

> **为什么必须做反向验证**：`TimezoneGuard` 本身只是 `log.warn`。一旦日志级别把它压掉，"有时区自检"就退化成"有个类叫 TimezoneGuard"——**比没有更危险**，因为它会让人以为已经免疫了。
>
> 配套的硬约束：`application-prod.yml` 与启动参数里**不得把日志级别调到 WARN 以上**（`root: error` 之类会把整条 WARN 吞掉），**不得新增 `logback-spring.xml` 之外的日志配置文件去覆盖级别**。prod profile 的 `logging.level.root: WARN` 是允许的下限，`com.aittest: INFO` 保证业务日志仍可见。

### 2.2 健康检查

```bash
curl -s --noproxy '*' http://localhost:8080/api/health
```

```json
{"code":0,"message":"ok","data":{"status":"UP","dbOk":true,"provider":"mock","model":"mock-model","time":"..."},"traceId":""}
```

`status=UP` 且 `dbOk=true` 才算通过。**`DEGRADED` 时 HTTP 仍是 200**，别按状态码判。

> **`--noproxy '*'` 不是可有可无的**：机器上设了 `http_proxy` / `https_proxy` 环境变量时，`curl` 会把 `localhost` 的请求也发给代理，结果是连不上或拿到代理的错误页。`scripts/_lib.sh` 的健康检查也带了同样的参数——两处都是刻意加的。
>
> **两个健康端点别混**：`scripts/init-demo.sh` 轮询的是 `/actuator/health`（Actuator 原生，返回 `{"status":"UP"}`），人工核对业务状态用 `/api/health`（返回 `dbOk` / `provider` / `model`）。后者是业务接口，白名单放行、不鉴权。

### 2.3 数据库连接与迁移

启动日志里应能看到 Flyway 的迁移记录，`Successfully applied N migrations`。若显示 `0 migrations` 且表已存在，是 `baseline-on-migrate: true` 生效，正常。

`flyway.clean-disabled: true`、`out-of-order: false`、`validate-on-migrate: true` 是刻意的：**迁移只许前进**，已 apply 的脚本 checksum 被锁死，改一个字符就启动失败。要改表结构请**新增**一个迁移，不要改历史脚本。

### 2.4 登录

打开 `http://localhost:5173`，用 `admin` / `admin123` 登录。

**如果登录成功但立刻又被打回登录页**，看 §4.1。

---

## 3. 错误码 → 处置动作

统一响应体是 `{code, message, data, traceId}`。**业务错误一律 HTTP 200 + `code != 0`**，只有 `401`/`403`/`404`/`429` 用真实状态码。所以判断成败只能看 `code`。

报障时把 `traceId` 一起给后端——它是 `MDC` 里的链路 ID，能直接 grep 到那一次请求的全部日志。

### 3.1 参数与鉴权（`40xxx`）

| 码 | 含义 | 常见触发 | 处置 |
|---|---|---|---|
| `40001` | 参数校验失败 | 表单必填项为空、字段超长、`statuses`/`groupBy`/`packageName` 非法、建任务缺 `scene`、review 传 `EDIT` | 按 `message` 改参数。**不要重试**——同样的请求会同样失败 |
| `40002` | 必填参数缺失 | 驳回未选原因、批量评审 `ids` 为空、导出缺 `taskId`、字典 `type` 为空 | 补参数。注意它和 `40001` 的区别是**语义**：`40002` 是"该给的没给"，`40001` 是"给了但不合法" |
| `40003` | 没有可处理的数据 | 导出无匹配用例、导出超单次上限（默认 5000 条） | 加筛选条件收窄范围。**不是错误，是范围问题** |
| `40004` | 字段内容超长 | DB `1406 Data too long` 的应用侧映射 | 缩短字段。**若这个码从不出现而脏数据却在进库 → `sql_mode` 缺 `STRICT_TRANS_TABLES`**，见 §1.1 |
| `40101` | 未登录 / token 缺失 | token 未带、被清空 | 重新登录 |
| `40102` | token 过期或被篡改 | 超过 `ttl-hours`（默认 168h）、换了 `AUTH_TOKEN_SECRET` | 重新登录。**若是"每次重启都要重登"→ 见 §4.1** |
| `40301` | 无权限 | 订阅他人的任务 SSE 流 | 换自己的任务。**不要跳登录页**——token 是好的 |
| `40401` | 资源不存在 | 文档/任务/用例/批次被删或 ID 错 | 回列表刷新 |

### 3.2 文档与生成（`42xxx`）

| 码 | 含义 | 常见触发 | 处置 |
|---|---|---|---|
| `42001` | 文档解析失败 | `reparse` 解析失败；文档已软删（`message` = "文档已删除，请重新上传"） | 看 `message` 定位。**`upload` 不会返这个码**——上传时解析失败是 `code=0` + `parseStatus=FAILED` |
| `42002` | 不支持的格式或超大小 | 扩展名不在白名单、文件为空、超 20MB | 换文件。**连数据库行都不会建**，无 `data` |
| `42003` | 文档尚未解析完成 | 文档还是 `PENDING` 就发起生成 | 等解析完成再生成 |

> **`upload` 与 `reparse` 的返回形态不同，这不是不一致**：`upload` 的目的是"保存这份文档"，解析只是附带，所以解析失败是**资源的状态**（`code=0` + `parseStatus=FAILED`）；`reparse` 的目的是"再解析一次"，解析失败就是**请求失败**（`42001`）。落盘本身失败（磁盘满/权限）是 `50000`，不是 `42001`。

### 3.3 任务状态（`43xxx`）

| 码 | 含义 | 常见触发 | 处置 |
|---|---|---|---|
| `43001` | 当前任务状态不支持重试 | 对非 `PARTIAL`/`FAILED` 任务调 `POST /api/tasks/{id}/retry`；或任务态在重投期间被并发改走 | 刷新任务详情后再判断按钮可用性。两条分支共用这一个码、`message` 不同：前置不满足时带当前状态中文名，并发时是"任务状态已被并发修改，请刷新后重试"。**别和 `40901` 混**：那个是状态流转本身非法，这个是"当前不支持这个操作" |
| `43002` | 任务已超时 | 任务超 deadline | 重新发起 |

### 3.4 执行结果（`44xxx`）

| 码 | 含义 | 常见触发 | 处置 |
|---|---|---|---|
| `44001` | 执行结果文件解析失败 | XML 语法错、CSV 某行 `status` 取值非法 | `message` 里带行号。改文件后重传 |
| `44002` | 不支持的执行结果格式 | 导入非 `.xml` / `.csv` | 换文件。**只支持 JUnit XML 与 CSV** |

> 这两个码**刻意不复用 `40001`/`42002`**：失败的是**文件内容**不是表单字段，提示必须带行号、展示位置在导入弹窗。混进 `40001` 会让整个 import 流程泛红却指不出哪一行错了。

### 3.5 上游模型与内部（`50xxx`）

| 码 | 含义 | 常见触发 | 处置 |
|---|---|---|---|
| `50000` | 系统内部错误 | 未预期异常、落盘失败（磁盘满/权限） | 拿 `traceId` 查日志堆栈 |
| `50001` | 模型服务异常 | 上游 5xx / 网络错误（重试耗尽） | 稍后重试或切模型。**若抽点链路的真实码被压成它，说明撞上了已修的 `D-66`** |
| `50002` | 模型调用超时 | 上游超时 | 稍后重试或切模型 |
| `50003` | 模型服务限流 | 上游 429 | 退避后重试。**这是唯一用真实 HTTP 429 的模型错误** |
| `50004` | 输出无法解析为结构 | 3 轮结构化修复仍失败 | 看 `llm_call_log` 里的原始输出；多为提示词约束不够 |
| `50005` | 未通过结构校验 | JSON Schema 不通过（含 `minItems: 1` 的空数组） | `message` 里带字段路径（如 `[2].priority`）。改提示词或 schema |
| `50006` | 模型未产出任何内容 | 结构合法但产出为空 | **挂了 schema 时不可达**（空数组先被判 `50005`），只在无 schema 可校验时兜底 |

> `50001`~`50006` 都属"模型输出"这一族。**它们全部是 HTTP 200**，靠 `code` 区分。任务详情里的 `errorCode` 取**首个失败 item 的码**（`D-42`），不是恒 `50000`。

---

## 4. 常见故障：症状 → 根因 → 处置

### 4.1 登录成功后立刻被打回登录页

| 可能 | 判据 | 处置 |
|---|---|---|
| `AUTH_TOKEN_SECRET` 为空，每次重启换密钥 | 重启后必现；日志里能看到密钥重新生成 | 在 `.env` 写死 `AUTH_TOKEN_SECRET`。**空值降级是刻意的**（否则新克隆的仓库第一步就起不来），代价就是重启后旧 token 全失效 |
| 前端时钟比服务端快 | 浏览器 `expiresAt` 已过期 | 校时 |
| 反向代理吞了 `Authorization` 头 | 直连 8080 正常、走反代 401 | 检查反代配置 |

> 生产环境不允许这个降级：`application-prod.yml` 用 `${AUTH_TOKEN_SECRET}` **无默认值**，缺失即启动失败，由 `ProdCredentialGuard` 兜住。

### 4.2 指标看板打开是空白 / 全 0

按这个顺序查，**每一步都能排除一类原因**：

1. **是不是空库？** `SELECT COUNT(*) FROM test_case;` 为 0 → 没加 `demo` profile，或没跑 `V100__demo_data.sql`。见 §1.4。
2. **数据的时间是不是落在窗口外？** 指标默认窗口是**近 7 天**（`to` = 今天，`from` = `to - 6 天`）。demo 数据全部用 `CURDATE()`/`NOW()` 的相对时间生成，所以**任何时候跑都有曲线**；但如果有人把 demo 数据改成写死日期，过了那天看板就空了。
3. **`hasReviewData` 是不是 `false`？** 采纳率的分母是 `reviewedCount = ACCEPTED + EDITED + REJECTED`，**不含 `DRAFT`**。分母为 0 时接口返回 `0` 且 `hasReviewData=false`，前端显示「暂无评审数据」而**不渲染 0%**——这是刻意的，0% 会被读成"一条都没采纳"，与"没人评审"是两件事。
4. **成本是不是全 0？** 看 `costZeroReasons`。demo 数据用 `deepseek-chat`（`model_price` 里是 1000000/2000000 微元）才能画出非零成本曲线；`mock-model` 在种子数据里是 0/0，用它跑出来的成本**必然**是 0。
5. **`groupBy` 传错？** 白名单：`/acceptance` 只认 `day`、`/cost` 认 `task,day,model`、`/quality` 只认 `day`。传其他值返回 `40001` 并列出可选值。

### 4.3 列表点了排序没反应

**这是已知行为，不是 bug**（`D-64`）。`sort` 只在 5 个方法生效：

| 生效 | 端点 |
|---|---|
| ✅ | `GET /api/tasks`、`GET /api/cases`、`GET /api/docs`、`GET /api/testpoints`、`GET /api/docs/{id}/operations`（只认方向） |
| ❌ | `GET /api/docs/{id}/sections`（恒 `seq_no ASC`）、`GET /api/executions/{id}/results`（恒 `id ASC`）、`GET /api/executions`（恒 `created_at DESC`） |

不生效的端点**收下 `sort` 但不报错**：HTTP 200、分页体结构完好、`total` 也对，只有顺序不动。这是最难查的一类，因为没有任何错误信号。

`results` 恒 `id ASC` 有硬理由：同一次 `insertBatch` 写入的行 `created_at` **完全相同**，按时间排等于按随机顺序，翻页会重复/漏行。

### 4.4 上传成功但解析失败

`code=0` + `parseStatus=FAILED`，`parseError` 里是可读摘要，例如：

```
章节 3、7 解析失败：接口 path 长度 612 超过 500 上限
```

处置：改文档后重新上传（会命中 `file_hash` 复用原行，`doc_no` 不变），或点「重新解析」。**`reused:true` 只表示"没有新建文档行"，不表示"没有做事"**——不要因为它为 `true` 就不刷新页面。

若 `parseStatus` 停在 `PENDING` 不动：`PENDING` 态**禁止重复解析**（两个并发解析会交错执行"先删子表再插"，后者删掉前者刚插的行，症状要到抽点时才表现为"少了几条"）。等它结束，或 `reset-db.sh` 重来。

### 4.5 任务进度一直转圈 / SSE 反复重连

| 症状 | 根因 | 处置 |
|---|---|---|
| 一直转圈，无任何帧 | `EventSource` 连上了但订阅被拒 | 看浏览器 Network 里的 `event: error` 帧。**拒绝是 HTTP 200 + error 帧，不是 4xx** |
| 被踢回登录页 | 把 `error` 帧当成了鉴权失败 | `error` 帧有**两种形状**：有 `code` 是订阅被拒（`40101`/`40102`/`40301`/`40401`），有 `errorCode` 是**执行失败**。按有无 `code` 判别，判错会把"任务失败"当"token 失效" |
| 终态后无限重连 | 收到 `done` 没 `close()` | 服务端推完 snapshot 就 `complete()`，浏览器 `EventSource` 在 EOF 后自动重连。**终态后必须 `es.close()`** |
| 每 40 秒重连一次 | 静默超时误判 | 静默阈值 = 2 × 服务端心跳（20s）= 40s。改成 20s 会在正常连接上误杀——心跳与订阅起点不对齐 |
| 刷新后进度倒退 | 依赖了增量拼装 | `snapshot` 帧是**从 DB 现读的全量**，刷新必然回退到 DB 里的状态。**逐 item 明细不在 snapshot 里**，要另外拉 `GET /api/tasks/{id}/items` |

> SSE 是**有损通道**：`send` 失败只清理连接、**不重投**。所以渲染顺序必须是"**先拉全量 items，再叠 SSE 增量**"。

### 4.6 导出的 xlsx 打不开，提示文件损坏

前端把 JSON 错误体当成二进制存成了 `.xlsx`。导出端点的**失败响应是 `application/json` 的 `ApiResponse`**（HTTP 200 + `code != 0`），前端必须按 `blob.type` 判别后再决定"下载"还是"报错"。

直接看内容确认：

```bash
head -c 200 download.xlsx
```

看到 `{"code":40003,...}` 就是这个问题。对应错误码：`40003` 空集/超限、`40001` 非法入参、`40002` 缺 `taskId`、`40401` 任务不存在。

### 4.7 导出条数与预期不符

`statuses` **未传时回落 `ACCEPTED,EDITED`，不是全量**。想看全部四种状态要显式传 `statuses=DRAFT,ACCEPTED,EDITED,REJECTED`。

`cases.xlsx` 与 `junit.zip` **共用同一个 `statuses` 校验**，这是为了保证"同一任务下两份产物条数一致"。如果两者对不上，说明有人只改了一边。

### 4.8 prod profile 起不来

```
IllegalStateException: prod profile 缺少必需的外部注入项：DB_USERNAME, DB_PASSWORD, AUTH_TOKEN_SECRET
```

这是**期望行为**，不是故障。生产环境缺配置必须启动失败，而不是静默降级到本地默认值。

补齐三个变量再启动：

```bash
export DB_USERNAME=app_user
export DB_PASSWORD=******
export AUTH_TOKEN_SECRET=******
java -jar app.jar --spring.profiles.active=prod
```

> **为什么不在 yml 里做这件事**：`application.yml` 的 `spring.config.import: optional:file:./.env` 会给占位符兜底，所以清掉环境变量后 prod **仍然能启动**——这条验收在开发机上永远绿（`D-68`）。`ProdCredentialGuard` 是 `EnvironmentPostProcessor`，**只认 OS 环境变量与 `-D` 系统属性**，不读 `.env`。
>
> `application-prod.yml` 里**不允许出现任何 `${KEY:默认值}`**，一律 `${KEY}`。

### 4.9 前端测试偶发 `EPERM ... \web\<sha1>`，且用例数变小

> **本节记录的是一个已经根治的问题。** 现在 `frontend/vitest.config.ts` 固定 `singleFork`（单进程跑全部测试文件）。如果又见到下面的症状，第一件事是查这个配置有没有被人改回并行——**不要**先怀疑测试代码。

历史症状：`npm test` 报 `20 files / 169 tests` 全绿，偶尔变成下面这样：

```
Unhandled Error
Error: EPERM: operation not permitted, open '%TEMP%\E-15k0P4y9GgM9XzCi27m\web\40b9f1f3...'
 ❯ Proxy.fetch node_modules/vitest/dist/chunks/resolveConfig.rBxzbVsl.js:6643:7
```

同时 `Test Files` / `Tests` 计数**变小**（实测出现过 `19 files / 154`、`19 files / 160`、`18 files / 147`）。

**根因在 Vitest 内部，与本项目代码无关。** forks 池下 worker 读不到主进程的 module graph，所以每个模块的转换产物要由主进程写到 `os.tmpdir()/<E-随机>/<transformMode>/<sha1(id)>`，再把路径回传给 worker（`createMethodsRPC(project, { cacheFs: true })`——`cacheFs` **硬编码 `true`，没有配置项能关掉**）。写之前要先 `await mkdir(dir)`，这个 await 把「同一路径是否已在写」的去重判断和真正的 `writeFile` 拆成了两步：启动瞬间 N 个 fork 同时请求同一批公共依赖（react / MUI / testing-library），就会对**同一路径并发写**，Windows 上偶发 `EPERM`。被撞掉的文件在**模块加载阶段**就失败，所以它的用例一条都没跑，计数随之变小。

判据：栈里出现 `vitest/dist/chunks/resolveConfig*.js` + 临时目录路径，且**没有任何 `src/` 下的帧**。反过来，栈里有 `src/` 就是真失败，不要按这条处理。

**处置：把 `vitest.config.ts` 的 `poolOptions.forks.singleFork` 恢复成 `true`。**

| 曾经的临时办法 | 为什么不用 |
|---|---|
| 重跑一遍 | 治标。而且 CHANGELOG 的 Fixed 段记过更糟的形态：那次连 `Unhandled Error` 都没有，**显示全绿而实际少跑了一批**。这类"绿着但没跑全"重跑一次是发现不了的 |
| `--fileParallelism=false` | 有效但慢：实测 43s（`singleFork` 11s）。它每次都要重新 transform，而 `singleFork` 复用同一进程内的模块缓存 |
| 给 CI 加重试 | 会连真失败一起盖掉。这条错误会经 `checkUnhandledErrors` 把 `process.exitCode` 置 1（`cli-api.DqsSTaIi.js:11048`），本来就看得见 |

> **顺带一条纪律**：**别用 `npm test 2>&1 | tail -n` 看结果**。管道会吃掉退出码，上表那三种"变小的计数"在 `tail` 里长得和全绿一模一样。要看退出码就 `npm test; echo "exit=$?"`，或者看 `Test Files` 那一行的数字——**files 与 tests 两个数字都要看**。

---

## 5. 手工修数据（**这一节请务必读完再动手**）

### 5.1 为什么会写歪

全项目的时间列是 `DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)`，可变业务表还带 `ON UPDATE CURRENT_TIMESTAMP(3)`。

`CURRENT_TIMESTAMP` 取的是**会话时区**，不是"服务端统一求值、与会话无关"。应用侧靠 JDBC URL 的 `forceConnectionTimeZoneToSession=true` 把每个连接钉在 `+00:00`，所以应用写进去的永远是 UTC。

**但人工连库的连接不经过连接池。** `mysql` CLI、Navicat、DBeaver、运维脚本的默认会话都是 `SYSTEM`（本机是 `+08:00`）。此时任何 `UPDATE` 都会让 `ON UPDATE CURRENT_TIMESTAMP(3)` 写进**本地时间**。

**这不是理论风险，实施期已经踩到并留下了数据**：

```
doc_no             created_at            updated_at
D20261107-000009   2026-11-07 04:21:47   2026-11-07 12:23:03
D20261107-000008   2026-11-07 04:21:47   2026-11-07 12:23:03
```

`created_at` 是应用写的 UTC（04:21），`updated_at` 被手工会话写成了 +08（12:23）。**一行之内两个时间戳不同源**——这比"整表偏 8 小时"更难查，因为 `created_at` 看起来是对的。

而 `TimezoneTest` **抓不到它**：那条断言测的是应用连接，人工连接绕过它。

### 5.2 三条规范

| 场景 | 做法 |
|---|---|
| **用 CLI 连库** | `mysql --init-command="SET time_zone='+00:00'" -u root -p ai_testcase` |
| **用 GUI 工具**（Navicat / DBeaver / DataGrip） | 连上后**先执行一次** `SET time_zone='+00:00';`，再动任何 `UPDATE`。**每次新建连接都要重设**——会话变量不跨连接 |
| **或者：显式赋值，不依赖默认值** | 在 `UPDATE` 里把时间列写全：`updated_at = UTC_TIMESTAMP(3)` |

> **`UTC_TIMESTAMP(3)` 在这里是正确用法**。项目里被禁止的是"把它当**列 DEFAULT**"（那会造成 `DEFAULT` 与 `ON UPDATE` 双轨，见 §5.5）。人工场景下没有"应用会话"可依赖，只能显式给 UTC。

### 5.3 修完必须复核

```sql
SELECT id, updated_at, UTC_TIMESTAMP(3) AS now_utc
FROM test_case
ORDER BY updated_at DESC
LIMIT 5;
```

**`updated_at` 与 `now_utc` 的差值 > 2 秒，就是写歪了**，立即回改。

2 秒这个阈值不是拍脑袋：手工修数据到跑复核之间总有一小段延迟，正常在秒级；而写歪是**整整 8 小时（28800 秒）**，两者差三个数量级，不存在模糊地带。

### 5.4 ⚠️ "字面写 table、实际是行级"

这是本节最重要的一条，也是**最容易被误判的一条**。

`ON UPDATE CURRENT_TIMESTAMP(3)` 是**列级定义**，但它**只在行被 `UPDATE` 真正命中时才求值**。所以：

```sql
-- 只污染 id=42 这一行，其余行一个字都不动
UPDATE test_case SET title = '...' WHERE id = 42;
```

**影响面不是整表，恰好就是你正准备修的那一行。**

这意味着两件事：

1. **不存在"我只改了一行，影响面很小所以无所谓"**。你越急着修数据，越容易顺手把那一行的时间戳写歪 8 小时——而且它现在看起来"和别的行差不多"，因为只有它一个歪了。
2. **`WHERE` 漏写才是整表污染**。真出现"整表 `updated_at` 都偏 8 小时"，根因是漏了 `WHERE`，不是 `ON UPDATE` 本身。

**复核 SQL 不跑，就永远发现不了**：接口返回 200、页面渲染正常、列表排序也对（因为它按 `created_at` 排），只有审计时间悄悄错了 8 小时。

### 5.5 手工修数据时的另外两个坑

**坑一：`UPDATE` 会把 `updated_at` 抹成执行时刻，即使你只想改别的字段。**

如果某次数据修复不该改变"最后更新时间"的语义（例如修一条历史脏数据），必须显式抑制：

```sql
UPDATE test_case
SET expected = '...', updated_at = updated_at   -- ← 抑制 ON UPDATE
WHERE id = 42;
```

漏了 `updated_at = updated_at`，历史审计就被静默改写，**而且没有任何测试会红**。

**坑二：不要"顺手"把列 DEFAULT 改成 `(UTC_TIMESTAMP(3))`。**

`ON UPDATE` 子句**语法上只接受 `CURRENT_TIMESTAMP[(fsp)]`**，不接受括号表达式——`ON UPDATE (UTC_TIMESTAMP(3))` 和 `ON UPDATE UTC_TIMESTAMP(3)` 都会 `ERROR 1064`。所以"只换 DEFAULT 那一半"的结果是**双轨**：`DEFAULT` 会话无关、`ON UPDATE` 仍会话相关，同一行两列差 8 小时（实测：插入后都为 `03:42:44.493`；UPDATE 后纯表达式默认列保持 `03:42:44.493`、带 `ON UPDATE` 的列跳到 `11:42:44.497`）。

定稿方案是**全表保持 `DEFAULT CURRENT_TIMESTAMP(3)`、零 DDL 改动、靠连接层钉会话**。任何人不得以"双重保险"为由改成表达式形式；真要走那条路必须一次性全量替换 25 处默认值 + 9 张表的 `ON UPDATE`。

### 5.6 迁移脚本里的同类坑

写数据迁移时，如果 `UPDATE` 一个带 `ON UPDATE` 的表，**必须显式 `updated_at = updated_at`**，否则整个历史表的审计时间被改成迁移执行时刻，且静默。

---

## 6. 这些用例只能跑真实 MySQL

H2 被保留给"跑得快"的那部分，但**下面这些语义 H2 表达不出来**。在 H2 上跑它们得到的是"假绿灯"——**比报错更贵，因为它会被写进验收结论**。

| 依赖 | H2 的实际表现 | 后果 |
|---|---|---|
| `SELECT @@session.time_zone` | **语法错误** `[42001-232]` | 时区断言根本写不出来 |
| `UTC_TIMESTAMP(3)` | **函数不存在** `[90022-232]` | 无法与 `CURRENT_TIMESTAMP(3)` 对照，测不出会话漂移 |
| `DEFAULT CURRENT_TIMESTAMP(3)` 的**会话求值**语义 | 语义不同 | 测不出"会话是 `+08` 就写 `+08`"这件事 |
| `ON UPDATE CURRENT_TIMESTAMP(3)` 的**触发路径** | 语义不同 | 测不出"只有被命中的行才更新"（§5.4 的整条结论） |
| `FOR UPDATE SKIP LOCKED` | **能执行但语义不同**：H2 2.x 标注 `@Deprecated`，含义是"加锁失败就静默跳过、不阻塞"；MySQL 是"跳过已被其它事务锁住的行、继续返回其余行" | "8 线程不重复消费同一 item"的并发测试在 H2 上**只能测出"没有报错"，测不出"没有重复"**，结果永远绿 |
| `1406` / `1062` 错误码映射 | **错误码取值不同** | `DataIntegrityViolationException → 40004/40902` 的映射在 H2 上验的是 H2 的码，不是 MySQL 的 |
| `sql_mode` 的 `STRICT_TRANS_TABLES` | 无对应概念 | 测不出"超长是报错还是静默截断" |
| `sql_mode` 的 `ONLY_FULL_GROUP_BY` | 无对应概念 | 指标聚合 SQL 在 MySQL 上可能直接报错，H2 上却过 |
| 唯一索引与 `utf8mb4` 字符长度语义 | `VARCHAR(500)` 的**字符** vs **字节**、`utf8mb4_0900_ai_ci` 的比较规则都不同 | 测不出"612 字符的 path 超 500 上限"这类真实失败 |

**可以留在 H2 的**：

- 纯解析单测：`DocxParserTest`、`OpenApiParserTest`、`StructuredOutputParserTest`
- `ApiSmokeTest`：mock provider 全链路（不碰时区与并发认领）

**标记方式**：`@Tag("mysql")` + `@EnabledIf("全限定类名#静态方法")` 判环境变量（`IT_DB_PASSWORD` 未设置时整类跳过并**打 WARN**，不静默 skip）。

```bash
# 跑含真库用例的全量测试（注意在 backend/ 下执行）
cd backend && IT_DB_PASSWORD=****** mvn test
```

> **静默 skip 会把"没跑过"读成"跑过了"**，所以跳过必须留 WARN。
>
> **为什么不引 Testcontainers**：本机第一次拉 `mysql:8` 镜像几百 MB，而项目已要求本地必装 MySQL 8，复用本地实例零成本。代价是 CI 上这两组用例会被跳过——已用 WARN + 显式登记承接这个缺口，而不是假装覆盖了。

---

## 7. 数据重置与备份

### 7.1 演示前重置

```bash
scripts/reset-db.sh --yes            # 库回到空 + Flyway 重跑 + demo 数据重新载入
```

`reset-db.sh` 会 `DROP DATABASE` 再按 `utf8mb4` 重建，然后由 Flyway 从 `V1` 重新迁移。**加 `--purge-files` 才会清 `uploads/` 与 `exports/`**。

### 7.2 备份

```bash
mysqldump --single-transaction --set-gtid-purged=OFF \
  --default-character-set=utf8mb4 \
  -u root -p ai_testcase > backup_$(date +%Y%m%d_%H%M).sql
```

`--single-transaction` 对 InnoDB 有效，不会锁表。**不要用 `--tab`**（会在服务端写文件，需要 `secure_file_priv` 权限）。

恢复时注意时区：**导入的连接也要钉 `+00:00`**，否则 `DEFAULT` 求值可能漂。`mysqldump` 默认会带 `SET TIME_ZONE='+00:00'`，但人工编辑过的 dump 可能丢。

### 7.3 demo 数据可以手工重放

`V100__demo_data.sql` 开头有一组 `DELETE`（主键固定号段 `900001~900999`），所以**手工重放是幂等的**——直接再执行一遍不会撞主键、不会重复。

时间全部用 `CURDATE()` / `NOW()` 的相对表达式（如 `DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR`），所以**任何一天跑都有近 7 天的曲线**。改这份数据时**不要写死日期**，否则过了那天看板就空了。

---

## 8. 已知限制

| 限制 | 影响 | 现状 |
|---|---|---|
| `SseEmitterRegistry` 是**进程内** `ConcurrentHashMap` | 多实例部署下，连到实例 A 的客户端收不到实例 B 的进度 | 单机部署，**明确列为已知限制而非缺陷**。要支持多实例必须换 Redis Pub/Sub 或网关广播 |
| `GET /api/metrics/execution` 未交付 | 看板没有"执行通过率"Tab | 待 T10 数据积累 |
| `sql_mode` 缺 `STRICT_TRANS_TABLES` 时**只有文档约束、没有启动期 WARN** | 运维不会收到信号，只会看到 `40004` 永不触发而脏数据在进库 | 设计（§8.8 ③）要求打 WARN，实现侧目前只有 `TimezoneGuard`。**这是已知缺口**，人工按 §1.1 自查 |

---

## 9. 速查

```bash
# 起服务
scripts/init-demo.sh                       # 一键（含建库 + 健康检查）
APP_PORT=18080 scripts/init-demo.sh        # 换端口
cd backend && SPRING_PROFILES_ACTIVE=dev,demo mvn spring-boot:run   # 手动

# 自检
curl -s localhost:8080/api/health | jq .data.status
grep -c '\[TZ-GUARD\]' <启动日志>            # 期望 0

# 重置
scripts/reset-db.sh                        # 交互确认
scripts/reset-db.sh --yes --purge-files    # 连文件一起清

# 人工修数据（钉会话时区）
mysql --init-command="SET time_zone='+00:00'" -u root -p ai_testcase

# 复核写没写歪（差值 > 2 秒即写歪）
# SELECT id, updated_at, UTC_TIMESTAMP(3) FROM <表> ORDER BY updated_at DESC LIMIT 5;

# 跑含真库用例
cd backend && IT_DB_PASSWORD=****** mvn test
```

---

## 10. 参考

| 文档 | 用途 |
|---|---|
| `02-api.md` | 每个错误码的**触发条件**与字段级细节 |
| `01-architecture.md` §3.2.1 | 时间列默认值的完整论证（方案 A 为什么是唯一可行的） |
| `01-architecture.md` §3.2.1.2 | 绕过连接池的人工写库缺口（本手册 §5 的来源） |
| `01-architecture.md` §11.1 `D-16`/`D-18`/`D-68` | 时区方案、H2 分工、prod 凭据闸门的裁决记录 |
| `README.md` | 三步启动、目录结构、技术栈 |
