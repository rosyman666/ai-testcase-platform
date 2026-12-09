package com.aittest.generation.mapper;

import com.aittest.generation.domain.GenTaskItem;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * {@code gen_task_item} 的数据访问：<b>数据库当队列</b>的核心在这里。
 *
 * <p><b>为什么认领要手写 SQL</b>：{@code BaseMapper} 拼不出 {@code FOR UPDATE SKIP LOCKED}。
 * 这一句是"不引 MQ"这个决定能成立的技术前提——靠 MySQL 8 的行锁跳过保证多线程/多实例
 * 不重复消费同一行。</p>
 *
 * <p><b>{@code nowUtc} 必须由调用方算好传进来，SQL 里禁止出现 {@code NOW()} /
 * {@code CURRENT_TIMESTAMP} / {@code DATE_ADD} / 任何时间字面量</b>（验收⑧）。
 * 理由见 {@link GenTaskItem} 类注释：比较基准一旦跟会话时区漂，认领窗口会整体偏移，
 * 而且<b>日志里看不出来</b>。参数化后连 DB 时钟都不依赖。</p>
 *
 * @author 寇豆码
 */
@Mapper
public interface GenTaskItemMapper extends BaseMapper<GenTaskItem> {

    /**
     * 认领一批可执行的 item：{@code SELECT ... FOR UPDATE SKIP LOCKED}。
     *
     * <p><b>调用方必须处在事务里</b>（{@code @Transactional}），否则行锁在语句结束就释放，
     * {@code SKIP LOCKED} 等于没用，并发下两个 worker 会拿到同一批 id。
     * 认领后通常紧接着 {@link #markRunning}，两者必须在同一事务边界内。</p>
     *
     * @param limit   本次最多认领条数（= 线程池可用并发）
     * @param nowUtc  当前时刻（<b>UTC</b>，由应用侧计算后转成 {@code LocalDateTime}；
     *                <b>不得</b>让 SQL 自己求时间）
     * @return 被认领的 item id（顺序即 {@code ORDER BY id} 的顺序）；空列表表示没有可执行的
     */
    List<Long> claimPending(@Param("limit") int limit, @Param("nowUtc") LocalDateTime nowUtc);

    /**
     * 把已认领的 item 置为 {@code RUNNING}，记下 worker 标识与开始时间。
     *
     * @param ids     认领到的 id（必须是 {@link #claimPending} 刚返回的那批）
     * @param workerId worker 标识（排障用，如 {@code node1-t3}）
     * @param nowUtc  当前时刻（UTC）
     * @return 实际更新条数（应等于 {@code ids.size()}，不等说明有别的 worker 抢走了——
     *         那是事务边界写错的信号，调用方应记 WARN）
     */
    int markRunning(@Param("ids") List<Long> ids,
                    @Param("workerId") String workerId,
                    @Param("nowUtc") LocalDateTime nowUtc);

    /**
     * 失败退避：把 item 退回 {@code PENDING} 并把 {@code next_run_at} 后移。
     *
     * <p><b>退避靠后移 {@code next_run_at}，不靠 {@code sleep}</b>——sleep 会占住线程池里的线程，
     * 8 个并发线程很快全在睡觉，队列看着有货却没人认领。</p>
     *
     * @param id        item
     * @param attempts  新的尝试次数
     * @param nextRunAt 下次可被认领时间（UTC，由调用方按 attempts 算好退避间隔）
     * @param errorCode 错误码
     * @param errorMsg  面向用户的中文说明
     * @return 更新条数
     */
    int rescheduleForRetry(@Param("id") Long id,
                           @Param("attempts") int attempts,
                           @Param("nextRunAt") LocalDateTime nextRunAt,
                           @Param("errorCode") String errorCode,
                           @Param("errorMsg") String errorMsg);

    /**
     * 取某任务下<b>首个</b>失败 item 的错误码（任务级 {@code error_code} 聚合用，D-42）。
     *
     * <p><b>为什么是"首个"而不是"占比最高的码"</b>：取众数要先定义并列时的 tie-break
     * 规则（并列取哪个？按出现顺序还是按码字典序？），那是一个<b>新增决策</b>，
     * 不是修一个 bug。按 {@code id} 升序取第一条的语义是确定的、可复现的，也足够回答
     * "这批为什么挂"这个唯一要解决的问题。</p>
     *
     * <p>{@code ORDER BY id} 不是可选项：不加它 MySQL 返回哪一行不保证稳定，
     * 同一个任务两次收尾可能得到不同的码——而任务级字段只写一次，写错了没有第二次机会。</p>
     *
     * @param taskId 任务
     * @return 首个失败 item 的 {@code error_code}；没有失败行时返回 {@code null}
     *         （调用方 {@code GenTaskWorker} 会把它兜底成 {@code E_INTERNAL}）
     */
    String selectFirstFailedErrorCode(@Param("taskId") Long taskId);

    /**
     * 统计某任务下各状态的 item 数（进度聚合用，避免 N+1）。
     *
     * @param taskId 任务
     * @return {@code [PENDING, RUNNING, SUCCESS, FAILED, SKIPPED]} 各自条数（key 为 status）
     */
    List<java.util.Map<String, Object>> countByStatus(@Param("taskId") Long taskId);

    /**
     * 超时回收：把某任务下<b>仍卡在 RUNNING</b> 的 item 置成 FAILED（I7）。
     *
     * <p><b>错误码/文案必须非空</b>：这两列是 {@code NOT NULL}，worker 崩溃后没有人会再来
     * 补写它们；传 null 会被 MySQL 严格模式拒掉，而异常又被 dispatcher 的兜底 catch 吞成
     * 一条日志——表现为"回收器每 60s 跑一次，任务却永远不收尾"。</p>
     *
     * <p><b>只处理 RUNNING</b>；同样属于"未收尾"的 PENDING item 由
     * {@link #failPendingItemsOfTask} 在超时回收路径里一并处理。正常执行中的任务不会走
     * 这两个方法，所以退避重试不会被打断——只有 {@code deadline_at} 已过的任务才会被回收。</p>
     *
     * @param taskId    超时任务
     * @param nowUtc    当前时刻（UTC，应用侧算）
     * @param errorCode 任务级超时错误码（非空）
     * @param errorMsg  任务级超时说明（非空）
     * @return 实际置 FAILED 的条数（供调用方 {@code bumpCounters} 补齐计数）
     */
    int failRunningItemsOfTask(@Param("taskId") Long taskId,
                               @Param("nowUtc") LocalDateTime nowUtc,
                               @Param("errorCode") String errorCode,
                               @Param("errorMsg") String errorMsg);

    /**
     * 超时回收（<b>I7 PENDING 收口</b>）：把某超时任务下仍停在 {@code PENDING} 的 item 置成 FAILED。
     *
     * <p><b>为什么必须有这一条</b>：{@code GenTaskMapper.selectExpiredTaskIds} 选的是
     * {@code status IN ('PENDING','RUNNING')} 的任务，超时任务可能同时留有 PENDING item
     * （退避中 / 尚未认领）。只回收 RUNNING 的话，{@code GenTaskWorker.maybeFinalize}
     * 会因 {@code pending > 0} 直接 return，任务永远不收敛、回收器每 60s 空转。
     * 任务已过 deadline，这些 item 不会再有执行机会，必须一并终态。</p>
     *
     * <p>{@code error_code}/{@code error_msg} 同样非空（NOT NULL 列）。
     * <b>{@code attempts} 不 +1</b>：这条 item 本轮根本没执行过，凭空记一次尝试会污染
     * T11 的首次通过率口径。</p>
     *
     * @param taskId    超时任务
     * @param nowUtc    当前时刻（UTC，应用侧算）
     * @param errorCode 任务级超时错误码（非空）
     * @param errorMsg  任务级超时说明（非空）
     * @return 实际置 FAILED 的条数
     */
    int failPendingItemsOfTask(@Param("taskId") Long taskId,
                               @Param("nowUtc") LocalDateTime nowUtc,
                               @Param("errorCode") String errorCode,
                               @Param("errorMsg") String errorMsg);

    /**
     * 按 item id 反查它们所属的（去重）任务 id——供 {@code claimBatch} 置任务 RUNNING 用。
     *
     * <p><b>刻意不加 {@code FOR UPDATE}</b>：这里要的是 MVCC 快照读，不是加锁。调用方
     * {@code claimBatch} 已在本事务里对这批 item 行持有排他锁，再加共享锁既无意义、
     * 又会让 {@code UPDATE gen_task} 那条语句的加锁路径与建任务侧的 INSERT 交叉。
     * 取到 taskIds 后由 {@code GenTaskMapper.markRunningByItemIds} 显式 IN 更新，
     * {@code UPDATE} 只碰 {@code gen_task} 一张表。</p>
     *
     * <p>与旧的"内联子查询"等价，但把它拆成独立快照读后，锁窗口显著变小。</p>
     *
     * @param itemIds 本轮刚认领到的 item id（非空，由 {@code claimPending} 保证）
     * @return 去重后的 task id（可能为空——理论上不会，但空列表要跳过更新）
     */
    List<Long> selectTaskIdsByItemIds(@Param("itemIds") List<Long> itemIds);

    /**
     * 选出某任务下<b>可重投</b>的子项 id（{@code POST /api/tasks/{id}/retry} 未指定
     * {@code itemIds} 时用）。
     *
     * <p><b>为什么不在 service 里用 wrapper 拼</b>：这条语句的 {@code status} 集合随
     * {@code onlyFailed} 变化，而"哪些状态可重投"是<b>数据层约定</b>（与
     * {@link #requeueForRetry} 的 {@code WHERE} 必须是同一个口径），写在 XML 里两份
     * 判断挨着放，改一处忘另一处时至少能一眼看出来。{@code ORDER BY id} 让重投顺序
     * 与任务创建顺序一致，便于复现。</p>
     *
     * @param taskId     任务
     * @param onlyFailed {@code true} 只选 {@code FAILED}；{@code false} 连 {@code SKIPPED} 一起选
     * @return 可重投的 item id（按 id 升序）；没有则返回空列表
     */
    List<Long> selectRetryCandidateIds(@Param("taskId") Long taskId,
                                       @Param("onlyFailed") boolean onlyFailed);

    /**
     * 把一个子项重投回队列：{@code FAILED}/{@code SKIPPED} → {@code PENDING}。
     *
     * <p><b>为什么按 {@code status} 参数分两次调用（而不是一条
     * {@code status IN ('FAILED','SKIPPED')}）</b>：调用方要用"实际重投了几条"回填
     * {@code gen_task.failed_items}，而 {@code SKIPPED} 计入 {@code done_items} 却
     * <b>不计入</b> {@code failed_items}。一条语句只能给出总数，两类的拆分就丢了；
     * 而"先 SELECT 再 UPDATE"会在两次并发重投之间产生竞态。按状态各发一条，
     * 两条都靠 {@code affected rows} 说话，既拿到拆分又不引入读-改-写窗口。</p>
     *
     * <p><b>{@code attempts} 必须归零</b>：不归零的话，已经跑满 3 次的 item 重投后
     * 第一次执行就被 {@code GenTaskWorker} 判为"到顶"直接置 FAILED——
     * 用户点了重试，看到的却是立刻又失败一次。</p>
     *
     * <p><b>{@code next_run_at} 必须回到 now</b>：它是认领比较基准，残留旧的退避时刻
     * （{@code min(60, 2^attempts)} 秒后）会让"点了重试没反应"持续最长一分钟。</p>
     *
     * <p><b>{@code prompt_tokens}/{@code completion_tokens}/{@code cost_micro} 刻意不清零</b>：
     * 它们是<b>累计成本</b>，重投前那几次调用是真的花了钱的；清零会让成本看板
     * （§4.2 #46）少算这部分支出，且无法从任何地方还原。
     * {@code case_count} 同样保留——失败 item 的产出本来就是 0，没有清零的意义。</p>
     *
     * @param taskId  任务（与 {@code itemIds} 交叉校验，防越权改别人的子项）
     * @param itemIds 待重投的子项
     * @param status  本次要重投的状态：{@code FAILED} 或 {@code SKIPPED}（{@code WHERE} 的一部分，
     *                也是并发抢占点——两个请求同时重投同一批时，后到的那次 affected = 0）
     * @param nowUtc  当前时刻（UTC，应用侧算，SQL 里不求当前时间）
     * @return 实际重投条数（0 表示这批 item 已不是 {@code status} 状态，被别的请求抢走了）
     */
    int requeueForRetry(@Param("taskId") Long taskId,
                        @Param("itemIds") List<Long> itemIds,
                        @Param("status") String status,
                        @Param("nowUtc") LocalDateTime nowUtc);
}
