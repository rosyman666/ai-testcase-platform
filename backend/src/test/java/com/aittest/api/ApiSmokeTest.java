package com.aittest.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aittest.auth.LoginUser;
import com.aittest.auth.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 全链路冒烟测试（T13 ②，MySQL-only）：上传 → 抽点 → 生成 → 评审 → 导出 → 导入 → 指标。
 *
 * <p><b>为什么连真库</b>：这条链路横跨 Flyway 表、MyBatis-Plus 映射、异步任务引擎与审计字段，
 * 单元/mock 测不出表结构或 SQL 方言问题；H2 的 {@code SKIP LOCKED} 语义与 MySQL 不同
 * （§11.1 D-18），会让并发认领变成假绿，所以这里只跑真实 MySQL。</p>
 *
 * <p><b>CI 友好</b>：整类由环境变量 {@code IT_DB_PASSWORD} 开关控制，未设置则跳过并打 WARN；
 * provider 强制 {@code mock}，不依赖外网、不需要 API Key（T13 ③）。</p>
 *
 * <p><b>数据隔离</b>：所有写入都挂在本次上传的 docId 下，{@link #cleanUp()} 按 docId 与
 * taskId 逐表删除自己造的行，不触碰任何真实数据（fixture 文件名带 smoke 前缀便于人工核对）。</p>
 *
 * <p><b>运行方式</b>：
 * <pre>{@code
 * IT_DB_PASSWORD=your_password mvn test -Dtest=ApiSmokeTest
 * }</pre>
 *
 * @author 寇豆码
 */
@Tag("mysql")
// 这里**不关闭 Flyway**：本类的隐含前提是"表已存在"，而这个前提在全新库上不成立——
// CI 与"新机器按 README 跑一遍"都从空库开始。让测试自己迁移，"空库 → 全绿"才是一条
// 可证明的性质，而不是开发机上的巧合（同类陷阱见 §11.1 D-68）。
// 迁移位置只有 classpath:db/migration，不含 db/demo，所以跑测试不会往库里灌演示数据。
@SpringBootTest(properties = {
        "ai.provider=mock",
        "ai.api-key="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@EnabledIf("com.aittest.api.ApiSmokeTest#mysqlAvailable")
class ApiSmokeTest {

    private static final Logger log = LoggerFactory.getLogger(ApiSmokeTest.class);
    private static final String DB_PASSWORD_ENV = "IT_DB_PASSWORD";

    /** 任务终态轮询上限：60 秒，每 250ms 一次。异步引擎 @Scheduled 500ms 一轮。 */
    private static final long TASK_TIMEOUT_MS = 60_000L;
    private static final long POLL_INTERVAL_MS = 250L;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private TokenService tokenService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private DataSource dataSource;

    /** 本次测试造出的 docId / taskId，供 @AfterAll 精确清理。 */
    private static final List<Long> CREATED_DOC_IDS = new ArrayList<>();
    private static final List<Long> CREATED_TASK_IDS = new ArrayList<>();

    static boolean mysqlAvailable() {
        String pwd = System.getenv(DB_PASSWORD_ENV);
        if (pwd == null || pwd.isBlank()) {
            log.warn("未检测到 {}，跳过全链路冒烟（MySQL-only，T13 ②）："
                    + "设 IT_DB_PASSWORD=<本机MySQL密码> 后重跑即可覆盖 上传→抽点→生成→评审→导出→导入→指标", DB_PASSWORD_ENV);
            return false;
        }
        return true;
    }

    @AfterAll
    static void cleanUp() {
        if (CREATED_DOC_IDS.isEmpty() && CREATED_TASK_IDS.isEmpty()) {
            return;
        }
        // 用容器里的 DataSource 直连清理（测试末尾任务已跑完，无并发取连接竞争）。
        // 按外键依赖顺序删，只删本次造出的 id。
        DataSource ds = null;
        try {
            // 静态上下文拿不到注入字段，从线程局部保存的引用取（在 @BeforeEach 所在实例方法里赋值）
            ds = HOLDER.get();
        } catch (Exception ignored) {
            // 兜底：拿不到就跳过清理，仅记录（不会让测试失败）
        }
        if (ds == null) {
            log.warn("[SMOKE-IT] 未能取得 DataSource，跳过测试数据清理（docIds={}）", CREATED_DOC_IDS);
            return;
        }
        try (Connection c = ds.getConnection()) {
            for (Long taskId : CREATED_TASK_IDS) {
                exec(c, "DELETE er FROM execution_result er JOIN execution_run r ON er.run_id=r.id WHERE r.task_id=?", taskId);
                exec(c, "DELETE FROM execution_run WHERE task_id=?", taskId);
                exec(c, "DELETE FROM case_review WHERE case_id IN (SELECT id FROM test_case WHERE task_id=?)", taskId);
                exec(c, "DELETE FROM test_case WHERE task_id=?", taskId);
                exec(c, "DELETE FROM gen_task_item WHERE task_id=?", taskId);
                exec(c, "DELETE FROM llm_call_log WHERE task_id=?", taskId);
            }
            for (Long docId : CREATED_DOC_IDS) {
                exec(c, "DELETE FROM api_operation WHERE doc_id=?", docId);
                exec(c, "DELETE FROM doc_section WHERE doc_id=?", docId);
                exec(c, "DELETE FROM test_point WHERE doc_id=?", docId);
                exec(c, "DELETE FROM test_case WHERE doc_id=?", docId);
                exec(c, "DELETE FROM gen_task WHERE doc_id=?", docId);
                exec(c, "DELETE FROM doc_source WHERE id=?", docId);
            }
            log.warn("[SMOKE-IT] 测试数据已清理：docIds={} taskIds={}", CREATED_DOC_IDS, CREATED_TASK_IDS);
        } catch (SQLException e) {
            log.warn("[SMOKE-IT] 清理测试数据失败（不影响断言结果）", e);
        }
        CREATED_DOC_IDS.clear();
        CREATED_TASK_IDS.clear();
    }

    private static void exec(Connection c, String sql, Long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    /** 静态清理拿 DataSource 用的线程局部（JUnit 每测试一个实例，AfterAll 是静态方法）。 */
    private static final ThreadLocal<DataSource> HOLDER = new ThreadLocal<>();

    private String bearerToken() {
        TokenService.IssuedToken issued = tokenService.issue(new LoginUser(1L, "smoke", "冒烟测试"));
        return "Bearer " + issued.token();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** 轮询任务详情直到终态，返回 status；超时则断言失败。 */
    private String awaitTerminal(Long taskId, String token) throws Exception {
        long deadline = System.currentTimeMillis() + TASK_TIMEOUT_MS;
        String status = "";
        while (System.currentTimeMillis() < deadline) {
            MvcResult r = mvc.perform(get("/api/tasks/{id}", taskId).header("Authorization", token))
                    .andExpect(status().isOk()).andReturn();
            JsonNode data = body(r).path("data");
            status = data.path("status").asText("");
            if ("SUCCESS".equals(status) || "PARTIAL".equals(status)
                    || "FAILED".equals(status) || "CANCELED".equals(status)) {
                log.warn("[SMOKE-IT] 任务 {} 终态={} done={}/{} produced={}",
                        taskId, status, data.path("done").asInt(), data.path("total").asInt(),
                        data.path("produced").asInt());
                return status;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError("任务 " + taskId + " 在 " + TASK_TIMEOUT_MS + "ms 内未达终态，最后状态=" + status);
    }

    @Test
    @DisplayName("全链路：上传→抽点→生成→评审→导出→导入→指标，断言关键数值")
    void fullPipelineSmoke() throws Exception {
        HOLDER.set(dataSource);
        String token = bearerToken();

        // ① 上传 OpenAPI 文档 —— 断言解析成功且有接口
        MockMultipartFile doc = new MockMultipartFile("file", "smoke-openapi.json", "application/json",
                new ClassPathResource("fixtures/smoke-openapi.json").getInputStream());
        MvcResult up = mvc.perform(multipart("/api/docs").file(doc).header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode upData = body(up).path("data");
        long docId = upData.path("docId").asLong();
        CREATED_DOC_IDS.add(docId);
        assertThat(docId).as("上传应返回文档 ID").isPositive();
        assertThat(upData.path("parseStatus").asText()).as("OpenAPI 应解析成功").isEqualTo("PARSED");
        assertThat(upData.path("operationCount").asInt()).as("OpenAPI 应解析出接口").isPositive();
        log.warn("[SMOKE-IT] ① 上传 docId={} parseStatus={} operations={}", docId,
                upData.path("parseStatus").asText(), upData.path("operationCount").asInt());

        // ② 抽点：触发异步任务，等终态，断言抽出测试点 > 0
        MvcResult ex = mvc.perform(post("/api/testpoints/extract").param("docId", String.valueOf(docId))
                        .header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        long extractTaskId = Long.parseLong(body(ex).path("data").path("taskId").asText());
        CREATED_TASK_IDS.add(extractTaskId);
        assertThat(awaitTerminal(extractTaskId, token)).as("抽点任务应成功收敛").isIn("SUCCESS", "PARTIAL");

        MvcResult tpList = mvc.perform(get("/api/testpoints").param("docId", String.valueOf(docId))
                        .header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        JsonNode points = body(tpList).path("data").path("records");
        assertThat(points.isArray() && points.size() > 0).as("应抽出至少 1 个测试点").isTrue();
        List<Long> pointIds = new ArrayList<>();
        points.forEach(n -> pointIds.add(n.path("id").asLong()));
        log.warn("[SMOKE-IT] ② 抽点 taskId={} 测试点={} 条", extractTaskId, pointIds.size());

        // ③ 生成：用抽出的测试点建 CASE_GENERATE 任务，等终态，断言产出用例 > 0
        String genReq = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("scene", "CASE_GENERATE");
            put("docId", docId);
            put("provider", "mock");
            put("testPointIds", pointIds);
        }});
        MvcResult gen = mvc.perform(post("/api/tasks").contentType("application/json").content(genReq)
                        .header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        long genTaskId = Long.parseLong(body(gen).path("data").path("taskId").asText());
        CREATED_TASK_IDS.add(genTaskId);
        assertThat(awaitTerminal(genTaskId, token)).as("生成任务应成功收敛").isEqualTo("SUCCESS");

        MvcResult caseList = mvc.perform(get("/api/cases").param("taskId", String.valueOf(genTaskId))
                        .param("size", "100").header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        JsonNode cases = body(caseList).path("data").path("records");
        assertThat(cases.isArray() && cases.size() > 0).as("应生成至少 1 条用例").isTrue();
        long firstCaseId = cases.get(0).path("id").asLong();
        log.warn("[SMOKE-IT] ③ 生成 taskId={} 用例={} 条", genTaskId, cases.size());

        // ④ 评审：采纳第一条用例，断言 code=0
        String review = "{\"action\":\"ACCEPT\"}";
        mvc.perform(post("/api/cases/{id}/review", firstCaseId).contentType("application/json")
                        .content(review).header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("ACCEPTED"));
        log.warn("[SMOKE-IT] ④ 评审 caseId={} → ACCEPTED", firstCaseId);

        // ⑤ 导出：junit.zip 有内容（导出会把 junit_ref 固化进库供导入映射）
        MvcResult zip = mvc.perform(get("/api/export/junit.zip").param("taskId", String.valueOf(genTaskId))
                        .header("Authorization", token))
                .andExpect(status().isOk()).andReturn();
        assertThat(zip.getResponse().getContentAsByteArray().length).as("JUnit zip 不应为空").isPositive();
        log.warn("[SMOKE-IT] ⑤ 导出 junit.zip {} 字节", zip.getResponse().getContentAsByteArray().length);

        // ⑥ 导入：JUnit XML fixture，断言总数/通过/失败/跳过
        MockMultipartFile resultFile = new MockMultipartFile("file", "smoke-junit.xml", "application/xml",
                new ClassPathResource("fixtures/smoke-junit.xml").getInputStream());
        MvcResult imp = mvc.perform(multipart("/api/executions/import").file(resultFile)
                        .param("taskId", String.valueOf(genTaskId)).header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        JsonNode impData = body(imp).path("data");
        assertThat(impData.path("total").asInt()).as("导入总数").isEqualTo(3);
        assertThat(impData.path("passed").asInt()).as("通过数").isEqualTo(1);
        assertThat(impData.path("failed").asInt()).as("失败数").isEqualTo(1);
        assertThat(impData.path("skipped").asInt()).as("跳过数").isEqualTo(1);
        log.warn("[SMOKE-IT] ⑥ 导入 runId={} total={} passed={} failed={} skipped={}",
                impData.path("runId").asLong(), impData.path("total").asInt(),
                impData.path("passed").asInt(), impData.path("failed").asInt(),
                impData.path("skipped").asInt());

        // ⑦ 指标：overview 按 taskId 聚合，断言 code=0 且采纳率分母正确（1 采纳 / 1 待评审 → 1.0 或含编辑口径）
        MvcResult metrics = mvc.perform(get("/api/metrics/overview").param("taskId", String.valueOf(genTaskId))
                        .header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        JsonNode overview = body(metrics).path("data");
        assertThat(overview.isObject()).as("指标 overview 应返回对象").isTrue();

        long generated = overview.path("generatedCount").asLong();
        long reviewed = overview.path("reviewedCount").asLong();
        long draft = overview.path("draftCount").asLong();
        long acceptedCount = overview.path("acceptedCount").asLong();

        // 断言锁"口径"而不是锁"条数"：
        // 生成条数由 mock 对 prompt 文本的哈希决定（MockLlmProvider:140，
        // count = 1 + Math.floorMod(hash.hashCode(), 3)），钉死它等于把哈希函数的输出当契约——
        // prompt 里任何一处归属变化（description / source_ref 随并发竞争结果漂移）都会让它 9/10 抖动。
        // 真正要锁的是 §8.3 的口径：采纳率分母 = 已评审数，**不含 DRAFT**。
        assertThat(generated).as("mock 每个测试点至少产出一条").isGreaterThanOrEqualTo(5L);
        assertThat(draft + reviewed).as("每条用例要么待评审要么已评审，不重不漏").isEqualTo(generated);
        assertThat(draft).as("本链路只评审了 1 条，其余仍在待评审").isEqualTo(generated - 1);
        assertThat(reviewed).as("已评审数").isEqualTo(1L);
        assertThat(acceptedCount).as("采纳数").isEqualTo(1L);
        assertThat(overview.path("acceptRate").asDouble())
                .as("采纳率=1/1，若分母改成含 DRAFT 会立刻变成 1/N").isEqualTo(1.0);
        assertThat(overview.path("hasReviewData").asBoolean()).as("有评审数据").isTrue();
        log.warn("[SMOKE-IT] ⑦ 指标 generated={} reviewed={} draft={} accepted={} acceptRate={}",
                generated, reviewed, draft, acceptedCount, overview.path("acceptRate").asDouble());

        log.warn("[SMOKE-IT] 全链路 7 步全部通过");
    }
}
