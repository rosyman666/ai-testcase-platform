-- =============================================================================
-- V100__demo_data.sql —— 演示数据（仅 demo profile 加载，见 application-demo.yml）
--
-- 目标：**指标看板打开即有真实曲线**，任务列表有四种状态，用例评审有四种结论。
--
-- 四个不能省的设计约束（每一条都对应一种"看起来有数据、实际是假的"）：
--
-- ① 时间一律相对 NOW()/CURDATE()，不写死日期。
--    指标接口默认窗口是「近 7 天」（MetricsQuery.DEFAULT_RANGE_DAYS），写死
--    2024-01-01 的话看板永远是空的——数据在库里，但一条都查不出来。
--
-- ② 用例与台账要跨 **7 个自然日**（-6d ~ 今天）。
--    只落在一天，折线就是一个点，等于没有曲线；中间断档则会让"某天采纳率为 0"
--    变成误导。时间取 UTC 02:00~10:00，+8 小时后仍是同一个东八区自然日。
--
-- ③ llm_call_log.cost_micro 必须非 0，模型用 deepseek-chat（有真实单价）。
--    mock-model 单价是 0/0（V2 种子），用它造数据会让成本曲线是一条 0 的水平线，
--    而"差值 0 = 0"这种假绿在 T11 验收里已经被点过一次名。
--
-- ④ 状态分布精确到条：30 条用例 = 采纳 12 / 编辑 4 / 驳回 6 / 待评审 8。
--    采纳率 = 12 / (12+4+6) = 0.545，分母**不含 DRAFT**（§8.3 口径）。
--    改动任何一条 status 都会让这个数字变，验收时一眼能看出来。
--
-- 主键用固定号段 900001~900999：可读、可重放、不与运行期雪花 ID 相撞。
-- 开头那组 DELETE 是"手工重放"的保护——Flyway 只会执行一次，但有人在 GUI 里
-- 手工跑这段 SQL 时，先删自己号段再插，结果才是幂等的。
-- =============================================================================

-- ---------------------------------------------------------------- 幂等清理
DELETE FROM execution_result WHERE run_id = 900701;
DELETE FROM execution_run    WHERE id = 900701;
DELETE FROM case_review      WHERE id BETWEEN 900601 AND 900699;
DELETE FROM test_case        WHERE id BETWEEN 900501 AND 900599;
DELETE FROM gen_task_item    WHERE id BETWEEN 900401 AND 900499;
DELETE FROM llm_call_log     WHERE id BETWEEN 900901 AND 900999;
DELETE FROM gen_task         WHERE id BETWEEN 900301 AND 900399;
DELETE FROM test_point       WHERE id BETWEEN 900201 AND 900299;
DELETE FROM api_operation    WHERE id BETWEEN 900101 AND 900199;
DELETE FROM doc_source       WHERE id = 900001;

-- ---------------------------------------------------------------- 1. 文档与接口
-- storage_path 指向 uploads/demo/ 下的相对路径；演示数据不依赖磁盘上真有这个文件
-- （只有"重新解析"才会读它，而演示流程不会触发重新解析）。
INSERT INTO doc_source (id, doc_no, name, doc_type, file_size, file_hash, storage_path,
                        parse_status, parse_error, section_count, operation_count,
                        created_by, deleted, created_at, updated_at)
VALUES (900001, 'D20261201001', 'demo-widgets-openapi.json', 'OPENAPI_JSON', 4832,
        'demo0000000000000000000000000000000000000000000000000000000001',
        'demo/demo-widgets-openapi.json', 'PARSED', '', 0, 6, 1, 0,
        DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR,
        DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR);

INSERT INTO api_operation (id, doc_id, method, path, operation_id, summary, tags,
                           request_schema, response_schema, param_schema, seq_no, created_at)
VALUES
(900101, 900001, 'GET',    '/api/widgets',        'listWidgets',   '分页查询部件列表', 'widgets',
 NULL, NULL, '{"page":1,"size":20,"sort":"created_at","desc":true}', 1,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR),
(900102, 900001, 'POST',   '/api/widgets',        'createWidget',  '创建部件',         'widgets',
 '{"name":"string","type":"string","enabled":"boolean"}', NULL, NULL, 2,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR),
(900103, 900001, 'GET',    '/api/widgets/{id}',   'getWidget',     '查询部件详情',     'widgets',
 NULL, NULL, '{"id":1}', 3,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR),
(900104, 900001, 'PUT',    '/api/widgets/{id}',   'updateWidget',  '更新部件',         'widgets',
 '{"name":"string","type":"string","enabled":"boolean"}', NULL, '{"id":1}', 4,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR),
(900105, 900001, 'DELETE', '/api/widgets/{id}',   'deleteWidget',  '删除部件',         'widgets',
 NULL, NULL, '{"id":1}', 5,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR),
(900106, 900001, 'GET',    '/api/widgets/search', 'searchWidgets', '按关键字搜索部件', 'widgets',
 NULL, NULL, '{"keyword":"string","page":1,"size":20}', 6,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 1 HOUR);

-- ---------------------------------------------------------------- 2. 测试点
INSERT INTO test_point (id, doc_id, operation_id, section_id, title, category, risk_level,
                        description, source_ref, status, prompt_version, content_hash,
                        created_at, updated_at)
VALUES
(900201, 900001, 900101, NULL, '分页参数边界：pageSize=0 / 负数 / 超过上限', 'BOUNDARY', 'HIGH',
 '列表接口对 pageSize 的上下界处理，包含 0、负数与超过 100 的取值', 'GET /api/widgets',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900201',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900202, 900001, 900101, NULL, '排序字段白名单：注入 sort 非法列名', 'SECURITY', 'HIGH',
 'sort 参数若直接拼进 ORDER BY，会形成注入面；必须走列名白名单', 'GET /api/widgets',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900202',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900203, 900001, 900102, NULL, '创建接口必填字段缺失', 'EXCEPTION', 'HIGH',
 'name / type 缺失时应返回 40002 并指出字段名，而不是 500', 'POST /api/widgets',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900203',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900204, 900001, 900102, NULL, '名称长度边界：100 / 101 / 四字节字符', 'BOUNDARY', 'HIGH',
 'name 列是 VARCHAR(100)，超长必须报 1406 而不是静默截断（依赖 STRICT_TRANS_TABLES）',
 'POST /api/widgets', 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900204',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900205, 900001, 900102, NULL, '同名部件重复创建', 'FUNCTIONAL', 'MEDIUM',
 'name 无唯一约束，重复创建应成功但列表可区分；若加了唯一约束需返回 40902', 'POST /api/widgets',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900205',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900206, 900001, 900103, NULL, '详情查询不存在的主键', 'EXCEPTION', 'MEDIUM',
 '不存在的 id 应返回 40401，且不得返回 500 或空对象', 'GET /api/widgets/{id}',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900206',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900207, 900001, 900104, NULL, '并发更新同一部件', 'FUNCTIONAL', 'HIGH',
 '两个请求同时更新同一行时的覆盖顺序，验证是否具备乐观锁或版本号', 'PUT /api/widgets/{id}',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900207',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900208, 900001, 900105, NULL, '删除后详情不可见', 'FUNCTIONAL', 'MEDIUM',
 '软删与硬删对详情查询的影响；软删后应返回 40401', 'DELETE /api/widgets/{id}',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900208',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900209, 900001, 900106, NULL, '搜索关键字含 SQL 元字符', 'SECURITY', 'HIGH',
 'keyword 含单引号、百分号、下划线时的行为：前两者是注入面，后者是 LIKE 通配符', 'GET /api/widgets/search',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900209',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900210, 900001, 900106, NULL, '搜索无结果返回空数组', 'FUNCTIONAL', 'LOW',
 '无命中时返回 records=[] 与 total=0，不得返回 null 或 40401', 'GET /api/widgets/search',
 'ACTIVE', 'testpoint_extract.v1', 'demo-tp-900210',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR);

-- ---------------------------------------------------------------- 3. 生成任务
-- 1 个 SUCCESS + 3 个 PARTIAL：PARTIAL 是 gen_task.status 的取值（item 没有这个状态），
-- 每个 PARTIAL 任务里恰好有 1 个 FAILED item，失败原因用真实错误码（D-66 之后 item 级码是透传的）。
INSERT INTO gen_task (id, task_no, scene, doc_id, template_id, provider, model, status,
                      total_items, done_items, success_items, failed_items, produced_items,
                      accepted_cases, progress, retry_round, error_code, error_msg,
                      deadline_at, started_at, finished_at, created_by, created_at, updated_at)
VALUES
(900301, 'T20261201001', 'CASE_GENERATE', 900001, NULL, 'mock', 'mock-model', 'SUCCESS',
 3, 3, 3, 0, 12, 6, 100, 0, '', '', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR + INTERVAL 3 MINUTE,
 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900302, 'T20261203001', 'CASE_GENERATE', 900001, NULL, 'mock', 'mock-model', 'PARTIAL',
 2, 2, 1, 1, 8, 3, 100, 0, '', '',
 NULL, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR + INTERVAL 4 MINUTE,
 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR),
(900303, 'T20261205001', 'CASE_GENERATE', 900001, NULL, 'mock', 'mock-model', 'PARTIAL',
 2, 2, 1, 1, 6, 2, 100, 0, '', '',
 NULL, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR + INTERVAL 5 MINUTE,
 1, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR),
(900304, 'T20261206001', 'CASE_GENERATE', 900001, NULL, 'mock', 'mock-model', 'PARTIAL',
 2, 2, 1, 1, 4, 1, 100, 0, '', '',
 NULL, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR + INTERVAL 6 MINUTE,
 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR);

INSERT INTO gen_task_item (id, task_id, test_point_id, unit_ref, kept_hashes, status, attempts,
                           case_count, degraded, error_code, error_msg, prompt_tokens,
                           completion_tokens, cost_micro, latency_ms, next_run_at, worker_id,
                           started_at, finished_at, created_at, updated_at)
VALUES
(900401, 900301, 900201, 'testpoint:900201', NULL, 'SUCCESS', 1, 4, 0, '', '',
 1240, 386, 2012, 3120, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR + INTERVAL 1 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900402, 900301, 900202, 'testpoint:900202', NULL, 'SUCCESS', 1, 4, 0, '', '',
 1180, 402, 1984, 2870, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR + INTERVAL 1 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900403, 900301, 900203, 'testpoint:900203', NULL, 'SUCCESS', 1, 4, 0, '', '',
 1105, 361, 1827, 2610, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR + INTERVAL 1 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900404, 900302, 900204, 'testpoint:900204', NULL, 'SUCCESS', 2, 8, 1, '', '',
 3120, 902, 4924, 6540, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR + INTERVAL 2 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR),
(900405, 900302, 900205, 'testpoint:900205', NULL, 'FAILED', 3, 0, 0, 'E_SCHEMA_INVALID',
 '模型输出未通过结构校验：第 1 条用例 priority 不是枚举值（已用满 2 轮返修）',
 4520, 1180, 6880, 9120, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR + INTERVAL 4 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR),
(900406, 900303, 900206, 'testpoint:900206', NULL, 'SUCCESS', 1, 6, 0, '', '',
 2260, 640, 3540, 4380, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR + INTERVAL 2 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR),
(900407, 900303, 900207, 'testpoint:900207', NULL, 'FAILED', 3, 0, 0, 'E_LLM_TIMEOUT',
 '上游模型调用超时（60s），已重试 3 次仍失败', 3980, 0, 3980, 60000,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR + INTERVAL 5 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR),
(900408, 900304, 900208, 'testpoint:900208', NULL, 'SUCCESS', 1, 4, 0, '', '',
 1560, 430, 2420, 3020, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR + INTERVAL 2 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR),
(900409, 900304, 900209, 'testpoint:900209', NULL, 'FAILED', 3, 0, 0, 'E_LLM_PARSE_EXHAUSTED',
 '模型输出连续 3 次无法解析为合法 JSON（截断与围栏均未修好）', 5210, 240, 5690, 8400,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR, 'worker-demo',
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR + INTERVAL 6 MINUTE,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR);

-- ---------------------------------------------------------------- 4. 用例（30 条）
-- 状态分布：ACCEPTED 12 / EDITED 4 / REJECTED 6 / DRAFT 8
-- 日期分布：-6d ~ 今天，共 7 个自然日（见文件头 ②）
INSERT INTO test_case (id, task_id, task_item_id, test_point_id, doc_id, seq_no, title,
                       precondition, steps, expected, priority, case_type, status, confidence,
                       prompt_version, model, content_hash, junit_ref, created_at)
VALUES
-- 任务 900301 / item 900401（分页边界）：-6d 两条、-5d 两条
(900501, 900301, 900401, 900201, 900001, 1, 'pageSize=0 时按默认 20 条返回',
 '部件表存在至少 25 条数据', '[{"no":1,"action":"GET /api/widgets?pageSize=0","data":""},{"no":2,"action":"读取响应 total 与 records 长度","data":""}]',
 '返回 code=0，records 长度不超过 20，total 为真实总数', 'P1', 'BOUNDARY', 'ACCEPTED', 0.880,
 'case_generate.v1', 'mock-model', 'demo-case-900501', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900502, 900301, 900401, 900201, 900001, 2, 'pageSize=1000 被截断为上限 100',
 '部件表存在至少 120 条数据', '[{"no":1,"action":"GET /api/widgets?pageSize=1000","data":""},{"no":2,"action":"统计 records 长度","data":""}]',
 '返回 code=0，records 长度等于 100（服务端上限），不报错', 'P1', 'BOUNDARY', 'ACCEPTED', 0.910,
 'case_generate.v1', 'mock-model', 'demo-case-900502', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900503, 900301, 900401, 900201, 900001, 3, 'page 超出总页数时返回空数组',
 '部件表共 25 条，pageSize=20', '[{"no":1,"action":"GET /api/widgets?page=9&pageSize=20","data":""}]',
 '返回 code=0，records 为空数组，total 仍为 25', 'P2', 'BOUNDARY', 'EDITED', 0.760,
 'case_generate.v1', 'mock-model', 'demo-case-900503', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
(900504, 900301, 900401, 900201, 900001, 4, 'pageSize 传负数返回 40001',
 '无', '[{"no":1,"action":"GET /api/widgets?pageSize=-1","data":""}]',
 '返回 code=40001，message 指出 pageSize 不合法', 'P2', 'EXCEPTION', 'REJECTED', 0.640,
 'case_generate.v1', 'mock-model', 'demo-case-900504', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
-- 任务 900301 / item 900402（排序注入）
(900505, 900301, 900402, 900202, 900001, 1, 'sort 只接受白名单列名',
 '无', '[{"no":1,"action":"GET /api/widgets?sort=created_at","data":""},{"no":2,"action":"GET /api/widgets?sort=name","data":""}]',
 '两者均返回 code=0 且按对应列排序', 'P0', 'SECURITY', 'ACCEPTED', 0.930,
 'case_generate.v1', 'mock-model', 'demo-case-900505', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900506, 900301, 900402, 900202, 900001, 2, 'sort 含 SQL 片段被拒绝而非拼接',
 '无', '[{"no":1,"action":"GET /api/widgets?sort=id;DROP TABLE test_case","data":""}]',
 '返回 code=40001，且 test_case 表仍存在', 'P0', 'SECURITY', 'ACCEPTED', 0.950,
 'case_generate.v1', 'mock-model', 'demo-case-900506', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900507, 900301, 900402, 900202, 900001, 3, 'sort 传未知列回落默认排序',
 '无', '[{"no":1,"action":"GET /api/widgets?sort=unknown_col","data":""}]',
 '返回 code=0，按 id 升序（默认），不报错', 'P3', 'BOUNDARY', 'EDITED', 0.700,
 'case_generate.v1', 'mock-model', 'demo-case-900507', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
(900508, 900301, 900402, 900202, 900001, 4, 'sort 大小写混写是否等价',
 '无', '[{"no":1,"action":"GET /api/widgets?sort=CREATED_AT","data":""}]',
 '返回 code=0，与 sort=created_at 结果一致', 'P3', 'FUNCTIONAL', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900508', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
-- 任务 900301 / item 900403（必填校验）
(900509, 900301, 900403, 900203, 900001, 1, '缺少 name 返回 40002 并指出字段',
 '无', '[{"no":1,"action":"POST /api/widgets","data":"{\\"type\\":\\"BUTTON\\"}"}]',
 '返回 code=40002，message 含 name', 'P0', 'EXCEPTION', 'ACCEPTED', 0.900,
 'case_generate.v1', 'mock-model', 'demo-case-900509', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900510, 900301, 900403, 900203, 900001, 2, 'name 为空白串返回 40002',
 '无', '[{"no":1,"action":"POST /api/widgets","data":"{\\"name\\":\\"   \\",\\"type\\":\\"BUTTON\\"}"}]',
 '返回 code=40002（空白串按未填处理）', 'P1', 'BOUNDARY', 'ACCEPTED', 0.860,
 'case_generate.v1', 'mock-model', 'demo-case-900510', NULL,
 DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900511, 900301, 900403, 900203, 900001, 3, '缺少 name 时返回 50000',
 '无', '[{"no":1,"action":"POST /api/widgets","data":"{}"}]',
 '返回 code=50000', 'P2', 'EXCEPTION', 'REJECTED', 0.520,
 'case_generate.v1', 'mock-model', 'demo-case-900511', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
(900512, 900301, 900403, 900203, 900001, 4, '同时缺 name 与 type 只报第一个',
 '无', '[{"no":1,"action":"POST /api/widgets","data":"{}"}]',
 '返回 code=40002，message 只点名 name（校验顺序稳定）', 'P3', 'EXCEPTION', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900512', NULL,
 DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
-- 任务 900302 / item 900404（名称长度边界，8 条）：-4d 四条、-3d 四条
(900513, 900302, 900404, 900204, 900001, 1, 'name 恰好 100 字符可创建成功',
 '无', '[{"no":1,"action":"构造 100 个 ASCII 字符的 name 并 POST","data":""},{"no":2,"action":"GET 详情核对长度","data":""}]',
 '返回 code=0，详情里 name 长度等于 100', 'P1', 'BOUNDARY', 'ACCEPTED', 0.900,
 'case_generate.v1', 'mock-model', 'demo-case-900513', NULL,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 3 HOUR),
(900514, 900302, 900404, 900204, 900001, 2, 'name 101 字符返回 1406 而非静默截断',
 '库开启 STRICT_TRANS_TABLES', '[{"no":1,"action":"构造 101 个字符的 name 并 POST","data":""}]',
 '返回 code=40004（数据过长），库里不产生被截断的行', 'P0', 'BOUNDARY', 'ACCEPTED', 0.920,
 'case_generate.v1', 'mock-model', 'demo-case-900514', NULL,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 3 HOUR),
(900515, 900302, 900404, 900204, 900001, 3, 'name 含 emoji 按字符数而非字节数校验',
 '库为 utf8mb4', '[{"no":1,"action":"构造 100 个 emoji 的 name 并 POST","data":""},{"no":2,"action":"核对详情长度","data":""}]',
 '返回 code=0；若按字节计会误判为超长（每个 emoji 占 4 字节）', 'P1', 'BOUNDARY', 'ACCEPTED', 0.870,
 'case_generate.v1', 'mock-model', 'demo-case-900515', NULL,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 3 HOUR),
(900516, 900302, 900404, 900204, 900001, 4, 'name 前后空格是否被 trim',
 '无', '[{"no":1,"action":"POST name=\\" 按钮 \\"","data":""},{"no":2,"action":"GET 详情","data":""}]',
 '返回 code=0，详情 name 为 trim 后的「按钮」', 'P3', 'FUNCTIONAL', 'EDITED', 0.690,
 'case_generate.v1', 'mock-model', 'demo-case-900516', NULL,
 DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 3 HOUR),
(900517, 900302, 900404, 900204, 900001, 5, 'name 超长返回 50000',
 '无', '[{"no":1,"action":"POST 101 字符 name","data":""}]',
 '返回 code=50000', 'P2', 'BOUNDARY', 'REJECTED', 0.480,
 'case_generate.v1', 'mock-model', 'demo-case-900517', NULL,
 DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 3 HOUR),
(900518, 900302, 900404, 900204, 900001, 6, 'name 超长时数据库报错',
 '无', '[{"no":1,"action":"POST 101 字符 name","data":""}]',
 '数据库抛 1406 错误', 'P3', 'BOUNDARY', 'REJECTED', 0.450,
 'case_generate.v1', 'mock-model', 'demo-case-900518', NULL,
 DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 3 HOUR),
(900519, 900302, 900404, 900204, 900001, 7, 'name 为 0 字符返回 40002',
 '无', '[{"no":1,"action":"POST name=\\"\\"","data":""}]',
 '返回 code=40002', 'P2', 'BOUNDARY', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900519', NULL,
 DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 3 HOUR),
(900520, 900302, 900404, 900204, 900001, 8, 'name 含换行符的处理',
 '无', '[{"no":1,"action":"POST name=\\"按钮\\\\n第二行\\"","data":""}]',
 '返回 code=0，详情保留换行或按规则替换为空格', 'P3', 'FUNCTIONAL', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900520', NULL,
 DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 3 HOUR),
-- 任务 900303 / item 900406（重复名称，6 条）：-2d 三条、-1d 三条
(900521, 900303, 900406, 900205, 900001, 1, '同名部件可重复创建',
 '已存在 name=按钮 的部件', '[{"no":1,"action":"POST name=按钮","data":""}]',
 '返回 code=0，列表出现两条同名记录（id 不同）', 'P2', 'FUNCTIONAL', 'ACCEPTED', 0.850,
 'case_generate.v1', 'mock-model', 'demo-case-900521', NULL,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 3 HOUR),
(900522, 900303, 900406, 900205, 900001, 2, '同名创建后按名称搜索返回两条',
 '已存在两条 name=按钮', '[{"no":1,"action":"GET /api/widgets/search?keyword=按钮","data":""}]',
 '返回 code=0，total=2', 'P3', 'FUNCTIONAL', 'ACCEPTED', 0.810,
 'case_generate.v1', 'mock-model', 'demo-case-900522', NULL,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 3 HOUR),
(900523, 900303, 900406, 900205, 900001, 3, '同名创建返回 40902',
 '已存在 name=按钮', '[{"no":1,"action":"POST name=按钮","data":""}]',
 '返回 code=40902（唯一键冲突）', 'P2', 'EXCEPTION', 'EDITED', 0.720,
 'case_generate.v1', 'mock-model', 'demo-case-900523', NULL,
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 3 HOUR),
(900524, 900303, 900406, 900205, 900001, 4, '同名创建应返回 500',
 '无', '[{"no":1,"action":"POST name=按钮","data":""}]',
 '返回 code=500', 'P3', 'EXCEPTION', 'REJECTED', 0.400,
 'case_generate.v1', 'mock-model', 'demo-case-900524', NULL,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
(900525, 900303, 900406, 900205, 900001, 5, '大小写不同的名称是否视为同名',
 '已存在 name=Button', '[{"no":1,"action":"POST name=button","data":""}]',
 '返回 code=0（utf8mb4_0900_ai_ci 下视为同名但无唯一约束，允许创建）', 'P3', 'FUNCTIONAL', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900525', NULL,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
(900526, 900303, 900406, 900205, 900001, 6, '同名但类型不同',
 '已存在 name=按钮 type=BUTTON', '[{"no":1,"action":"POST name=按钮 type=LINK","data":""}]',
 '返回 code=0，两条记录类型不同', 'P3', 'FUNCTIONAL', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900526', NULL,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
-- 任务 900304 / item 900408（详情不存在，4 条）：-1d 两条、今天两条
(900527, 900304, 900408, 900206, 900001, 1, '查询不存在的 id 返回 40401',
 '无', '[{"no":1,"action":"GET /api/widgets/999999999","data":""}]',
 '返回 code=40401，message 指出记录不存在', 'P1', 'EXCEPTION', 'ACCEPTED', 0.890,
 'case_generate.v1', 'mock-model', 'demo-case-900527', NULL,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
(900528, 900304, 900408, 900206, 900001, 2, '查询不存在的 id 返回 500',
 '无', '[{"no":1,"action":"GET /api/widgets/999999999","data":""}]',
 '返回 code=50000', 'P2', 'EXCEPTION', 'REJECTED', 0.430,
 'case_generate.v1', 'mock-model', 'demo-case-900528', NULL,
 DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
(900529, 900304, 900408, 900206, 900001, 3, 'id 为非数字返回 40001',
 '无', '[{"no":1,"action":"GET /api/widgets/abc","data":""}]',
 '返回 code=40001（路径参数类型不符）', 'P2', 'EXCEPTION', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900529', NULL,
 CURDATE() + INTERVAL 3 HOUR),
(900530, 900304, 900408, 900206, 900001, 4, 'id 为负数返回 40401',
 '无', '[{"no":1,"action":"GET /api/widgets/-1","data":""}]',
 '返回 code=40401', 'P3', 'BOUNDARY', 'DRAFT', NULL,
 'case_generate.v1', 'mock-model', 'demo-case-900530', NULL,
 CURDATE() + INTERVAL 3 HOUR);

-- ---------------------------------------------------------------- 5. 评审台账（22 条）
-- 只有非 DRAFT 的用例有评审记录：DRAFT 若也挂台账，采纳率分母就被污染了。
INSERT INTO case_review (id, case_id, action, reject_reason_code, reason_text,
                         old_content, new_content, reviewer_id, created_at)
VALUES
(900601, 900501, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 5 HOUR),
(900602, 900502, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 5 HOUR),
(900603, 900505, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 5 HOUR),
(900604, 900506, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 5 HOUR),
(900605, 900509, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 5 HOUR),
(900606, 900510, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 5 HOUR),
(900607, 900513, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 5 HOUR),
(900608, 900514, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 5 HOUR),
(900609, 900515, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 5 HOUR),
(900610, 900521, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 5 HOUR),
(900611, 900522, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 5 HOUR),
(900612, 900527, 'ACCEPT', NULL, '', NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 5 HOUR),
-- 编辑后采纳：old/new 快照必须能 diff，所以两条都写（简化成只含变化字段的 JSON）
(900613, 900503, 'EDIT', NULL, '补充了 total 的断言，原用例只说"空数组"',
 '{"title":"page 超出总页数时返回空数组","expected":"records 为空数组"}',
 '{"title":"page 超出总页数时返回空数组","expected":"records 为空数组，total 仍为 25"}',
 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 5 HOUR),
(900614, 900507, 'EDIT', NULL, '把"不报错"改成可验证的排序结果',
 '{"expected":"返回 code=0，不报错"}',
 '{"expected":"返回 code=0，按 id 升序（默认排序）"}',
 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 5 HOUR),
(900615, 900516, 'EDIT', NULL, '补上前置条件：name 列无唯一约束',
 '{"precondition":"无"}',
 '{"precondition":"name 列无唯一约束，允许重名"}',
 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 5 HOUR),
(900616, 900523, 'EDIT', NULL, '40902 的前提是加了唯一约束，当前实现不成立，改为断言现状',
 '{"expected":"返回 code=40902（唯一键冲突）"}',
 '{"expected":"返回 code=0；当前 name 无唯一约束，允许重名"}',
 1, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 5 HOUR),
-- 驳回：6 条，覆盖 5 个不同原因码，让"驳回分布"有形状
(900617, 900504, 'REJECT', 'EXPECT_WRONG', '负数 pageSize 的实际行为是回落默认值，不是 40001',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 5 HOUR),
(900618, 900511, 'REJECT', 'EXPECT_WRONG', '缺参数返回的是 40002，不是 50000',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 5 HOUR),
(900619, 900517, 'REJECT', 'EXPECT_UNCLEAR', '只写"返回 50000"，没说清是哪一层抛的错',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 5 HOUR),
(900620, 900518, 'REJECT', 'DUPLICATE', '与 900517 是同一条用例，只是措辞不同',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 5 HOUR),
(900621, 900524, 'REJECT', 'NOT_ALIGNED', '与接口现状不符：同名创建是允许的',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 5 HOUR),
(900622, 900528, 'REJECT', 'PRECONDITION_MISSING', '缺前置条件，无法判断 500 是否可复现',
 NULL, NULL, 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 5 HOUR);

-- ---------------------------------------------------------------- 6. 执行结果（1 批 / 6 条明细）
INSERT INTO execution_run (id, run_no, task_id, name, source_type, file_name, total_count,
                          passed_count, failed_count, skipped_count, mapped_count, duration_ms,
                          created_at, updated_at)
VALUES (900701, 'R20261205001', 900301, 'demo 回归（JUnit 导入）', 'JUNIT_XML',
        'demo-junit-result.xml', 6, 3, 2, 1, 4, 12840,
        DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR,
        DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR);

INSERT INTO execution_result (id, run_id, class_name, case_name, status, duration_ms,
                              failure_message, stack_trace, case_id, failure_category,
                              triage_source, created_at)
VALUES
(900801, 900701, 'com.aittest.generated.GeneratedCase_001', 'pageSize=0 时按默认 20 条返回',
 'PASSED', 820, NULL, NULL, 900501, NULL, 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR),
(900802, 900701, 'com.aittest.generated.GeneratedCase_002', 'pageSize=1000 被截断为上限 100',
 'PASSED', 910, NULL, NULL, 900502, NULL, 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR),
(900803, 900701, 'com.aittest.generated.GeneratedCase_003', 'sort 只接受白名单列名',
 'PASSED', 760, NULL, NULL, 900505, NULL, 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR),
(900804, 900701, 'com.aittest.generated.GeneratedCase_004', 'name 101 字符返回 1406 而非静默截断',
 'FAILED', 1240, 'expected: 40004 but was: 50000',
 'java.lang.AssertionError: expected: 40004 but was: 50000\n\tat GeneratedCase_004.test(GeneratedCase_004.java:42)',
 900514, 'ASSERTION', 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR),
(900805, 900701, 'com.aittest.generated.GeneratedCase_005', '查询不存在的 id 返回 40401',
 'FAILED', 30040, 'Read timed out after 30000ms',
 'java.net.SocketTimeoutException: Read timed out\n\tat GeneratedCase_005.test(GeneratedCase_005.java:31)',
 900527, 'TIMEOUT', 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR),
(900806, 900701, 'com.aittest.generated.GeneratedCase_006', 'name 含 emoji 按字符数而非字节数校验',
 'SKIPPED', 0, '前置条件不满足：测试库未启用 utf8mb4', NULL, 900515, NULL, 'RULE',
 DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 6 HOUR);

-- ---------------------------------------------------------------- 7. 调用台账（21 条 / 跨 7 天）
-- 成本非 0 才会画出成本曲线；模型用 deepseek-chat 是因为它有真实单价（mock-model 是 0/0）。
INSERT INTO llm_call_log (id, task_id, task_item_id, trace_id, scene, provider, model,
                          prompt_tokens, completion_tokens, cost_micro, latency_ms,
                          attempt_no, status, error_code, degraded, created_at)
VALUES
(900901, 900301, 900401, 'demo-trace-0901', 'TESTPOINT_EXTRACT', 'mock', 'deepseek-chat',  980, 240, 1460, 2100, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900902, 900301, 900401, 'demo-trace-0902', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1240, 386, 2012, 3120, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 2 HOUR),
(900903, 900301, 900402, 'demo-trace-0903', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1180, 402, 1984, 2870, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 6 DAY) + INTERVAL 3 HOUR),
(900904, 900301, 900403, 'demo-trace-0904', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1105, 361, 1827, 2610, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 2 HOUR),
(900905, 900301, 900403, 'demo-trace-0905', 'CASE_REPAIR',       'mock', 'deepseek-chat', 1460, 280, 2020, 2400, 1, 'SUCCESS', '', 1, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 3 HOUR),
(900906, 900301, 900401, 'demo-trace-0906', 'TESTPOINT_EXTRACT', 'mock', 'deepseek-chat',  860, 210, 1280, 1900, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 5 DAY) + INTERVAL 4 HOUR),
(900907, 900302, 900404, 'demo-trace-0907', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1520, 460, 2440, 3600, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR),
(900908, 900302, 900404, 'demo-trace-0908', 'CASE_REPAIR',       'mock', 'deepseek-chat', 2100, 520, 3140, 4200, 2, 'SUCCESS', '', 1, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 2 HOUR),
(900909, 900302, 900405, 'demo-trace-0909', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1480, 380, 2240, 3300, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 4 DAY) + INTERVAL 3 HOUR),
(900910, 900302, 900405, 'demo-trace-0910', 'CASE_REPAIR',       'mock', 'deepseek-chat', 1620, 420, 2460, 3500, 2, 'SUCCESS', '', 1, DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 2 HOUR),
(900911, 900302, 900405, 'demo-trace-0911', 'CASE_REPAIR',       'mock', 'deepseek-chat', 1700, 440, 2580, 3700, 3, 'FAILED', 'E_SCHEMA_INVALID', 1, DATE_SUB(CURDATE(), INTERVAL 3 DAY) + INTERVAL 3 HOUR),
(900912, 900303, 900406, 'demo-trace-0912', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1380, 400, 2180, 3000, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 2 HOUR),
(900913, 900303, 900406, 'demo-trace-0913', 'TESTPOINT_EXTRACT', 'mock', 'deepseek-chat',  900, 220, 1340, 1800, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 3 HOUR),
(900914, 900303, 900407, 'demo-trace-0914', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1320, 0, 1320, 60000, 1, 'FAILED', 'E_LLM_TIMEOUT', 0, DATE_SUB(CURDATE(), INTERVAL 2 DAY) + INTERVAL 4 HOUR),
(900915, 900303, 900407, 'demo-trace-0915', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1320, 0, 1320, 60000, 2, 'FAILED', 'E_LLM_TIMEOUT', 0, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 2 HOUR),
(900916, 900304, 900408, 'demo-trace-0916', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1560, 430, 2420, 3020, 1, 'SUCCESS', '', 0, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 3 HOUR),
(900917, 900304, 900409, 'demo-trace-0917', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1720, 120, 1960, 2800, 1, 'FAILED', 'E_LLM_PARSE_EXHAUSTED', 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 4 HOUR),
(900918, 900304, 900409, 'demo-trace-0918', 'CASE_REPAIR',       'mock', 'deepseek-chat', 1800, 60, 1920, 2600, 2, 'FAILED', 'E_LLM_PARSE_EXHAUSTED', 1, DATE_SUB(CURDATE(), INTERVAL 1 DAY) + INTERVAL 5 HOUR),
(900919, 900304, 900408, 'demo-trace-0919', 'TESTPOINT_EXTRACT', 'mock', 'deepseek-chat',  840, 200, 1240, 1700, 1, 'SUCCESS', '', 0, CURDATE() + INTERVAL 1 HOUR),
(900920, 900301, 900402, 'demo-trace-0920', 'CASE_GENERATE',     'mock', 'deepseek-chat', 1260, 390, 2040, 2900, 1, 'SUCCESS', '', 0, CURDATE() + INTERVAL 2 HOUR),
(900921, 900303, 900406, 'demo-trace-0921', 'CASE_REPAIR',       'mock', 'deepseek-chat', 1580, 310, 2200, 2500, 1, 'SUCCESS', '', 1, CURDATE() + INTERVAL 3 HOUR);
