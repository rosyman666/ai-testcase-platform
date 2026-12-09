package com.aittest.generation.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.aittest.common.BizException;
import com.aittest.common.ErrorCode;
import com.aittest.common.IdGen;
import com.aittest.common.enums.TaskScene;
import com.aittest.common.enums.TaskStatus;
import com.aittest.generation.domain.GenTask;
import com.aittest.generation.domain.GenTaskItem;
import com.aittest.generation.mapper.GenTaskItemMapper;
import com.aittest.generation.mapper.GenTaskMapper;
import com.aittest.generation.support.MybatisPlusLambdaCache;
import com.aittest.testpoint.mapper.TestPointMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 重投失败子项（{@code POST /api/tasks/{id}/retry}，§4.2 #28）的契约锁。
 *
 * <p><b>本类锁的是"传进去什么值"，不是"SQL 长什么样"</b>：{@code mapper} 全是 mock，
 * 所以 {@code deadline_at} 是否真的被写进库、{@code attempts} 是否真的归零，
 * 由 {@code TaskRetryMysqlTest}（真库）负责。两层各管一件事：
 * 这里管"参数算得对不对"（等值断言 {@code deadline = now + 30min}、计数扣减、
 * 状态选择），那里管"SQL 落库了吗"（变异 {@code attempts = 0} 只有真库测得出）。</p>
 *
 * <p><b>本类要挡住的四类事故</b>（都不会抛异常，只会让用户看到错的结果）：</p>
 * <ol>
 *   <li>把 {@code SUCCESS}/{@code CANCELED}/{@code RUNNING} 也放进来重投——
 *       前两者是终态里不该有出边的那两个，后者会与在跑的 worker 抢同一条 item；</li>
 *   <li>{@code deadline_at} 被沿用旧值 → 重投后立刻被回收器判超时；</li>
 *   <li>{@code failed_items} 把 {@code SKIPPED} 也减掉 → 任务行的失败数与子项明细对不上；</li>
 *   <li>{@code affected rows = 0}（并发重投 / 选不出子项）被当成"成功重投 0 条"。</li>
 * </ol>
 *
 * @author 寇豆码
 */
@ExtendWith(MockitoExtension.class)
class GenTaskRetryTest {

    private static final Long TASK_ID = 7_400_001L;

    private static final Long DOC_ID = 9_100_001L;

    /** 冻结的"现在"：2026-11-17T03:00Z。 */
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 11, 17, 3, 0);

    @Mock
    private GenTaskMapper genTaskMapper;

    @Mock
    private GenTaskItemMapper genTaskItemMapper;

    @Mock
    private TestPointMapper testPointMapper;

    @Mock
    private IdGen idGen;

    @Mock
    private ProgressPublisher progressPublisher;

    @Mock
    private PlatformTransactionManager txManager;

    /**
     * 业务时钟（D-33）。必须是 {@code @Spy} + 真实 {@code Clock.fixed} 实例：
     * {@code @InjectMocks} 只注入 mock/spy，普通字段会被跳过、构造器收到 {@code null}；
     * 而裸 {@code @Mock Clock} 也不行（{@code LocalDateTime.now(clock)} 会调
     * {@code instant()}/{@code getZone()}，mock 返回 null → NPE）。
     */
    @Spy
    private Clock clock = Clock.fixed(FIXED_NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);

    @InjectMocks
    private GenTaskService service;

    @BeforeAll
    static void installLambdaCache() {
        // retry() 指定 itemIds 时会拼 LambdaQueryWrapper<GenTaskItem>，纯单测没有 MP 启动期扫描
        MybatisPlusLambdaCache.install();
    }

    // ------------------------------------------------------------------
    // 状态守卫
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "{0} 不允许重投")
    @EnumSource(value = TaskStatus.class, names = {"SUCCESS", "CANCELED", "RUNNING", "PENDING"})
    @DisplayName("非 PARTIAL/FAILED 一律 43001（不是 40901），且不碰 item 表、不改任务")
    void retryRejectsStatusThatIsNotRetryable(TaskStatus status) {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(status.code()));

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, null, true), BizException.class);

        // 43001 E_TASK_NOT_RETRYABLE 是 §8.1 为这个端点预留的码（此前全仓零调用点）。
        // 用 40901 会把"用户侧前置条件不满足"报成"内部状态机不变式被破坏"，前端文案
        // 与处置动作都会走错——重试一个 SUCCESS 任务不是系统内部错误。
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_TASK_NOT_RETRYABLE);
        assertThat(ex.getErrorCode().getCode()).isEqualTo(43001);
        assertThat(ex.getErrorCode().getCode())
                .as("不能退回 40901：状态机拒绝与'当前不支持重试'是两件事")
                .isNotEqualTo(40901);
        assertThat(ex.getMessage()).contains(status.label());
        verifyNoInteractions(genTaskItemMapper);
        verify(genTaskMapper, never()).markRetryStarted(any(), any(), anyInt(), anyInt(),
                anyInt(), any());
    }

    @Test
    @DisplayName("RUNNING → RUNNING 是状态机的幂等分支，必须在这一层单独拦掉（不能靠状态机）")
    void runningTaskIsRejectedEvenThoughIdempotentTransitionPasses() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.RUNNING.code()));

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, null, true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_TASK_NOT_RETRYABLE);
        // 若只依赖 assertTransition(RUNNING, RUNNING)，它会幂等放行 —— 这条断言就是那次回归的闸门
        assertThat(ex.getMessage()).contains("执行中");
        verifyNoInteractions(genTaskItemMapper);
    }

    /**
     * 穷举 6 个任务状态调 {@code retry}，断言<b>没有一条路径产出 40901</b>。
     *
     * <p>这是"43001 换掉 40901"这件事的机械证明，不是口头结论：前置的
     * {@code !from.isRetryable()} 已经在 {@code assertTransition} 之前拦掉全部非可重投状态，
     * 而剩下能走到状态机的两个状态（PARTIAL/FAILED）恰好就是白名单放行的那两个，
     * 所以 40901 在 retry 路径上不可达。将来若有人把前置检查删掉、或把白名单收窄，
     * 这条穷举会立刻红——而不是等到线上用户重试 SUCCESS 任务时看到一句
     * "非法的任务状态流转：SUCCESS → RUNNING"。</p>
     */
    @Test
    @DisplayName("retry 路径上 40901 不可达（穷举 6 个状态，一律不是 E_STATE_ILLEGAL）")
    void stateIllegalCodeIsUnreachableOnRetryPath() {
        for (TaskStatus status : TaskStatus.values()) {
            when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(status.code()));
            if (status.isRetryable()) {
                // 可重投状态会真的往下走，这里让"没有候选"兜住它，避免落到 markRetryStarted
                when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, true)).thenReturn(List.of());
            }

            Throwable thrown = catchThrowable(() -> service.retry(TASK_ID, null, true));

            assertThat(thrown).as("%s 应抛 BizException", status.code())
                    .isInstanceOf(BizException.class);
            assertThat(((BizException) thrown).getErrorCode().getCode())
                    .as("%s 的重投失败不能是 40901（状态机拒绝语义）", status.code())
                    .isNotEqualTo(40901);
        }
    }

    // ------------------------------------------------------------------
    // 任务侧：deadline / 计数 / 进度
    // ------------------------------------------------------------------

    @Test
    @DisplayName("重投延长 deadline 到 now+30min（等值断言），并按 affected rows 回填计数与进度")
    void retryExtendsDeadlineAndFixesCounters() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, true)).thenReturn(List.of(11L, 12L));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L, 12L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(2);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L, 12L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(0);
        when(genTaskMapper.markRetryStarted(eq(TASK_ID), eq("PARTIAL"), anyInt(), anyInt(),
                anyInt(), any(LocalDateTime.class))).thenReturn(1);

        int requeued = service.retry(TASK_ID, null, true);

        assertThat(requeued).isEqualTo(2);
        ArgumentCaptor<Integer> done = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> failed = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> progress = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<LocalDateTime> deadline = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(genTaskMapper).markRetryStarted(eq(TASK_ID), eq("PARTIAL"),
                done.capture(), failed.capture(), progress.capture(), deadline.capture());

        // 夹具：total=10 done=7 success=5 failed=2，重投 2 条失败项
        assertThat(done.getValue()).as("done_items 扣掉 2 条已重投（它们不再是'已完成'）").isEqualTo(5);
        assertThat(failed.getValue()).as("failed_items 扣掉 2 条失败项").isZero();
        assertThat(progress.getValue()).as("(5*100/10)=50，与 ProgressPublisher 同口径").isEqualTo(50);
        // 等值断言：注入固定时钟后，deadline 必须恰好是 now+30min。
        // 写成"在某区间内"对"没重置 deadline"（沿用创建时那个过去的时刻）是不敏感的。
        assertThat(deadline.getValue())
                .as("deadline_at 必须重置为 now + 30 分钟，否则重投后立刻被回收器判超时")
                .isEqualTo(FIXED_NOW.plusMinutes(30));
        // item 侧的 now 必须与任务侧同源（同一个 Clock 取值），否则 next_run_at 与 deadline 会差一拍
        verify(genTaskItemMapper).requeueForRetry(TASK_ID, List.of(11L, 12L), "FAILED", FIXED_NOW);
    }

    @Test
    @DisplayName("onlyFailed=false：SKIPPED 一起重投，但 failed_items 只扣 FAILED 那一条")
    void onlyFailedFalseAlsoRequeuesSkippedWithoutOverDecrementingFailed() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, false)).thenReturn(List.of(21L, 22L));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(21L, 22L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(21L, 22L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskMapper.markRetryStarted(any(), any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(1);
        ArgumentCaptor<Integer> done = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> failed = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> progress = ArgumentCaptor.forClass(Integer.class);

        int requeued = service.retry(TASK_ID, null, false);

        assertThat(requeued).isEqualTo(2);
        verify(genTaskMapper).markRetryStarted(eq(TASK_ID), eq("PARTIAL"),
                done.capture(), failed.capture(), progress.capture(), any(LocalDateTime.class));
        assertThat(done.getValue()).as("两条都已重投（FAILED + SKIPPED 都算'已完成'）").isEqualTo(5);
        assertThat(failed.getValue())
                .as("只扣 FAILED 那 1 条；把 SKIPPED 也从 failed_items 里减掉会让失败数对不上明细")
                .isEqualTo(1);
        assertThat(progress.getValue()).isEqualTo(50);
    }

    // ------------------------------------------------------------------
    // 无候选 / 并发
    // ------------------------------------------------------------------

    @Test
    @DisplayName("选不出任何子项 → 40001，且不改任务状态")
    void retryThrowsWhenNoCandidate() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.FAILED.code()));
        when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, true)).thenReturn(List.of());

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, null, true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).isEqualTo("没有可重投的子项");
        verify(genTaskItemMapper, never()).requeueForRetry(any(), anyList(), any(), any());
        verify(genTaskMapper, never()).markRetryStarted(any(), any(), anyInt(), anyInt(),
                anyInt(), any());
    }

    @Test
    @DisplayName("并发重投：affected=0 → 40001，不改任务（否则 PARTIAL 任务会莫名变 RUNNING 却没 item 可跑）")
    void concurrentRetryAffectingNothingLeavesTaskUntouched() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, true)).thenReturn(List.of(11L));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(0);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(0);

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, null, true), BizException.class);

        assertThat(ex.getErrorCode())
                .as("不能返回'成功重投 0 条'——用户会以为生效了，页面却毫无变化")
                .isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).isEqualTo("没有可重投的子项");
        verify(genTaskMapper, never()).markRetryStarted(any(), any(), anyInt(), anyInt(),
                anyInt(), any());
    }

    @Test
    @DisplayName("任务行 affected=0（状态被并发改走）→ 43001，让事务回滚而不是留下半截状态")
    void taskUpdateLosingRaceRollsBack() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectRetryCandidateIds(TASK_ID, true)).thenReturn(List.of(11L));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(11L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(0);
        when(genTaskMapper.markRetryStarted(any(), any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(0);

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, null, true), BizException.class);

        // 与"状态本来就不支持重试"同一个码：客户端处置动作都是"刷新后再说"，
        // 分两个码只会让前端多一个分支却没有不同处理。
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_TASK_NOT_RETRYABLE);
        assertThat(ex.getMessage())
                .as("消息要区分'被并发改走'与'本来不支持'，否则用户不知道该刷新还是该等")
                .contains("并发").contains("刷新");
    }

    // ------------------------------------------------------------------
    // 显式 itemIds
    // ------------------------------------------------------------------

    @Test
    @DisplayName("显式 itemIds 不做状态筛选（跳过 selectRetryCandidateIds），FAILED/SKIPPED 都接受")
    void explicitItemIdsAcceptFailedAndSkipped() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of(
                item(31L, TASK_ID, "FAILED"),
                item(32L, TASK_ID, "SKIPPED")));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(31L, 32L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(31L, 32L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskMapper.markRetryStarted(any(), any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(1);

        // onlyFailed=true 也不影响显式清单：用户点名要重投 SKIPPED，就不该被默认值否决
        int requeued = service.retry(TASK_ID, List.of(31L, 32L), true);

        assertThat(requeued).isEqualTo(2);
        verify(genTaskItemMapper, never()).selectRetryCandidateIds(any(), anyBoolean());
    }

    @Test
    @DisplayName("显式 itemIds 里混入别的任务的子项 → 40001，消息点名是哪个 id 且说清是归属问题")
    void explicitItemIdsFromAnotherTaskAreRejected() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of(
                item(41L, TASK_ID, "FAILED"),
                item(42L, 999_999L, "FAILED")));

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, List.of(41L, 42L), true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).contains("42").contains("不属于该任务");
        // 这一条是"查到了但不是这个任务的"，与"查不到"必须说是两句话（码相同、文案不同）
        assertThat(ex.getMessage()).doesNotContain("不存在");
        verify(genTaskItemMapper, never()).requeueForRetry(any(), anyList(), any(), any());
    }

    @Test
    @DisplayName("显式 itemIds 里子项根本不存在 → 40001「不存在」，不与「不属于该任务」混为一谈")
    void explicitMissingItemIdIsRejected() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of());

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, List.of(51L), true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        // id 根本不存在时报"不属于该任务"会把人引到"任务归属"上去排查，
        // 而真实原因只是那条子项早就不在了（前端缓存过期 / 传错 id）。
        assertThat(ex.getMessage()).contains("51").contains("不存在");
        assertThat(ex.getMessage()).doesNotContain("不属于该任务");
    }

    @ParameterizedTest(name = "子项状态 {0} 不允许重投")
    @EnumSource(value = TaskStatus.class, names = {"SUCCESS", "PENDING"})
    @DisplayName("已成功/排队中的子项不许重投（白花钱重算产出 / 本来就在队列里），消息点名 id 与原因")
    void explicitItemIdsWithNonRetryableStatusAreRejected(TaskStatus status) {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of(item(61L, TASK_ID, status.code())));

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, List.of(61L), true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).contains("61").contains(status.label());
        assertThat(ex.getMessage()).contains("只有失败或已跳过的子项可以重投");
        verify(genTaskItemMapper, never()).requeueForRetry(any(), anyList(), any(), any());
    }

    @Test
    @DisplayName("RUNNING 子项不许重投（会与正在跑的 worker 抢同一条 item）")
    void runningItemIsRejected() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of(item(71L, TASK_ID, "RUNNING")));

        BizException ex = catchThrowableOfType(
                () -> service.retry(TASK_ID, List.of(71L), true), BizException.class);

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.E_PARAM_INVALID);
        assertThat(ex.getMessage()).contains("71").contains("执行中");
    }

    @Test
    @DisplayName("重复 id 去重后只更新一次（IN 里有重复值不会多算 requeued）")
    void duplicateItemIdsAreDeduplicated() {
        when(genTaskMapper.selectById(TASK_ID)).thenReturn(task(TaskStatus.PARTIAL.code()));
        when(genTaskItemMapper.selectList(any())).thenReturn(List.of(item(81L, TASK_ID, "FAILED")));
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(81L)), eq("FAILED"),
                any(LocalDateTime.class))).thenReturn(1);
        when(genTaskItemMapper.requeueForRetry(eq(TASK_ID), eq(List.of(81L)), eq("SKIPPED"),
                any(LocalDateTime.class))).thenReturn(0);
        when(genTaskMapper.markRetryStarted(any(), any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(1);

        int requeued = service.retry(TASK_ID, List.of(81L, 81L), true);

        assertThat(requeued).isEqualTo(1);
        verify(genTaskItemMapper).requeueForRetry(TASK_ID, List.of(81L), "FAILED", FIXED_NOW);
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /**
     * 构造一条可重投的任务行。
     *
     * <p>夹具刻意用 {@code total=10 / done=7 / success=5 / failed=2}：三组数字互不相同，
     * 把 {@code done} 与 {@code failed} 传反、或者把 {@code total} 当 {@code done} 用，
     * 断言都会红——全用 2 或全用 0 的话，写错字段也能通过。</p>
     *
     * @param status 任务状态
     * @return 实体
     */
    private static GenTask task(String status) {
        GenTask t = new GenTask();
        t.setId(TASK_ID);
        t.setTaskNo("T20261117-000001");
        t.setScene(TaskScene.CASE_GENERATE.code());
        t.setDocId(DOC_ID);
        t.setProvider("mock");
        t.setModel("mock-model");
        t.setStatus(status);
        t.setTotalItems(10);
        t.setDoneItems(7);
        t.setSuccessItems(5);
        t.setFailedItems(2);
        t.setProducedItems(14);
        t.setAcceptedCases(0);
        t.setProgress(70);
        t.setRetryRound(0);
        t.setErrorCode("E_LLM_UPSTREAM");
        t.setErrorMsg("有 2 条子项失败");
        t.setFinishedAt(FIXED_NOW.minusHours(1));
        return t;
    }

    /**
     * 构造一条子项行。
     *
     * @param id     主键
     * @param taskId 所属任务
     * @param status 状态
     * @return 实体
     */
    private static GenTaskItem item(Long id, Long taskId, String status) {
        GenTaskItem row = new GenTaskItem();
        row.setId(id);
        row.setTaskId(taskId);
        row.setStatus(status);
        return row;
    }
}
