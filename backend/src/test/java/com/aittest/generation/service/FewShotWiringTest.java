package com.aittest.generation.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.aittest.doc.domain.DocSource;
import com.aittest.doc.mapper.DocSourceMapper;
import com.aittest.generation.domain.GenTask;
import com.aittest.generation.domain.GenTaskItem;
import com.aittest.generation.mapper.GenTaskItemMapper;
import com.aittest.generation.mapper.GenTaskMapper;
import com.aittest.testcase.domain.TestCase;
import com.aittest.testcase.mapper.TestCaseMapper;
import com.aittest.testpoint.domain.TestPoint;
import com.aittest.testpoint.mapper.TestPointMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * few-shot 是否真的接线（§11.1 D-46 的替代验收，MySQL-only）。
 *
 * <p><b>这条测试替换的是什么</b>：原黑盒脚本 {@code t07degrade.py} E 段用
 * "第二次生成的 {@code prompt_tokens} 是否超过第一次 15%" 来判断素材有没有进提示词。
 * 实测一条素材约 36 token，而 p1=774 时阈值是 116——增量与阈值不在一个量级，
 * 该探针<b>结构上永远判不出来</b>（D-46）。也就是说"few-shot 接线"这件事至今没被验收过。</p>
 *
 * <p><b>为什么改成二值判别</b>：不再问"多了多少 token"，改问"素材里塞一个坏输出开关，
 * 下游会不会真的坏掉"。{@code MockLlmProvider} 扫提示词全文找 {@code [[MOCK:xxx]]}，
 * 而 {@code CaseGenerateHandler#fewShotOf} 会把已采纳用例的<b>标题</b>原样渲染进
 * {@code {{few_shot}}}。于是：素材标题带 {@code [[MOCK:schema-invalid]]} →
 * 生成调用拿到不合规输出 → 必须走返修 → {@code llm_call_log} 出现
 * {@code scene=CASE_REPAIR}。<b>有 / 没有</b>，不依赖任何阈值。</p>
 *
 * <p><b>判别力靠对照组成立</b>：同一份文档、同一个测试点、同一套模板，只差"库里有没有那条
 * 已采纳素材"。若只有实验组有 {@code CASE_REPAIR} 而对照组没有，"素材进提示词"是唯一解释；
 * 反过来若两组都有，说明标记从别处进了提示词，本测试会红——这是刻意留的假阳性防线。</p>
 *
 * <p><b>为什么连真库</b>：素材是从 {@code test_case} 表里按
 * {@code status IN ('ACCEPTED','EDITED')} 查出来的（{@code TestCaseMapper#selectFewShot}）。
 * 用 mock 掉 mapper 的方式测，恰好绕过了"状态过滤写错了没有"——而这正是素材来源的唯一闸门，
 * 所以第二个用例专门证明 {@code DRAFT} 不会被当素材。</p>
 *
 * <p><b>运行方式</b>：
 * <pre>{@code
 * IT_DB_PASSWORD=your_password mvn test -Dtest=FewShotWiringTest
 * }</pre>
 *
 * @author 寇豆码
 */
@Tag("mysql")
// 不关闭 Flyway：空库上由测试自己迁移，否则本类只能在"已被 dev 建过表"的库上跑
@SpringBootTest(properties = {
        "ai.provider=mock",
        "ai.api-key="
})
@ActiveProfiles("test")
@EnabledIf("com.aittest.generation.service.FewShotWiringTest#mysqlAvailable")
class FewShotWiringTest {

    private static final Logger log = LoggerFactory.getLogger(FewShotWiringTest.class);

    private static final String DB_PASSWORD_ENV = "IT_DB_PASSWORD";

    /** 素材标题里的坏输出开关：进了提示词就必然让本次生成拿不到合规输出。 */
    private static final String MARKER = "[[MOCK:schema-invalid]]";

    private static final String SCENE_GENERATE = "CASE_GENERATE";

    private static final String SCENE_REPAIR = "CASE_REPAIR";

    @Autowired
    private CaseGenerateHandler caseGenerateHandler;
    @Autowired
    private DocSourceMapper docSourceMapper;
    @Autowired
    private TestPointMapper testPointMapper;
    @Autowired
    private GenTaskMapper genTaskMapper;
    @Autowired
    private GenTaskItemMapper genTaskItemMapper;
    @Autowired
    private TestCaseMapper testCaseMapper;
    @Autowired
    private DataSource dataSource;

    /** 本次造出的 docId / taskId，供 @AfterAll 精确清理。 */
    private static final List<Long> CREATED_DOC_IDS = new ArrayList<>();
    private static final List<Long> CREATED_TASK_IDS = new ArrayList<>();

    /** 静态清理拿 DataSource 用的线程局部（JUnit 每个测试一个实例，AfterAll 是静态方法）。 */
    private static final ThreadLocal<DataSource> HOLDER = new ThreadLocal<>();

    static boolean mysqlAvailable() {
        String pwd = System.getenv(DB_PASSWORD_ENV);
        if (pwd == null || pwd.isBlank()) {
            log.warn("未检测到 {}，跳过 few-shot 接线验收（MySQL-only，D-46）："
                    + "设 IT_DB_PASSWORD=<本机MySQL密码> 后重跑即可覆盖"
                    + "「已采纳素材是否进提示词」与「DRAFT 是否被排除」两条", DB_PASSWORD_ENV);
            return false;
        }
        return true;
    }

    @AfterAll
    static void cleanUp() {
        if (CREATED_DOC_IDS.isEmpty() && CREATED_TASK_IDS.isEmpty()) {
            return;
        }
        DataSource ds;
        try {
            ds = HOLDER.get();
        } catch (Exception ignored) {
            ds = null;
        }
        if (ds == null) {
            log.warn("[FEWSHOT-IT] 未能取得 DataSource，跳过测试数据清理（docIds={}）", CREATED_DOC_IDS);
            return;
        }
        try (Connection c = ds.getConnection()) {
            for (Long taskId : CREATED_TASK_IDS) {
                exec(c, "DELETE FROM case_review WHERE case_id IN (SELECT id FROM test_case WHERE task_id=?)", taskId);
                exec(c, "DELETE FROM test_case WHERE task_id=?", taskId);
                exec(c, "DELETE FROM llm_call_log WHERE task_id=?", taskId);
                exec(c, "DELETE FROM gen_task_item WHERE task_id=?", taskId);
                exec(c, "DELETE FROM gen_task WHERE id=?", taskId);
            }
            for (Long docId : CREATED_DOC_IDS) {
                exec(c, "DELETE FROM test_point WHERE doc_id=?", docId);
                exec(c, "DELETE FROM doc_source WHERE id=?", docId);
            }
            log.warn("[FEWSHOT-IT] 测试数据已清理：docIds={} taskIds={}", CREATED_DOC_IDS, CREATED_TASK_IDS);
        } catch (SQLException e) {
            log.warn("[FEWSHOT-IT] 清理测试数据失败（不影响断言结果）", e);
        }
        CREATED_DOC_IDS.clear();
        CREATED_TASK_IDS.clear();
    }

    @Test
    @DisplayName("已采纳素材的标题进提示词 → 本次生成必触发返修（二值判别，替代 token 差值探针）")
    void acceptedSampleReachesPromptAndTriggersRepair() {
        HOLDER.set(dataSource);
        long docId = insertDoc("fewshot-accept");
        long pointId = insertPoint(docId, "few-shot 接线：已采纳素材");

        // ① 对照组：库里没有任何 ACCEPTED/EDITED 用例 → 素材为空 → 不该出现返修
        GenTask control = insertTask(docId, "A");
        GenTaskItem controlItem = insertItem(control.getId(), pointId);
        TaskItemHandler.ItemOutcome controlOutcome = caseGenerateHandler.execute(control, controlItem);
        assertThat(controlOutcome.success()).as("对照组生成应成功").isTrue();
        assertThat(controlOutcome.produced()).as("对照组应产出用例").isPositive();

        int controlGenerate = countLog(control.getId(), SCENE_GENERATE);
        int controlRepair = countLog(control.getId(), SCENE_REPAIR);
        assertThat(controlGenerate).as("对照组应有 1 次生成调用").isEqualTo(1);
        assertThat(controlRepair).as("无素材时不应触发返修——否则本测试的判别力不成立").isZero();
        assertThat(countDegradedLog(control.getId(), SCENE_GENERATE))
                .as("无素材时 mock 应返回合规输出（degraded=0）").isZero();
        log.warn("[FEWSHOT-IT] 对照组 taskId={} 生成={} 返修={} degraded=0", control.getId(),
                controlGenerate, controlRepair);

        // ② 实验组：只多一条已采纳素材，标题带坏输出开关
        insertSample(docId, pointId, control.getId(), controlItem.getId(),
                MARKER + " few-shot 素材（已采纳）", "ACCEPTED", 99);

        GenTask experiment = insertTask(docId, "B");
        GenTaskItem experimentItem = insertItem(experiment.getId(), pointId);
        TaskItemHandler.ItemOutcome experimentOutcome = caseGenerateHandler.execute(experiment, experimentItem);
        assertThat(experimentOutcome.success()).as("实验组生成应成功（返修一轮即修好）").isTrue();
        assertThat(experimentOutcome.produced()).as("实验组应产出用例").isPositive();

        int experimentRepair = countLog(experiment.getId(), SCENE_REPAIR);
        assertThat(experimentRepair)
                .as("素材进了提示词 → 主调用拿到不合规输出 → 必须返修一轮；"
                        + "若为 0，说明 few-shot 没接线（D-46 的核心断言）")
                .isEqualTo(1);
        assertThat(countDegradedLog(experiment.getId(), SCENE_GENERATE))
                .as("主调用应被 mock 标记为降级输出（schema-invalid）——这是标记真的到了模型的第二个证据")
                .isEqualTo(1);
        assertThat(countDegradedLog(experiment.getId(), SCENE_REPAIR))
                .as("返修提示词不含素材（只有原输出/错误/schema），返修调用应是合规输出")
                .isZero();
        log.warn("[FEWSHOT-IT] 实验组 taskId={} 返修={} 主调用degraded=1 产出={}",
                experiment.getId(), experimentRepair, experimentOutcome.produced());
    }

    @Test
    @DisplayName("DRAFT 用例即使带同样标记也不会被当素材（素材来源闸门：只取 ACCEPTED/EDITED）")
    void draftSampleWithMarkerIsNotUsedAsFewShot() {
        HOLDER.set(dataSource);
        long docId = insertDoc("fewshot-draft");
        long pointId = insertPoint(docId, "few-shot 接线：DRAFT 不算素材");

        GenTask draftTask = insertTask(docId, "C");
        GenTaskItem draftItem = insertItem(draftTask.getId(), pointId);
        // 先造一条 DRAFT 素材（标题同样带标记）：若状态过滤写错，它就会进提示词并触发返修
        insertSample(docId, pointId, draftTask.getId(), draftItem.getId(),
                MARKER + " few-shot 素材（草稿，不该被用）", "DRAFT", 98);

        TaskItemHandler.ItemOutcome outcome = caseGenerateHandler.execute(draftTask, draftItem);
        assertThat(outcome.success()).as("生成应成功").isTrue();
        assertThat(outcome.produced()).as("应产出用例").isPositive();

        assertThat(countLog(draftTask.getId(), SCENE_REPAIR))
                .as("DRAFT 素材不该进提示词：出现返修说明 selectFewShot 的状态过滤被改坏了")
                .isZero();
        assertThat(countDegradedLog(draftTask.getId(), SCENE_GENERATE))
                .as("主调用应是合规输出").isZero();
        log.warn("[FEWSHOT-IT] DRAFT 负控 taskId={} 返修=0 degraded=0 产出={}",
                draftTask.getId(), outcome.produced());
    }

    // ------------------------------------------------------------------ 造数

    private long insertDoc(String prefix) {
        DocSource doc = new DocSource();
        doc.setDocNo("D" + System.nanoTime() + prefix.hashCode());
        doc.setName(prefix + ".json");
        doc.setDocType("OPENAPI_JSON");
        doc.setFileSize(0L);
        doc.setFileHash(UUID.randomUUID().toString().replace("-", ""));
        doc.setStoragePath("");
        doc.setParseStatus("PARSED");
        doc.setSectionCount(0);
        doc.setOperationCount(0);
        doc.setDeleted(0);
        docSourceMapper.insert(doc);
        CREATED_DOC_IDS.add(doc.getId());
        return doc.getId();
    }

    private long insertPoint(long docId, String title) {
        TestPoint point = new TestPoint();
        point.setDocId(docId);
        point.setTitle(title);
        point.setCategory("FUNCTIONAL");
        point.setRiskLevel("MEDIUM");
        point.setDescription("验证 few-shot 素材是否真的被渲染进提示词");
        point.setSourceRef("POST /api/widgets");
        point.setStatus("ACTIVE");
        point.setPromptVersion("case_generate.v1");
        point.setContentHash(UUID.randomUUID().toString().replace("-", ""));
        testPointMapper.insert(point);
        return point.getId();
    }

    private GenTask insertTask(long docId, String suffix) {
        GenTask task = new GenTask();
        task.setTaskNo("T" + System.nanoTime() + suffix);
        task.setScene(SCENE_GENERATE);
        task.setDocId(docId);
        task.setProvider("mock");
        task.setModel("mock-model");
        task.setStatus("RUNNING");
        task.setTotalItems(1);
        task.setDoneItems(0);
        task.setSuccessItems(0);
        task.setFailedItems(0);
        task.setAcceptedCases(0);
        task.setProgress(0);
        task.setRetryRound(0);
        task.setErrorCode("");
        task.setErrorMsg("");
        genTaskMapper.insert(task);
        CREATED_TASK_IDS.add(task.getId());
        return task;
    }

    private GenTaskItem insertItem(long taskId, long pointId) {
        GenTaskItem item = new GenTaskItem();
        item.setTaskId(taskId);
        item.setTestPointId(pointId);
        item.setStatus("RUNNING");
        item.setAttempts(0);
        item.setCaseCount(0);
        item.setDegraded(0);
        item.setErrorCode("");
        item.setErrorMsg("");
        item.setPromptTokens(0);
        item.setCompletionTokens(0);
        item.setCostMicro(0L);
        item.setLatencyMs(0);
        item.setWorkerId("fewshot-it");
        genTaskItemMapper.insert(item);
        return item;
    }

    /**
     * 造一条素材用例。
     *
     * <p>{@code seqNo} 用 90+ 的号段：正常生成占 1..N，素材若撞号会触发
     * {@code uk_test_case_item_seq} 唯一键，测试直接红在造数阶段而不是断言阶段。</p>
     */
    private void insertSample(long docId, long pointId, long taskId, long taskItemId,
                              String title, String status, int seqNo) {
        TestCase sample = new TestCase();
        sample.setTaskId(taskId);
        sample.setTaskItemId(taskItemId);
        sample.setTestPointId(pointId);
        sample.setDocId(docId);
        sample.setSeqNo(seqNo);
        sample.setTitle(title);
        sample.setPrecondition("服务已启动");
        sample.setSteps("[{\"no\":1,\"action\":\"调用接口\",\"data\":\"\"}]");
        sample.setExpected("返回 200");
        sample.setPriority("P2");
        sample.setCaseType("FUNCTIONAL");
        sample.setStatus(status);
        sample.setPromptVersion("case_generate.v1");
        sample.setModel("mock-model");
        sample.setContentHash(UUID.randomUUID().toString().replace("-", ""));
        testCaseMapper.insert(sample);
    }

    // ------------------------------------------------------------------ 查台账

    private int countLog(long taskId, String scene) {
        return queryInt("SELECT COUNT(*) FROM llm_call_log WHERE task_id=? AND scene=?", taskId, scene);
    }

    private int countDegradedLog(long taskId, String scene) {
        return queryInt("SELECT COUNT(*) FROM llm_call_log WHERE task_id=? AND scene=? AND degraded=1",
                taskId, scene);
    }

    private int queryInt(String sql, long taskId, String scene) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, taskId);
            ps.setString(2, scene);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查台账失败：" + sql, e);
        }
    }

    private static void exec(Connection c, String sql, Long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }
}
