package com.aittest.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.aittest.generation.domain.GenTask;
import com.aittest.generation.domain.GenTaskItem;
import com.aittest.generation.mapper.GenTaskItemMapper;
import com.aittest.generation.mapper.GenTaskMapper;
import com.aittest.metrics.dto.MetricsQuery;
import com.aittest.metrics.mapper.MetricsMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * #47 首次通过率的<b>口径</b>契约锁（MySQL-only）：{@code retry_round > 0} 的任务不计入首次通过，
 * 但仍计入分母与成功数。
 *
 * <p><b>这条要挡住的事故</b>：{@code gen_task_item.attempts} 是<b>轮内序号</b>——worker 成功时写
 * {@code attempts = 读到的值 + 1}，所以 {@code attempts = 1} 原本准确表示"第一次就成"。
 * 但 §4.2 #28 重投会把 {@code attempts} 归零（不归零则跑满 3 次的 item 重投后一次都跑不了），
 * 于是<b>一个实际跑了 4 次、第 5 次才成功的 item，重投后会被记成"首次通过"</b>——
 * 首次通过率偏乐观，而这个指标是 §8.3 里"最能体现编排质量"的那一项。
 * 归零不能改，所以判据只能加在指标侧：{@code gen_task.retry_round > 0}。
 *
 * <p><b>为什么必须连真库</b>：判据写在 {@code MetricsMapper.xml} 的 SQL 里。
 * {@code MetricsServiceTest} 是 mock 掉 mapper 的（直接喂 {@code firstPassCount}），
 * SQL 里那几个 {@code CASE WHEN} 它一行都看不见——把 {@code AND gt.retry_round = 0}
 * 删掉，那边照样全绿。这类"改了 SQL 但测试不红"的静默失效，只有真库能拦。</p>
 *
 * <p><b>判别力靠对照组</b>：两个任务 item 组成<b>完全相同</b>（2 条 {@code attempts=1} 的 SUCCESS
 * + 1 条 {@code attempts=3} 的 FAILED），唯一差别是 {@code retry_round}。
 * 于是"首次通过 2 vs 0"只可能由 {@code retry_round} 解释；同时断言两者的
 * {@code totalItems} 与 {@code successCount} 都是 3 / 2，证明只改了分子没改分母。</p>
 *
 * <p><b>运行方式</b>：
 * <pre>{@code
 * IT_DB_PASSWORD=your_password mvn test -Dtest=QualityFirstPassMysqlTest
 * }</pre>
 *
 * @author 寇豆码
 */
@Tag("mysql")
// 不关闭 Flyway：空库上由测试自己迁移（同 D-67／上一批 CI 修的那条纪律）
@SpringBootTest(properties = {
        "ai.provider=mock",
        "ai.api-key="
})
@ActiveProfiles("test")
@EnabledIf("com.aittest.metrics.QualityFirstPassMysqlTest#mysqlAvailable")
class QualityFirstPassMysqlTest {

    private static final Logger log = LoggerFactory.getLogger(QualityFirstPassMysqlTest.class);

    private static final String DB_PASSWORD_ENV = "IT_DB_PASSWORD";

    /** 造数用的单号前缀，便于人工核对与清理。 */
    private static final String TASK_NO_PREFIX = "T-Q47-";

    @Autowired
    private MetricsMapper metricsMapper;

    @Autowired
    private GenTaskMapper genTaskMapper;

    @Autowired
    private GenTaskItemMapper genTaskItemMapper;

    @Autowired
    private DataSource dataSource;

    private static final List<Long> CREATED_TASK_IDS = new ArrayList<>();

    private static final ThreadLocal<DataSource> HOLDER = new ThreadLocal<>();

    static boolean mysqlAvailable() {
        String pwd = System.getenv(DB_PASSWORD_ENV);
        if (pwd == null || pwd.isBlank()) {
            log.warn("未检测到 {}，跳过首次通过率口径验收（MySQL-only，#47）："
                    + "设 IT_DB_PASSWORD=<本机MySQL密码> 后重跑即可覆盖"
                    + "「retry_round>0 不计首次通过、但仍计入分母与成功数」", DB_PASSWORD_ENV);
            return false;
        }
        return true;
    }

    @AfterAll
    static void cleanUp() {
        DataSource ds = HOLDER.get();
        if (ds == null || CREATED_TASK_IDS.isEmpty()) {
            CREATED_TASK_IDS.clear();
            return;
        }
        try (Connection c = ds.getConnection()) {
            for (Long taskId : CREATED_TASK_IDS) {
                exec(c, "DELETE FROM gen_task_item WHERE task_id=?", taskId);
                exec(c, "DELETE FROM gen_task WHERE id=?", taskId);
            }
            log.warn("[Q47-IT] 测试数据已清理：taskIds={}", CREATED_TASK_IDS);
        } catch (SQLException e) {
            log.warn("[Q47-IT] 清理测试数据失败（不影响断言结果）", e);
        }
        CREATED_TASK_IDS.clear();
    }

    @Test
    @DisplayName("retry_round=0 计入首次通过；改成 1 后不计入，但 totalItems / successCount 不变")
    void firstPassExcludesRetriedTasksButKeepsDenominator() {
        HOLDER.set(dataSource);

        // 对照组：从没重投过（retry_round=0）
        long freshTaskId = insertTask("PARTIAL", 0);
        insertItem(freshTaskId, "SUCCESS", 1);
        insertItem(freshTaskId, "SUCCESS", 1);
        insertItem(freshTaskId, "FAILED", 3);

        // 实验组：同构成，但被重投过一轮（retry_round=1）——这 2 条 attempts=1 的 SUCCESS
        // 是"重投之后一次就成"，不是"首次通过"
        long retriedTaskId = insertTask("PARTIAL", 1);
        insertItem(retriedTaskId, "SUCCESS", 1);
        insertItem(retriedTaskId, "SUCCESS", 1);
        insertItem(retriedTaskId, "FAILED", 3);

        Map<String, Object> fresh = qualityOf(freshTaskId);
        Map<String, Object> retried = qualityOf(retriedTaskId);

        assertThat(longOf(fresh, "firstPassCount"))
                .as("没重投过的任务：2 条 attempts=1 的 SUCCESS 就是首次通过")
                .isEqualTo(2);
        assertThat(longOf(fresh, "totalItems")).isEqualTo(3);
        assertThat(longOf(fresh, "successCount")).isEqualTo(2);

        assertThat(longOf(retried, "firstPassCount"))
                .as("被重投过的任务不计入首次通过——attempts 已被重投归零，"
                        + "无法与'一次就成'区分；不排除就会让首次通过率偏乐观")
                .isZero();
        assertThat(longOf(retried, "totalItems"))
                .as("分母不变：被重投的子项仍然要进 totalItems")
                .isEqualTo(3);
        assertThat(longOf(retried, "successCount"))
                .as("成功数不变：重投后成功也仍然算生成成功")
                .isEqualTo(2);

        log.warn("[Q47-IT] fresh(taskId={}) firstPass={} total={} success={}｜"
                        + "retried(taskId={}) firstPass={} total={} success={}",
                freshTaskId, longOf(fresh, "firstPassCount"), longOf(fresh, "totalItems"),
                longOf(fresh, "successCount"),
                retriedTaskId, longOf(retried, "firstPassCount"), longOf(retried, "totalItems"),
                longOf(retried, "successCount"));
    }

    // ------------------------------------------------------------------
    // 造数 / 查询
    // ------------------------------------------------------------------

    /**
     * 查一个任务的 quality 聚合行。
     *
     * <p>时间窗用"东八区今天"往前一天，覆盖刚插入的行；{@code taskId} 过滤让聚合只覆盖本用例
     * 造的行，不受库里既有数据影响（这库是开发库，任何全表聚合断言都不可复现）。</p>
     *
     * @param taskId 任务
     * @return {@code {totalItems, firstPassCount, successCount}}
     */
    private Map<String, Object> qualityOf(long taskId) {
        // 东八区民用日：MetricsQuery 的窗口口径就是 +8 偏移，这里显式算出来，
        // 不走"默认近 7 天"，避免测试在跨零点时依赖运行时刻
        LocalDate today = LocalDateTime.now(ZoneOffset.UTC).plusHours(8).toLocalDate();
        MetricsQuery query = MetricsQuery.parse(today.minusDays(1).toString(), today.toString(),
                null, taskId, null, Clock.systemUTC());
        return metricsMapper.selectQuality(query);
    }

    private long insertTask(String status, int retryRound) {
        GenTask task = new GenTask();
        task.setTaskNo(TASK_NO_PREFIX + System.nanoTime() + "-r" + retryRound);
        task.setScene("CASE_GENERATE");
        task.setDocId(null);
        task.setProvider("mock");
        task.setModel("mock-model");
        task.setStatus(status);
        task.setTotalItems(3);
        task.setDoneItems(3);
        task.setSuccessItems(2);
        task.setFailedItems(1);
        task.setProducedItems(0);
        task.setAcceptedCases(0);
        task.setProgress(100);
        task.setRetryRound(retryRound);
        task.setErrorCode("E_LLM_UPSTREAM");
        task.setErrorMsg("有 1 条子项失败");
        task.setDeadlineAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30));
        genTaskMapper.insert(task);
        CREATED_TASK_IDS.add(task.getId());
        return task.getId();
    }

    private void insertItem(long taskId, String status, int attempts) {
        GenTaskItem item = new GenTaskItem();
        item.setTaskId(taskId);
        item.setUnitRef(null);
        item.setStatus(status);
        item.setAttempts(attempts);
        item.setCaseCount(0);
        item.setDegraded(0);
        item.setErrorCode("FAILED".equals(status) ? "E_LLM_UPSTREAM" : "");
        item.setErrorMsg("");
        item.setPromptTokens(0);
        item.setCompletionTokens(0);
        item.setCostMicro(0L);
        item.setLatencyMs(120);
        item.setNextRunAt(LocalDateTime.now(ZoneOffset.UTC));
        item.setWorkerId("");
        genTaskItemMapper.insert(item);
    }

    private static long longOf(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static void exec(Connection c, String sql, Long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }
}
