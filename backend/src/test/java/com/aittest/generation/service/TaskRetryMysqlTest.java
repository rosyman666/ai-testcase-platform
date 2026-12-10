package com.aittest.generation.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.aittest.common.BizException;
import com.aittest.common.ErrorCode;
import com.aittest.generation.domain.GenTask;
import com.aittest.generation.domain.GenTaskItem;
import com.aittest.generation.mapper.GenTaskItemMapper;
import com.aittest.generation.mapper.GenTaskMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

/**
 * 重投失败子项（{@code POST /api/tasks/{id}/retry}，§4.2 #28）的<b>落库</b>契约锁（MySQL-only）。
 *
 * <p><b>为什么这条必须连真库</b>：{@code GenTaskRetryTest} 用 mock 只能验证"传进去的参数对不对"，
 * 而本端点最容易出错的地方恰恰在 SQL 里——{@code attempts = 0}、{@code next_run_at = nowUtc}、
 * {@code deadline_at = now + 30min}、{@code finished_at = NULL} 这些<b>只存在于 XML 的赋值</b>。
 * 少写一行不会有任何编译错误、单测也照绿，症状是"点了重试，任务立刻超时 / 子项一次都跑不了"。
 * 变异验证也依赖这一层：把 {@code attempts = 0} 删掉，只有这里会红。</p>
 *
 * <p><b>本类锁的五件事</b>：</p>
 * <ol>
 *   <li>{@code deadline_at} 被重置到 now+30min，且<b>重投后不再被超时回收器选中</b>
 *       （夹具故意把旧 deadline 设在一天前，正是 30 分钟前创建的任务的现场）；</li>
 *   <li>子项 {@code attempts} 归零、{@code next_run_at} 回到 now、{@code status='PENDING'}，
 *       {@code error_code}/{@code worker_id}/{@code started_at}/{@code finished_at}/
 *       {@code latency_ms}/{@code degraded} 全部复位；</li>
 *   <li><b>累计成本不清零</b>（{@code prompt_tokens}/{@code completion_tokens}/{@code cost_micro}）——
 *       重投前那几次调用是真花了钱的，清零会让成本看板少算；</li>
 *   <li>任务侧 {@code retry_round + 1}、{@code finished_at}/{@code error_code} 清空、
 *       {@code done_items}/{@code failed_items} 扣减、{@code progress} 重算；</li>
 *   <li>{@code onlyFailed=false} 才连 {@code SKIPPED} 一起重投，且 {@code failed_items}
 *       只扣 FAILED 那部分。</li>
 * </ol>
 *
 * <p><b>本类验的是 {@code retry()} 落库写了什么（SQL 级契约），不是"重投后调度器会不会接手"</b>：
 * 后者属于端到端链路，由 {@code ApiSmokeTest} 覆盖。正因为如此，本类把
 * {@code GenTaskDispatcher} 换成 mock（见字段注释）——真调度器每 500ms 会把刚写回
 * {@code PENDING} 的子项认领成 {@code RUNNING}，那些 {@code isEqualTo("PENDING")} /
 * {@code isZero()} 断言就变成在赌"读的那一刻没有别人写"。这条 mock <b>不能删</b>。</p>
 *
 * <p><b>数据隔离</b>：所有行按 {@code taskNo} 前缀 {@code T-RETRY-} 造，{@link #cleanUp()}
 * 按 taskId 级联删除自己造的行（先子表后主表，不关外键检查）。</p>
 *
 * <p><b>运行方式</b>：
 * <pre>{@code
 * IT_DB_PASSWORD=your_password mvn test -Dtest=TaskRetryMysqlTest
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
@EnabledIf("com.aittest.generation.service.TaskRetryMysqlTest#mysqlAvailable")
class TaskRetryMysqlTest {

    private static final Logger log = LoggerFactory.getLogger(TaskRetryMysqlTest.class);

    private static final String DB_PASSWORD_ENV = "IT_DB_PASSWORD";

    /** 造数用的单号前缀，便于人工核对与清理。 */
    private static final String TASK_NO_PREFIX = "T-RETRY-";

    private static final ZoneOffset UTC = ZoneOffset.UTC;

    @Autowired
    private GenTaskService genTaskService;

    @Autowired
    private GenTaskMapper genTaskMapper;

    @Autowired
    private GenTaskItemMapper genTaskItemMapper;

    @Autowired
    private DataSource dataSource;

    /**
     * 把调度器换成 mock —— <b>这一行不能删</b>，删了本类会变回竞态。
     *
     * <p><b>为什么</b>：{@code GenTaskDispatcher} 带 {@code @Scheduled(fixedDelay = 500)}，
     * 每 500ms 认领 `status='PENDING' AND next_run_at <= now` 的子项。{@code @SpringBootTest}
     * 的上下文里它是活的；{@code retry()} 把子项写回 {@code PENDING} 并提交返回之后，
     * 到本类 {@code selectById} 断言之间的几毫秒里，调度器可能已经把它们认领成
     * {@code RUNNING}（并写 {@code worker_id}/{@code started_at}），CI 上稳定复现为
     * {@code expected: "PENDING" but was: "RUNNING"}。</p>
     *
     * <p><b>这改了"别的线程"写进库的值</b>，所以那些断言测的其实是"读的那一刻世界里
     * 没有别人"—— 一个测试不该依赖别的线程的时序。把 bean 换成 mock 之后，
     * {@code ScheduledAnnotationBeanPostProcessor} 扫到的目标类是 Mockito 生成的子类，
     * 它的 {@code poll()} 是<b>不带注解的覆写方法</b>（{@code @Scheduled} 不被覆写继承），
     * 于是这个定时任务根本不会被注册。</p>
     *
     * <p><b>为什么不是"更真实地让调度器跑"</b>：本类要验的是 {@code retry()} 落库<b>写了什么</b>
     * （SQL 级契约：{@code attempts} 归零、{@code deadline_at} 重置、成本不清零）。
     * "重投后调度器会不会接手、接手后能不能跑完"是端到端行为，由 {@code ApiSmokeTest}
     * 用真调度器覆盖。<b>两层各管一件事</b>——为了"更真实"留活调度器，只会让 SQL 契约
     * 的断言变成概率题；反过来给生产代码加 {@code enabled} 开关，则是让产品为测试让步。</p>
     *
     * <p><b>也不要改成放宽断言</b>（{@code isIn(...)} / {@code isNotNull()}）：
     * 那等于承认"这条子项可能已经是 RUNNING"，而重投的契约就是"写回 PENDING 等认领"——
     * 放宽之后，{@code status} 写错成 {@code RUNNING} 这种真 bug 就再也测不出来了。</p>
     */
    @MockBean
    private GenTaskDispatcher dispatcher;

    /** 本次造出的 taskId，供 {@link #cleanUp()} 精确清理。 */
    private static final List<Long> CREATED_TASK_IDS = new ArrayList<>();

    /** 静态清理拿 DataSource 用的线程局部（JUnit 每个测试一个新实例，AfterAll 是静态方法）。 */
    private static final ThreadLocal<DataSource> HOLDER = new ThreadLocal<>();

    static boolean mysqlAvailable() {
        String pwd = System.getenv(DB_PASSWORD_ENV);
        if (pwd == null || pwd.isBlank()) {
            log.warn("未检测到 {}，跳过重投落库验收（MySQL-only，§4.2 #28）："
                    + "设 IT_DB_PASSWORD=<本机MySQL密码> 后重跑即可覆盖"
                    + "「deadline 是否重置」「attempts 是否归零」「成本是否被误清零」等 SQL 级断言",
                    DB_PASSWORD_ENV);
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
            log.warn("[RETRY-IT] 测试数据已清理：taskIds={}", CREATED_TASK_IDS);
        } catch (SQLException e) {
            log.warn("[RETRY-IT] 清理测试数据失败（不影响断言结果）", e);
        }
        CREATED_TASK_IDS.clear();
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    @Test
    @DisplayName("重投后：deadline 重置（不再被回收）、attempts 归零、成本保留、任务计数与时间戳自洽")
    void retryResetsEverythingExceptAccumulatedCost() {
        HOLDER.set(dataSource);
        LocalDateTime oldDeadline = LocalDateTime.now(UTC).minusDays(1);
        // 夹具与线上"创建 30 分钟后才点重试"的现场一致：total=4 done=4 success=2 failed=2
        long taskId = insertTask("PARTIAL", 4, 4, 2, 2, oldDeadline);

        long okOne = insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        long okTwo = insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        // 失败 item 跑满 3 次、且 next_run_at 停在"退避中"的未来时刻
        long badOne = insertItem(taskId, "FAILED", 3, LocalDateTime.now(UTC).plusMinutes(30));
        long badTwo = insertItem(taskId, "FAILED", 3, LocalDateTime.now(UTC).plusMinutes(30));

        LocalDateTime before = LocalDateTime.now(UTC);
        int requeued = genTaskService.retry(taskId, null, true);
        LocalDateTime after = LocalDateTime.now(UTC);

        assertThat(requeued).as("实际重投条数来自 UPDATE 的 affected rows").isEqualTo(2);

        GenTask task = genTaskMapper.selectById(taskId);
        assertThat(task.getStatus()).isEqualTo("RUNNING");
        assertThat(task.getRetryRound()).as("retry_round + 1").isEqualTo(1);
        assertThat(task.getFinishedAt()).as("任务又在跑了，完成时间必须清掉").isNull();
        assertThat(task.getErrorCode()).as("上一轮的错误码不能带进下一轮").isEmpty();
        assertThat(task.getErrorMsg()).isEmpty();
        assertThat(task.getDoneItems()).as("4 - 2 条被重投").isEqualTo(2);
        assertThat(task.getFailedItems()).isZero();
        assertThat(task.getSuccessItems()).as("成功数不变").isEqualTo(2);
        assertThat(task.getProgress()).as("(2*100/4)=50，与 ProgressPublisher 同口径").isEqualTo(50);

        // deadline：等值附近（DB 是 DATETIME(3)，留 1s 容差），且是本用例的核心——
        // 不重置的话它仍是 oldDeadline，下面那条"不再被回收"的断言立刻红
        assertThat(task.getDeadlineAt())
                .as("deadline_at 必须重置为 now + 30 分钟")
                .isBetween(before.plusMinutes(30).minusSeconds(1), after.plusMinutes(30).plusSeconds(1));
        assertThat(genTaskMapper.selectExpiredTaskIds(LocalDateTime.now(UTC)))
                .as("重投后任务不能被超时回收器选中——这正是'点了重试立刻超时'的现场")
                .doesNotContain(taskId);

        for (long failedItemId : new long[] {badOne, badTwo}) {
            GenTaskItem item = genTaskItemMapper.selectById(failedItemId);
            assertThat(item.getStatus()).isEqualTo("PENDING");
            assertThat(item.getAttempts()).as("不归零的话，跑满 3 次的 item 重投后一次都跑不了").isZero();
            assertThat(item.getNextRunAt())
                    .as("next_run_at 必须回到 now，不能停在旧的退避时刻")
                    .isBetween(before.minusSeconds(1), after.plusSeconds(1));
            assertThat(item.getErrorCode()).isEmpty();
            assertThat(item.getErrorMsg()).isEmpty();
            assertThat(item.getWorkerId()).isEmpty();
            assertThat(item.getStartedAt()).isNull();
            assertThat(item.getFinishedAt()).isNull();
            assertThat(item.getLatencyMs()).isZero();
            assertThat(item.getDegraded()).isZero();
            // 累计成本是"钱已经花掉了"的事实，重投不清零（清了就没有任何地方能还原）
            assertThat(item.getPromptTokens()).isEqualTo(1200);
            assertThat(item.getCompletionTokens()).isEqualTo(340);
            assertThat(item.getCostMicro()).isEqualTo(8800L);
        }
        assertThat(genTaskItemMapper.selectById(okOne).getStatus())
                .as("成功子项不参与重投").isEqualTo("SUCCESS");
        assertThat(genTaskItemMapper.selectById(okTwo).getStatus()).isEqualTo("SUCCESS");
        log.warn("[RETRY-IT] 重投成功 taskId={} requeued={} deadline={}",
                taskId, requeued, task.getDeadlineAt());
    }

    @Test
    @DisplayName("onlyFailed=true 只重投 FAILED，SKIPPED 原样保留")
    void onlyFailedTrueLeavesSkippedAlone() {
        HOLDER.set(dataSource);
        long taskId = insertTask("PARTIAL", 4, 4, 2, 1, LocalDateTime.now(UTC).minusDays(1));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        long failedItem = insertItem(taskId, "FAILED", 3, LocalDateTime.now(UTC));
        long skippedItem = insertItem(taskId, "SKIPPED", 0, LocalDateTime.now(UTC));

        int requeued = genTaskService.retry(taskId, null, true);

        assertThat(requeued).isEqualTo(1);
        assertThat(genTaskItemMapper.selectById(failedItem).getStatus()).isEqualTo("PENDING");
        assertThat(genTaskItemMapper.selectById(skippedItem).getStatus())
                .as("onlyFailed=true 时 SKIPPED 不该被重投").isEqualTo("SKIPPED");
        GenTask task = genTaskMapper.selectById(taskId);
        assertThat(task.getDoneItems()).isEqualTo(3);
        assertThat(task.getFailedItems()).isZero();
        assertThat(task.getProgress()).as("3*100/4=75").isEqualTo(75);
    }

    @Test
    @DisplayName("onlyFailed=false：SKIPPED 一起重投，但 failed_items 只扣 FAILED 那一条")
    void onlyFailedFalseAlsoRequeuesSkippedWithoutOverDecrementingFailed() {
        HOLDER.set(dataSource);
        long taskId = insertTask("PARTIAL", 4, 4, 2, 1, LocalDateTime.now(UTC).minusDays(1));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        long failedItem = insertItem(taskId, "FAILED", 3, LocalDateTime.now(UTC));
        long skippedItem = insertItem(taskId, "SKIPPED", 0, LocalDateTime.now(UTC));

        int requeued = genTaskService.retry(taskId, null, false);

        assertThat(requeued).as("FAILED 1 + SKIPPED 1").isEqualTo(2);
        assertThat(genTaskItemMapper.selectById(failedItem).getStatus()).isEqualTo("PENDING");
        assertThat(genTaskItemMapper.selectById(skippedItem).getStatus()).isEqualTo("PENDING");
        GenTask task = genTaskMapper.selectById(taskId);
        assertThat(task.getDoneItems()).isEqualTo(2);
        assertThat(task.getFailedItems())
                .as("只扣 FAILED 那条；把 SKIPPED 也从失败数里减掉会让任务行与明细对不上")
                .isZero();
        assertThat(task.getProgress()).isEqualTo(50);
    }

    @Test
    @DisplayName("没有可重投的子项 → 40001，任务状态与计数一行都不改")
    void nothingToRequeueLeavesTaskUntouched() {
        HOLDER.set(dataSource);
        // 脏数据现场：任务 FAILED 但子项全是 SUCCESS（线上由并发收尾/人工改库可能出现）。
        // 关键是"选不出可重投的子项"时绝不能把任务改成 RUNNING 却没有任何 item 可跑。
        long taskId = insertTask("FAILED", 2, 2, 2, 0, LocalDateTime.now(UTC).minusDays(1));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));
        insertItem(taskId, "SUCCESS", 1, LocalDateTime.now(UTC).minusMinutes(50));

        BizException ex = catchThrowableOfType(
                () -> genTaskService.retry(taskId, null, true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).isEqualTo("没有可重投的子项");
        GenTask task = genTaskMapper.selectById(taskId);
        assertThat(task.getStatus()).isEqualTo("FAILED");
        assertThat(task.getRetryRound()).isZero();
        assertThat(task.getDeadlineAt()).as("没重投就不该动 deadline").isNotNull();
    }

    // ------------------------------------------------------------------
    // 造数
    // ------------------------------------------------------------------

    /**
     * 造一条任务行（{@code doc_id} 留 NULL：DDL 允许，避免为一个状态机测试去造文档）。
     *
     * @param status     任务状态
     * @param total      item 总数
     * @param done       已完成数
     * @param success    成功数
     * @param failed     失败数
     * @param deadlineAt 旧 deadline（故意设在过去，模拟"创建很久后才点重试"）
     * @return 任务 id
     */
    private long insertTask(String status, int total, int done, int success, int failed,
                            LocalDateTime deadlineAt) {
        GenTask task = new GenTask();
        task.setTaskNo(TASK_NO_PREFIX + System.nanoTime() + "-" + status);
        task.setScene("CASE_GENERATE");
        task.setDocId(null);
        task.setProvider("mock");
        task.setModel("mock-model");
        task.setStatus(status);
        task.setTotalItems(total);
        task.setDoneItems(done);
        task.setSuccessItems(success);
        task.setFailedItems(failed);
        task.setProducedItems(0);
        task.setAcceptedCases(0);
        task.setProgress(total <= 0 ? 0 : (int) Math.round(done * 100.0 / total));
        task.setRetryRound(0);
        // 上一轮留下的错误：重投后必须被清空
        task.setErrorCode(failed > 0 ? "E_LLM_UPSTREAM" : "");
        task.setErrorMsg(failed > 0 ? ("有 " + failed + " 条子项失败") : "");
        task.setDeadlineAt(deadlineAt);
        task.setStartedAt(deadlineAt);
        task.setFinishedAt(deadlineAt.plusMinutes(5));
        genTaskMapper.insert(task);
        CREATED_TASK_IDS.add(task.getId());
        return task.getId();
    }

    /**
     * 造一条子项行。
     *
     * <p>{@code FAILED} 的夹具带满"上一轮留下的痕迹"：{@code attempts=3}（已跑满）、
     * {@code error_code}/{@code error_msg}/{@code worker_id}/{@code started_at}/
     * {@code finished_at}/{@code latency_ms}/{@code degraded} 全部非默认，
     * 以及累计 token 与成本——重投后除成本外都必须复位，否则断言会红。</p>
     *
     * @param taskId    所属任务
     * @param status    状态
     * @param attempts  已尝试次数
     * @param nextRunAt 下次可认领时间
     * @return 子项 id
     */
    private long insertItem(long taskId, String status, int attempts, LocalDateTime nextRunAt) {
        boolean failed = "FAILED".equals(status);
        GenTaskItem item = new GenTaskItem();
        item.setTaskId(taskId);
        item.setTestPointId(null);
        item.setUnitRef(null);
        item.setStatus(status);
        item.setAttempts(attempts);
        item.setCaseCount(0);
        item.setDegraded(failed ? 1 : 0);
        item.setErrorCode(failed ? "E_LLM_UPSTREAM" : "");
        item.setErrorMsg(failed ? "上游超时" : "");
        item.setPromptTokens(failed ? 1200 : 0);
        item.setCompletionTokens(failed ? 340 : 0);
        item.setCostMicro(failed ? 8800L : 0L);
        item.setLatencyMs(failed ? 4210 : 0);
        item.setNextRunAt(nextRunAt);
        item.setWorkerId(failed ? "worker-it-1" : "");
        item.setStartedAt(failed ? LocalDateTime.now(UTC).minusMinutes(40) : null);
        item.setFinishedAt(failed ? LocalDateTime.now(UTC).minusMinutes(39) : null);
        genTaskItemMapper.insert(item);
        return item.getId();
    }

    private static void exec(Connection c, String sql, Long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }
}
