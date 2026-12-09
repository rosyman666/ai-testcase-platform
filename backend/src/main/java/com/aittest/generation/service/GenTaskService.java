package com.aittest.generation.service;

import com.aittest.auth.AuthContext;
import com.aittest.common.BizException;
import com.aittest.common.ErrorCode;
import com.aittest.common.IdGen;
import com.aittest.common.PageQuery;
import com.aittest.common.PageResult;
import com.aittest.common.enums.CodedEnum;
import com.aittest.common.enums.TaskScene;
import com.aittest.common.enums.TaskStatus;
import com.aittest.generation.domain.GenTask;
import com.aittest.generation.domain.GenTaskItem;
import com.aittest.generation.dto.GenTaskItemVO;
import com.aittest.generation.dto.GenTaskVO;
import com.aittest.generation.mapper.GenTaskItemMapper;
import com.aittest.generation.mapper.GenTaskMapper;
import com.aittest.testpoint.domain.TestPoint;
import com.aittest.testpoint.mapper.TestPointMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 任务的创建、取消、认领与查询。
 *
 * <p><b>创建不走大事务</b>（与 {@code DocService.upload} 同一条纪律，见 §11.1 D-17）：
 * {@link IdGen#generateWithRetry} 依赖"撞键时回滚重播"，若把它包进一个大事务，
 * 事务内抛 {@code DuplicateKeyException} 后 Spring 已把事务标记 rollback-only，
 * 同事务重试必然继续失败。<b>取号与插入走自动提交</b>，只有子表批量插入这一段自己保证。</p>
 *
 * <p><b>子表批量插入的<b>唯一</b>事务边界是 {@link #itemTxTemplate}</b>：外层 {@code create()}
 * 没有环境事务，{@code insertItems} 用编程式事务模板把 N 条 INSERT 收成<b>一次提交</b>。
 * 若改用 self-invocation 的 {@code @Transactional}，同类内调用不走代理、注解不生效，
 * 60 条 INSERT 又会退化成 60 个 autocommit——既是 60 个死锁点，中途失败还会留下
 * 半截子表数据（任务已 FAILED、子表躺着一部分）。事务模板失败整体回滚，重试前无需清表。</p>
 *
 * <p><b>建任务与 dispatcher 认领会真实死锁</b>：{@code claimBatch} 在同一张
 * {@code gen_task_item} 上跑 {@code FOR UPDATE SKIP LOCKED}，建任务侧在二级索引间隙上
 * INSERT，两侧锁序交叉即 {@code Deadlock found}。InnoDB 明确要求这类错误由应用侧重试，
 * 故 {@code insertItems} 外层做<b>有界重试</b>（见 {@link #MAX_ITEM_INSERT_ATTEMPTS}）。</p>
 *
 * <p><b>任务创建失败不删主表行</b>：子表插入若失败，把任务标 {@code FAILED} 而不是物理删——
 * 删了就丢号（{@code doc_no} 的播种靠当日最大号，见 §8.2），也丢掉"为什么没建成"的现场。</p>
 *
 * @author 寇豆码
 */
@Service
public class GenTaskService {

    private static final Logger log = LoggerFactory.getLogger(GenTaskService.class);

    /** 任务级默认超时：创建后 30 分钟（防僵尸任务）。 */
    private static final int DEADLINE_MINUTES = 30;

    /** 超时回收写进 item 的错误码（非空，NOT NULL 列）。 */
    private static final String DEADLINE_ERROR_CODE = "E_TASK_DEADLINE";

    /** 超时回收写进 item 的中文说明（非空，NOT NULL 列）。 */
    private static final String DEADLINE_ERROR_MSG = "任务超过截止时间，未完成子项已置为失败";

    /** item 状态：失败（可重投）。 */
    private static final String ITEM_FAILED = "FAILED";

    /** item 状态：已跳过（取消时置位；重投时是否纳入由 {@code onlyFailed} 决定）。 */
    private static final String ITEM_SKIPPED = "SKIPPED";

    /**
     * 子项批量插入遇到死锁时的最大尝试次数（含首次）。
     *
     * <p>{@code 3} 次足够：死锁是"两侧锁序交叉"的瞬态现象，重试方只要不再持有对方要的锁，
     * 下一轮基本必成。再往上加只会把用户请求拖长，且真正持续的死锁重试也解不开。</p>
     */
    private static final int MAX_ITEM_INSERT_ATTEMPTS = 3;

    private final GenTaskMapper genTaskMapper;

    private final GenTaskItemMapper genTaskItemMapper;

    private final TestPointMapper testPointMapper;

    private final IdGen idGen;

    private final ProgressPublisher progressPublisher;

    /**
     * 业务时间来源（D-33）：{@code gen_task.deadline_at}、{@code started_at}、终态时刻、
     * item 的 {@code next_run_at} 都从这里取。
     *
     * <p>不用 {@code LocalDateTime.now()}：那样测试只能写成"在某区间内"，
     * 冻结时钟后可以断言等值（见 {@code config/ClockConfig}）。</p>
     */
    private final Clock clock;

    /**
     * 子表批量插入的编程式事务模板（{@link #insertItems} 专用）。
     *
     * <p>用模板而不是 {@code @Transactional} 的原因见类注释：同类内 self-invocation
     * 不走代理，注解不生效。此模板是 item 插入的<b>唯一</b>事务边界。</p>
     */
    private final TransactionTemplate itemTxTemplate;

    public GenTaskService(GenTaskMapper genTaskMapper,
                          GenTaskItemMapper genTaskItemMapper,
                          TestPointMapper testPointMapper,
                          IdGen idGen,
                          ProgressPublisher progressPublisher,
                          PlatformTransactionManager txManager,
                          Clock clock) {
        this.genTaskMapper = genTaskMapper;
        this.genTaskItemMapper = genTaskItemMapper;
        this.testPointMapper = testPointMapper;
        this.idGen = idGen;
        this.progressPublisher = progressPublisher;
        this.itemTxTemplate = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    /**
     * 创建一个任务并批量插入它的 item。
     *
     * <p><b>本方法刻意不加 {@code @Transactional}</b>，理由见类注释。</p>
     *
     * @param scene     场景
     * @param docId     关联文档
     * @param provider  模型供应商
     * @param model     模型名
     * @param unitRefs  待分析单元定位（抽点场景：{@code operation:xxx} / {@code section:n}）
     * @param testPointIds 关联测试点（生成场景；与 {@code unitRefs} 二选一）
     * @return 任务 ID
     */
    public Long create(TaskScene scene, Long docId, String provider, String model,
                       List<String> unitRefs, List<Long> testPointIds) {
        List<String> refs = unitRefs == null ? List.of() : unitRefs;
        List<Long> pointIds = testPointIds == null ? List.of() : testPointIds;
        int total = Math.max(refs.size(), pointIds.size());
        if (total == 0) {
            throw new BizException(ErrorCode.E_PARAM_INVALID, "任务没有可执行的子项");
        }

        // 整个任务只在这里取一次时刻，往下传给任务行、终态兜底与全部 item：
        // 任务行的 deadline_at / created_at、item 的 next_run_at 都是同一次取值的产物，
        // 因此"deadline_at 恰好等于 created_at + 30 分钟"这类断言将来能写成等值而不是区间。
        // 也避免 N 次取时钟带来的"同一批 item 时间各不相同"这种无法断言的噪声。
        // 注意不能放进 insertItems 内部取：insertItemsWithDeadlockRetry 会重跑它，
        // 每重试一次就换一个时刻，同一任务里就会出现两批不同时刻的 item。
        LocalDateTime now = LocalDateTime.now(clock);
        GenTask task = idGen.generateWithRetry(IdGen.NoType.TASK,
                taskNo -> insertTask(taskNo, scene, docId, provider, model, total, now));
        try {
            insertItemsWithDeadlockRetry(task, refs, pointIds, total, now);
        } catch (Exception ex) {
            log.error("[TASK] 子项插入失败，任务置 FAILED taskNo={} 原因={}", task.getTaskNo(), ex.getMessage());
            genTaskMapper.markTerminal(task.getId(), TaskStatus.FAILED.code(),
                    ErrorCode.E_INTERNAL.name(), "任务子项初始化失败：" + ex.getMessage(), now);
            throw ex instanceof BizException biz ? biz
                    : new BizException(ErrorCode.E_INTERNAL, "任务创建失败");
        }
        log.info("[TASK] 任务已创建 taskNo={} scene={} items={}", task.getTaskNo(), scene.code(), total);
        return task.getId();
    }

    /**
     * 带死锁有界重试的子表批量插入（建任务 ↔ dispatcher 认领的真实死锁，见类注释）。
     *
     * <p><b>为什么捕获 {@link PessimisticLockingFailureException} 而不是 JDBC 的
     * {@code MySQLTransactionRollbackException}</b>：MyBatis-Spring 的
     * {@code MyBatisExceptionTranslator} 会把 JDBC 异常翻成 Spring 的 DataAccessException
     * 体系，{@code DeadlockLoserDataAccessException} / {@code CannotAcquireLockException}
     * 都是这个父类的子类。直接 catch 驱动层实现类既脆、又会被翻译层挡住。</p>
     *
     * <p>内层是独立事务、失败整体回滚，因此<b>重试前不需要清表</b>，也绝不加
     * "先 DELETE 再 INSERT"。重试用尽后把最后一次异常原样抛给 {@link #create} 的
     * 既有 catch（置 FAILED + 包成 {@code E_INTERNAL "任务创建失败"}）。</p>
     *
     * @param task   已插入的主表任务（提供 id / taskNo 供日志）
     * @param refs   待分析单元定位
     * @param pointIds 关联测试点
     * @param total  子项总数（日志用）
     * @param now    本任务所有子项统一的创建时刻（与任务行同源，由 {@link #create} 取一次传下来）
     */
    private void insertItemsWithDeadlockRetry(GenTask task, List<String> refs,
                                              List<Long> pointIds, int total, LocalDateTime now) {
        int attempts = 0;
        while (true) {
            try {
                insertItems(task.getId(), refs, pointIds, now);
                return;
            } catch (PessimisticLockingFailureException ex) {
                if (++attempts >= MAX_ITEM_INSERT_ATTEMPTS) {
                    throw ex;
                }
                try {
                    // 有界指数退避 + 抖动：避免两侧在同一时刻再次抢同一把锁
                    Thread.sleep(50L * attempts + ThreadLocalRandom.current().nextInt(50));
                } catch (InterruptedException ie) {
                    // 不吞中断标志：置回后按失败处理，让上层 catch 走"置 FAILED"分支
                    Thread.currentThread().interrupt();
                    throw ex;
                }
                log.warn("[TASK] 子项插入死锁，第 {} 次重试 taskNo={} items={}",
                        attempts, task.getTaskNo(), total);
            }
        }
    }

    /**
     * 取消任务：{@code PENDING/RUNNING → CANCELED}，并把<b>未认领的</b> item 置 {@code SKIPPED}。
     *
     * <p><b>只停 PENDING，不动 RUNNING</b>：注释一直承诺"已经在跑的那条跑完它自己，不强杀"，
     * 但旧实现把 RUNNING 也置了 SKIPPED，既与注释矛盾，又放大了 B1 的竞态窗口——
     * 被置 SKIPPED 的 in-flight item 完成时会把状态覆盖回 SUCCESS。RUNNING 由 worker 的
     * 终态检查自己跳过，且 {@code markTerminal} 的状态守卫会让它抢不到收尾权。</p>
     *
     * <p><b>取消成功后必须推一次 SSE 终态</b>（I5）：不推的话订阅端会一直挂在
     * {@code SSE} 上直到 30 分钟超时，前端永远不知道任务已经结束。</p>
     *
     * @param taskId 任务
     * @return 被跳过的子项数
     */
    public int cancel(Long taskId) {
        GenTask task = require(taskId);
        TaskStatus from = TaskStatus.valueOf(task.getStatus());
        TaskStateMachine.assertTransition(from, TaskStatus.CANCELED);
        genTaskItemMapper.update(null, Wrappers.<GenTaskItem>lambdaUpdate()
                .eq(GenTaskItem::getTaskId, taskId)
                .eq(GenTaskItem::getStatus, "PENDING")
                .set(GenTaskItem::getStatus, "SKIPPED"));
        int skipped = countSkipped(taskId);
        // error_code 是 NOT NULL 列，"无错误"用空串——传 null 会被 MySQL 严格模式拒掉
        genTaskMapper.markTerminal(taskId, TaskStatus.CANCELED.code(), "", "用户取消",
                LocalDateTime.now(clock));
        task.setStatus(TaskStatus.CANCELED.code());
        progressPublisher.finish(task, TaskStatus.CANCELED, "", "用户取消");
        log.info("[TASK] 任务已取消 taskNo={} 跳过子项={}", task.getTaskNo(), skipped);
        return skipped;
    }

    /**
     * 统计被跳过的子项数（{@code cancel} 用）。
     *
     * @param taskId 任务
     * @return {@code SKIPPED} 条数
     */
    private int countSkipped(Long taskId) {
        Long n = genTaskItemMapper.selectCount(Wrappers.<GenTaskItem>lambdaQuery()
                .eq(GenTaskItem::getTaskId, taskId)
                .eq(GenTaskItem::getStatus, "SKIPPED"));
        return n == null ? 0 : n.intValue();
    }

    /**
     * 重投失败/跳过的子项：{@code PARTIAL}/{@code FAILED} → {@code RUNNING}
     * （{@code POST /api/tasks/{id}/retry}，§4.2 #28）。
     *
     * <p><b>为什么这不是"加个端点"</b>：重投要同时做对四件事，任何一件漏掉都会以
     * "接口 200、文案正常、用户看到的却是错的"形式出现——</p>
     * <ol>
     *   <li><b>重置 {@code deadline_at}</b>：不重置的话，一个创建超过 30 分钟的任务
     *       重投后立刻被 {@code recycleExpiredTasks} 判超时（它扫
     *       {@code deadline_at < now AND status IN ('PENDING','RUNNING')}）。</li>
     *   <li><b>{@code attempts} 归零、{@code next_run_at} 回到 now</b>：不归零则跑满 3 次的 item
     *       重投后一次都跑不了；不回到 now 则要等旧的退避时刻，最长一分钟没动静。</li>
     *   <li><b>计数与时间戳自洽</b>：{@code done_items}/{@code failed_items} 扣减、{@code progress}
     *       重算、{@code finished_at} 清空、{@code error_code} 清空。少一项就会看到
     *       "已完成的任务还在跑"或"进度 100% 却重新执行"。</li>
     *   <li><b>并发安全</b>：两个请求同时点重投，只有一次该生效；另一个必须得到
     *       {@code 40001 没有可重投的子项}，而不是"成功重投 0 条"。</li>
     * </ol>
     *
     * <p><b>为什么整个过程放在一个事务里</b>：item 重投与任务计数修正必须同生共死。
     * 只改 item 不改任务，会话里就留下"子项已 {@code PENDING}、任务还是终态"的半截状态——
     * 调度器会认领这些 item，worker 一看任务已终态又把它们逐个置 {@code SKIPPED}，
     * 计数与进度彻底漂掉，且没有任何一处报错。</p>
     *
     * <p><b>状态流转必须过状态机</b>：{@code PARTIAL/FAILED → RUNNING} 是 §3.3 已画的两条边，
     * 由 {@link TaskStateMachine#assertTransition} 校验，不直接写 SQL 绕过它。
     * {@code SUCCESS}（重算已有产出＝白花钱）与 {@code CANCELED}（用户主动放弃）的
     * 出边仍然一律拒绝。</p>
     *
     * @param taskId     任务
     * @param itemIds    指定重投的子项（只允许 {@code FAILED}/{@code SKIPPED}）；空/未传 = 按状态选
     * @param onlyFailed 未指定 {@code itemIds} 时是否只选 {@code FAILED}
     *                   （{@code false} 表示连 {@code SKIPPED} 一起重投）
     * @return 实际重投的子项数（{@code data.requeued} 的唯一来源）
     * @throws BizException 任务不存在 {@code 40401}；状态不是 {@code PARTIAL/FAILED}（或任务行被
     *                      并发改走）{@code 43001}；子项不属于该任务 / 状态不允许重投 /
     *                      选不出任何子项 {@code 40001}
     */
    @Transactional(rollbackFor = Exception.class)
    public int retry(Long taskId, List<Long> itemIds, boolean onlyFailed) {
        GenTask task = require(taskId);
        TaskStatus from = TaskStatus.valueOf(task.getStatus());
        // 先按 isRetryable() 定点拦一次，再交给状态机——两条理由：
        // ① 状态机管的是"流转规则"，管不到"重投"这个动作的语义：RUNNING → RUNNING 在状态机里
        //    是幂等放行（多 worker 同时收尾需要它），但在重投语义下它等于"往一个正在执行的任务里
        //    塞重复子项"，会与在跑的 worker 抢同一条 item。这一条只能在状态机之前判掉。
        // ② 错误码分层：40901 表示"你尝试了一次非法的状态流转"（内部不变式被破坏），
        //    43001 表示"这个任务当前不支持重试"（用户侧前置条件不满足）。重试一个 SUCCESS
        //    任务不是内部错误，用 40901 会把用户操作问题显示成系统问题。
        //    43001 是 §8.1 为这个端点预留的码，此前全仓零调用点（不可达即等于没定义）。
        if (!from.isRetryable()) {
            throw new BizException(ErrorCode.E_TASK_NOT_RETRYABLE,
                    "只有「部分成功」或「失败」的任务可以重投子项，当前状态：「" + from.label() + "」");
        }
        // 走到这里 from 必是 PARTIAL/FAILED，白名单必然放行；本行是"状态机是唯一决策点"的
        // 结构性保证（将来若有人改白名单，这里立刻炸出来），不是可选的装饰。
        TaskStateMachine.assertTransition(from, TaskStatus.RUNNING);

        List<Long> targets = isBlank(itemIds)
                ? genTaskItemMapper.selectRetryCandidateIds(taskId, onlyFailed)
                : requireRetryableSubset(taskId, itemIds);
        if (targets.isEmpty()) {
            throw new BizException(ErrorCode.E_PARAM_INVALID, "没有可重投的子项");
        }

        // 与 create() 同口径：一律用注入的 Clock，不碰 LocalDateTime.now()。
        // 这样 deadline_at 能写成"恰好等于 now + 30 分钟"的等值断言，而不是区间断言。
        LocalDateTime now = LocalDateTime.now(clock);
        // 按状态发两条 UPDATE 并各自取 affected rows：拆分是必需的——SKIPPED 计入
        // done_items 却不算 failed_items，一条语句只能给出总数。两条都靠 affected rows
        // 说话（不是先 SELECT 再 UPDATE），因此两个请求同时重投同一批时，后到的那次
        // 两条都拿到 0，可以被准确识别成"没有可重投的子项"。
        int failedRequeued = genTaskItemMapper.requeueForRetry(taskId, targets, ITEM_FAILED, now);
        int skippedRequeued = genTaskItemMapper.requeueForRetry(taskId, targets, ITEM_SKIPPED, now);
        int requeued = failedRequeued + skippedRequeued;
        if (requeued <= 0) {
            // 什么都不改就返回：把 affected=0 当成功，用户会以为重投生效了（页面却毫无变化）。
            throw new BizException(ErrorCode.E_PARAM_INVALID, "没有可重投的子项");
        }

        int total = intOf(task.getTotalItems());
        // done_items 的定义是"已完成 item 数（含成功与失败）"，被重投的 item 两种状态都是已完成，
        // 所以整体扣 requeued；failed_items 只扣 FAILED 那部分，否则 SKIPPED 也会被当成失败减掉。
        int done = Math.max(0, intOf(task.getDoneItems()) - requeued);
        int failed = Math.max(0, intOf(task.getFailedItems()) - failedRequeued);
        int progress = total <= 0 ? 0 : Math.min(100, (int) Math.round(done * 100.0 / total));
        int updated = genTaskMapper.markRetryStarted(taskId, from.code(), done, failed, progress,
                now.plusMinutes(DEADLINE_MINUTES));
        if (updated <= 0) {
            // 状态在本次重投期间被别的路径改走（并发重投 / 恰好被超时回收）。
            // 抛异常让事务回滚：否则 item 已 PENDING、任务仍是终态，调度器会把它们逐个跳过。
            // 码仍用 43001 而不是 40901：从客户端看"状态被别人改了，现在不能重试"与
            // "这个状态本来就不能重试"是同一类，处置动作都是"刷新后再说"。分成两个码
            // 只会让前端多写一个分支，却没有不同的处理。
            throw new BizException(ErrorCode.E_TASK_NOT_RETRYABLE, "任务状态已被并发修改，请刷新后重试");
        }
        log.info("[TASK] 子项已重投 taskNo={} 轮次={} 重投={}（失败 {} / 跳过 {}）进度={}%",
                task.getTaskNo(), intOf(task.getRetryRound()) + 1, requeued,
                failedRequeued, skippedRequeued, progress);
        return requeued;
    }

    /**
     * 校验用户显式指定的子项是否都能重投，返回去重后的列表。
     *
     * <p><b>逐个点名而不只报"有非法子项"</b>：重投是按 id 批量的，用户/前端无从知道
     * 是哪一条被拒；一条"参数错误"会让人把整批重新挑一遍，最后还是同一个错。</p>
     *
     * <p>{@code SUCCESS} 不许重投（白花钱重算已有产出）、{@code RUNNING} 不许重投
     * （会与正在跑的 worker 抢同一条 item）、{@code PENDING} 本来就在队列里（重投无意义）。</p>
     *
     * @param taskId  任务
     * @param itemIds 用户指定的子项
     * @return 去重后的子项 id（保持传入顺序）
     * @throws BizException 子项不存在 / 不属于该任务 / 状态不允许重投 {@code 40001}
     */
    private List<Long> requireRetryableSubset(Long taskId, List<Long> itemIds) {
        List<Long> distinct = new ArrayList<>();
        for (Long id : itemIds) {
            if (id != null && !distinct.contains(id)) {
                distinct.add(id);
            }
        }
        if (distinct.isEmpty()) {
            return List.of();
        }
        List<GenTaskItem> rows = genTaskItemMapper.selectList(Wrappers.<GenTaskItem>lambdaQuery()
                .in(GenTaskItem::getId, distinct));
        Map<Long, GenTaskItem> byId = new HashMap<>();
        for (GenTaskItem row : rows) {
            byId.put(row.getId(), row);
        }
        for (Long id : distinct) {
            GenTaskItem row = byId.get(id);
            // "查不到"与"查到了但不是这个任务的"必须分开报：前者是 id 本身有问题
            // （前端缓存过期 / 手抖传错），后者是跨任务越权。混成一句话会把排查方向
            // 引到"任务归属"上，而真实原因只是那条子项早就不存在了。
            if (row == null) {
                throw new BizException(ErrorCode.E_PARAM_INVALID, "子项 " + id + " 不存在");
            }
            if (!taskId.equals(row.getTaskId())) {
                throw new BizException(ErrorCode.E_PARAM_INVALID,
                        "子项 " + id + " 不属于该任务，不能重投");
            }
            if (!ITEM_FAILED.equals(row.getStatus()) && !ITEM_SKIPPED.equals(row.getStatus())) {
                throw new BizException(ErrorCode.E_PARAM_INVALID,
                        "子项 " + id + " 的状态为「" + itemStatusLabel(row.getStatus())
                                + "」，只有失败或已跳过的子项可以重投");
            }
        }
        return distinct;
    }

    /**
     * 子项状态的中文名（仅用于 {@code 40001} 的提示文案，不参与任何判断）。
     *
     * @param status 状态码
     * @return 中文名；未知码原样返回
     */
    private static String itemStatusLabel(String status) {
        return switch (status == null ? "" : status) {
            case "PENDING" -> "排队中";
            case "RUNNING" -> "执行中";
            case "SUCCESS" -> "成功";
            case "FAILED" -> "失败";
            case "SKIPPED" -> "已跳过";
            default -> String.valueOf(status);
        };
    }

    /** 集合为 null / 空（含只含 null 的情况由 {@link #requireRetryableSubset} 兜底）。 */
    private static boolean isBlank(List<Long> values) {
        return values == null || values.isEmpty();
    }

    /** {@code Integer} 列安全取 int（历史行可能为 null，不让它变成 NPE）。 */
    private static int intOf(Integer value) {
        return value == null ? 0 : value;
    }

    /**
     * 认领一批可执行的子项：<b>必须在事务里</b>，否则 {@code FOR UPDATE SKIP LOCKED} 的行锁
     * 在语句结束即释放，等于没用，并发下两个 worker 会拿到同一批 id（验收②）。
     *
     * <p>{@code nowUtc} 由应用侧算好传给 SQL，<b>SQL 里不许求当前时间</b>（验收⑧）。</p>
     *
     * <p><b>顺带把任务置 RUNNING（I6）</b>：状态机定义了 {@code PENDING→RUNNING}，但旧实现
     * 从来没有落地，导致 {@code started_at} 恒 NULL。这里用带 {@code status='PENDING'} 守卫的
     * 条件更新，只在首次认领时写一次，且不会把已取消的任务"复活"。</p>
     *
     * @param limit    本次最多认领条数
     * @param workerId worker 标识（排障用）
     * @return 认领到的 item id
     */
    @Transactional(rollbackFor = Exception.class)
    public List<Long> claimBatch(int limit, String workerId) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Long> ids = genTaskItemMapper.claimPending(limit, now);
        if (ids.isEmpty()) {
            return ids;
        }
        int marked = genTaskItemMapper.markRunning(ids, workerId, now);
        if (marked != ids.size()) {
            // 竞态探针：正常情况下 SKIP LOCKED 保证不会有人抢同一批行
            log.warn("[TASK] 认领竞态：期望标记 RUNNING {} 条，实际 {} 条 worker={} —— 请检查事务边界",
                    ids.size(), marked, workerId);
        }
        // 先把 gen_task 置 RUNNING 的 taskIds 算出来（本事务已持有这些 item 行的排他锁，
        // 普通 MVCC 快照读不加锁），再用显式 taskIds 更新 gen_task。
        // 不在 UPDATE gen_task 里塞 gen_task_item 子查询：那会对子表再加一层共享锁，
        // 与建任务侧的 INSERT 形成锁序交叉，正是死锁的另一半根因。
        List<Long> taskIds = genTaskItemMapper.selectTaskIdsByItemIds(ids);
        if (!taskIds.isEmpty()) {
            genTaskMapper.markRunningByItemIds(taskIds, now);
        }
        return ids;
    }

    /**
     * 超时回收（I7）：把 deadline 已过、仍非终态任务下<b>所有未收尾</b>的 item 置 FAILED。
     *
     * <p><b>由 dispatcher 每 60s 节流调用，不在 500ms 轮询里扫全表</b>。worker 崩溃时
     * RUNNING item 永停，{@code maybeFinalize} 因 {@code running > 0} 永不收尾；
     * 同理，退避中 / 未认领的 PENDING item 也会让 {@code pending > 0} 卡住收尾。
     * 两种状态都必须在这里一并终态，否则任务永远停在 PENDING/RUNNING 且 SSE 等不到
     * done/error，回收器每 60s 空转。</p>
     *
     * <p>置完 item 后<b>必须补计数</b>：这些 item 没走 {@code onItemDone}，
     * 不补 {@code done_items/failed_items} 会让进度条永远差一截。最后返回的 taskId
     * 由调用方逐个交给 {@code GenTaskWorker.finalizeIfDone} 做收尾判定——
     * 收尾判定放在事务外，避免长事务包住 {@code supersedeMissing}。</p>
     *
     * @param nowUtc 当前时刻（UTC，应用侧算）
     * @return 受影响的任务 id（调用方应对每个 id 调一次 {@code finalizeIfDone}）
     */
    @Transactional(rollbackFor = Exception.class)
    public List<Long> recycleExpiredTasks(LocalDateTime nowUtc) {
        List<Long> taskIds = genTaskMapper.selectExpiredTaskIds(nowUtc);
        if (taskIds.isEmpty()) {
            return taskIds;
        }
        int totalFailed = 0;
        for (Long taskId : taskIds) {
            int failedRunning = genTaskItemMapper.failRunningItemsOfTask(taskId, nowUtc,
                    DEADLINE_ERROR_CODE, DEADLINE_ERROR_MSG);
            int failedPending = genTaskItemMapper.failPendingItemsOfTask(taskId, nowUtc,
                    DEADLINE_ERROR_CODE, DEADLINE_ERROR_MSG);
            int failed = failedRunning + failedPending;
            if (failed > 0) {
                genTaskMapper.bumpCounters(taskId, failed, 0, failed, 0);
                totalFailed += failed;
            }
        }
        log.warn("[TASK] 超时回收：{} 个任务的未收尾子项已置 FAILED，共 {} 条",
                taskIds.size(), totalFailed);
        return taskIds;
    }

    /**
     * 查询任务实体。
     *
     * @param taskId 任务
     * @return 实体
     */
    public GenTask require(Long taskId) {
        GenTask task = genTaskMapper.selectById(taskId);
        if (task == null) {
            throw new BizException(ErrorCode.E_NOT_FOUND, "任务不存在");
        }
        return task;
    }

    /**
     * 任务分页列表（{@code GET /api/tasks}，前端 {@code TaskList} 的唯一数据源）。
     *
     * <p><b>{@code scene}/{@code status} 传了脏值就 {@code 40001}</b>，不静默当"无筛选"：
     * 静默忽略会让用户以为筛选生效了，对着一个"没筛过的全量列表"做判断。
     * 空串/空白视为"不筛"（前端清空下拉框后往往传空串，那确实是想看全部）。</p>
     *
     * <p><b>排序默认 {@code created_at DESC} 且末尾一定补 {@code id DESC}</b>：
     * {@code created_at} 是 {@code DATETIME(3)}，同一毫秒内建的两个任务在
     * {@code LIMIT/OFFSET} 翻页时顺序不固定，会<b>漏行或重复行</b>。
     * 主键是雪花 ID、单调递增，补上它才有全序。</p>
     *
     * <p><b>不做归属过滤</b>：与 {@code GET /api/tasks/{id}} 一致（那里也没有归属校验），
     * 只有 SSE 订阅做了归属隔离（I9）。列表若要按 {@code created_by} 过滤，
     * 得先定"历史任务 created_by 为 NULL 怎么办"，那是另一个决定，不在本批。</p>
     *
     * @param scene 场景过滤（可空：不筛；脏值 40001）
     * @param status 状态过滤（可空：不筛；脏值 40001）
     * @param docId 文档过滤（可空：不筛）
     * @param query 分页与排序
     * @return 分页结果
     * @throws BizException 场景/状态取值非法 40001
     */
    public PageResult<GenTaskVO> page(String scene, String status, Long docId, PageQuery query) {
        PageQuery effective = query == null ? new PageQuery() : query;

        LambdaQueryWrapper<GenTask> wrapper = new LambdaQueryWrapper<>();
        if (scene != null && !scene.isBlank()) {
            wrapper.eq(GenTask::getScene, requireEnumCode(scene.trim(), TaskScene.values(), "任务场景"));
        }
        if (status != null && !status.isBlank()) {
            wrapper.eq(GenTask::getStatus, requireEnumCode(status.trim(), TaskStatus.values(), "任务状态"));
        }
        wrapper.eq(docId != null, GenTask::getDocId, docId);
        applyTaskSort(wrapper, effective);

        IPage<GenTask> result = genTaskMapper.selectPage(
                new Page<>(effective.pageOrDefault(), effective.sizeOrDefault()), wrapper);
        List<GenTaskVO> records = result.getRecords().stream()
                .map(GenTaskVO::of)
                .collect(Collectors.toList());
        return PageResult.of(records, result.getTotal(),
                effective.pageOrDefault(), effective.sizeOrDefault());
    }

    /**
     * 任务的逐 item 明细（{@code GET /api/tasks/{id}/items}，T07-3 验收⑥ 的唯一数据源）。
     *
     * <p><b>为什么必须先 {@link #require} 一次</b>：不先查任务，一个不存在的 taskId 会得到
     * 空数组——前端分不清"任务不存在"和"任务存在但还没有 item"，前者该提示错误、
     * 后者是正常的中间态。多一次 {@code selectById} 换一个明确语义。</p>
     *
     * <p><b>按 {@code id ASC} 排</b>（不是 {@code created_at}）：子项是批量 INSERT 进来的，
     * 一次插入的几十行 {@code created_at} 很可能是<b>同一个毫秒</b>，按它排序结果不确定；
     * 而雪花 ID 单调递增，等价于插入顺序。</p>
     *
     * <p><b>这是"插入顺序"，不是 {@code unitRef} 字典序</b>——本次核查过
     * {@code insertItems}：它按 {@code unitRefs}/{@code testPointIds} 的<b>入参顺序</b>
     * 逐条构造并逐条 {@code insert}，{@code id} 由 {@code @TableId(ASSIGN_ID)} 在 insert 时生成，
     * 同一节点同一毫秒内序列号递增，因此单任务内 {@code id ASC} 与抽取顺序一致。
     * 但 <b>刻意不按 {@code unitRef} 排</b>：字典序会把
     * {@code section:10} 排在 {@code section:2} 前面，前端表格的行序在不同任务间跳来跳去，
     * 而且它和"按原文顺序切分"的语义无关。跨节点部署或时钟回拨时雪花也不保证全局有序，
     * 所以这里只承诺"插入顺序"，<b>不承诺与 {@code unitRef} 任何排序一致</b>。</p>
     *
     * <p><b>一次性取全量，不分页</b>：一个任务的 item 数上限就是切分单元数或测试点数
     * （60 量级），分页只会让"任务详情页"要么翻页要么写两套渲染逻辑。</p>
     *
     * @param taskId 任务
     * @return 明细（按创建顺序；任务没有 item 时返回空列表）
     * @throws BizException 任务不存在 40401
     */
    public List<GenTaskItemVO> listItems(Long taskId) {
        GenTask task = require(taskId);
        List<GenTaskItem> rows = genTaskItemMapper.selectList(new LambdaQueryWrapper<GenTaskItem>()
                .eq(GenTaskItem::getTaskId, task.getId())
                .orderByAsc(GenTaskItem::getId));
        return rows.stream().map(GenTaskItemVO::of).collect(Collectors.toList());
    }

    /**
     * 任务列表排序（白名单列，默认创建时间）。
     *
     * <p>与 {@code TestPointService#applySort} 同一套写法：只允许白名单列，
     * 末尾补 {@code id DESC} 形成全序，避免同毫秒下翻页抖动。</p>
     *
     * @param wrapper 查询条件
     * @param query   分页参数
     */
    private void applyTaskSort(LambdaQueryWrapper<GenTask> wrapper, PageQuery query) {
        String column = query.sortColumnOrDefault("created_at");
        boolean desc = query.isDesc();
        // 注意：MP 的 orderBy(condition, isAsc, column) 第二参是 **isAsc** 不是 isDesc。
        // 直接把 PageQuery.isDesc() 传进去会把默认排序翻成 ASC（最新任务排到最后）。
        boolean isAsc = !desc;
        switch (column) {
            case "updated_at" -> wrapper.orderBy(true, isAsc, GenTask::getUpdatedAt);
            case "status" -> wrapper.orderBy(true, isAsc, GenTask::getStatus);
            case "scene" -> wrapper.orderBy(true, isAsc, GenTask::getScene);
            default -> wrapper.orderBy(true, isAsc, GenTask::getCreatedAt);
        }
        wrapper.orderByDesc(GenTask::getId);
    }

    /**
     * 校验枚举码字符串是否合法，返回规范化后的码。
     *
     * <p>把可选值一次列全：只说"状态不合法"，用户要猜六次才知道有哪些可选。</p>
     *
     * @param value  待校验值（已 trim）
     * @param values 枚举常量数组
     * @param label  中文名（异常文案用）
     * @return 规范化后的码
     * @throws BizException 取值不在枚举内 40001
     */
    private String requireEnumCode(String value, CodedEnum[] values, String label) {
        for (CodedEnum item : values) {
            if (item.code().equals(value)) {
                return item.code();
            }
        }
        String allowed = Arrays.stream(values).map(CodedEnum::code).collect(Collectors.joining("/"));
        throw new BizException(ErrorCode.E_PARAM_INVALID, label + "取值不合法，可选值：" + allowed);
    }

    /**
     * 插入任务主表（供 {@link IdGen#generateWithRetry} 调用）。
     *
     * <p><b>刻意不加 {@code @Transactional}</b>——撞键重试必须让每次插入真正提交/回滚。</p>
     *
     * <p><b>createdBy 落库（I9）</b>：SSE 订阅要做归属隔离。历史行 {@code created_by} 全为
     * NULL，所以这里允许空（非 Web 线程 / 未登录时返回 null），订阅侧按"非空且不等于当前
     * 用户才拒绝"处理，历史任务不会被误锁死。</p>
     */
    private GenTask insertTask(String taskNo, TaskScene scene, Long docId,
                               String provider, String model, int total, LocalDateTime now) {
        GenTask task = new GenTask();
        task.setTaskNo(taskNo);
        task.setScene(scene.code());
        task.setDocId(docId);
        task.setProvider(provider == null || provider.isBlank() ? "mock" : provider);
        task.setModel(model == null ? "" : model);
        task.setStatus(TaskStatus.PENDING.name());
        task.setTotalItems(total);
        task.setDoneItems(0);
        task.setSuccessItems(0);
        task.setFailedItems(0);
        task.setAcceptedCases(0);
        task.setProducedItems(0);
        task.setProgress(0);
        task.setRetryRound(0);
        task.setErrorCode("");
        task.setErrorMsg("");
        task.setCreatedBy(currentUserIdOrNull());
        task.setDeadlineAt(now.plusMinutes(DEADLINE_MINUTES));
        genTaskMapper.insert(task);
        return task;
    }

    /** 当前登录用户 ID（未登录 / 非 Web 线程返回 null，{@code created_by} 允许为空）。 */
    private static Long currentUserIdOrNull() {
        try {
            return AuthContext.requireUserId();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 批量插入子项（<b>在独立事务内</b>，一次提交，失败整体回滚）。
     *
     * <p>事务边界由 {@link #itemTxTemplate} 提供，理由见类注释。外层
     * {@link #create} 没有环境事务，因此这里不会与取号的自动提交混在一起。</p>
     *
     * <p>{@code unit_ref} 取 NULL 而非空串：MySQL 唯一索引把多个 NULL 视为互不冲突，
     * 用例生成场景的 item 不填 unit_ref 时不会互相撞键（见 V5 迁移脚本）。</p>
     *
     * <p>整批 item 的 {@code next_run_at} 用<b>调用方传进来的同一个时刻</b>，本方法不自己取时钟：
     * 同一任务里的子项"可被认领的时刻"没有理由相差毫秒；更实际的原因是本方法会被
     * {@link #insertItemsWithDeadlockRetry} 重跑，若时刻在这里取，每重试一次整批 item 就换一个时刻。</p>
     *
     * @param taskId       所属任务
     * @param unitRefs     待分析单元定位
     * @param testPointIds 关联测试点
     * @param now          本任务所有子项统一的创建时刻（与任务行同源，由 {@link #create} 取一次传下来）
     */
    private void insertItems(Long taskId, List<String> unitRefs, List<Long> testPointIds,
                             LocalDateTime now) {
        List<GenTaskItem> items = new ArrayList<>();
        if (!unitRefs.isEmpty()) {
            for (String ref : unitRefs) {
                items.add(newPendingItem(taskId, ref, null, now));
            }
        } else {
            for (Long pointId : testPointIds) {
                TestPoint point = testPointMapper.selectById(pointId);
                if (point == null) {
                    throw new BizException(ErrorCode.E_NOT_FOUND, "测试点不存在：" + pointId);
                }
                items.add(newPendingItem(taskId, "testpoint:" + pointId, pointId, now));
            }
        }
        itemTxTemplate.executeWithoutResult(status -> {
            for (GenTaskItem item : items) {
                genTaskItemMapper.insert(item);
            }
        });
    }

    /**
     * 构造一条初始 {@code PENDING} 状态的子项（字段默认值集中在这一处）。
     *
     * @param taskId      所属任务
     * @param unitRef     待分析单元定位（抽点：{@code operation:xxx}/{@code section:n}；
     *                    生成：{@code testpoint:<id>}）
     * @param testPointId 关联测试点（抽点场景为 null）
     * @param now         本任务所有子项统一的创建时刻（与任务行同源，由 {@link #create} 取一次，
     *                    经 {@link #insertItemsWithDeadlockRetry} / {@link #insertItems} 传下来）
     * @return 未落库的子项实体
     */
    private static GenTaskItem newPendingItem(Long taskId, String unitRef, Long testPointId,
                                              LocalDateTime now) {
        GenTaskItem item = new GenTaskItem();
        item.setTaskId(taskId);
        item.setTestPointId(testPointId);
        item.setUnitRef(unitRef);
        item.setStatus("PENDING");
        item.setAttempts(0);
        item.setCaseCount(0);
        item.setDegraded(0);
        item.setErrorCode("");
        item.setErrorMsg("");
        item.setPromptTokens(0);
        item.setCompletionTokens(0);
        item.setCostMicro(0L);
        item.setLatencyMs(0);
        item.setNextRunAt(now);
        item.setWorkerId("");
        return item;
    }
}
