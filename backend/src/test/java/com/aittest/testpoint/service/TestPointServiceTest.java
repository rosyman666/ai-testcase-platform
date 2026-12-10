package com.aittest.testpoint.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aittest.common.PageQuery;
import com.aittest.common.enums.TestPointStatus;
import com.aittest.generation.support.MybatisPlusLambdaCache;
import com.aittest.testpoint.domain.TestPoint;
import com.aittest.testpoint.domain.TestPointHasher;
import com.aittest.testpoint.dto.TestPointDraft;
import com.aittest.testpoint.mapper.TestPointMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

/**
 * 测试点去重与状态流转的回归测试（验收 ④）。
 *
 * <p><b>为什么用 mock 而不是连库</b>：被测的是<b>决策逻辑</b>——"这一条该插、该忽略、还是该复活"，
 * 输入是已有行的集合。连库测会把 MySQL 的唯一索引语义、事务、时区一并卷进来，
 * 而那些各有各的测试（D-18 的 MySQL-only 场景）。这里只用 mock 喂"库里已有什么"，
 * 断言"服务端发出了什么写操作"，覆盖更准也更快。</p>
 *
 * <p><b>本类要挡住的具体事故</b>：重复抽取导致数量翻倍、人工修订被模型覆盖、
 * 人停用的点被 AI 复活、模型抽风漏抽一条导致该点永久消失。四个都不会抛异常，
 * 只会让评审页上的数字和内容悄悄变。</p>
 *
 * <p><b>还有第五个，同样不抛异常</b>：多单元并行抽取时，后到的单元会撞上唯一索引
 * {@code uk_test_point_doc_hash}（它的 {@code selectByDocId} 看不到别的单元<b>尚未提交</b>的插入）。
 * 若整单元回滚，该接口抽出的测试点<b>一条都不落库</b>，而任务仍报成功，
 * 表现只是"抽取数偏小、指标分母偏小"，排障时看不到一行报错。
 * 本类末尾三条「撞键」用例就是这段 catch 的边界锁：<b>只跳过该条（其余 draft 照常落库）、
 * 撞键的 hash 仍留在 {@code keptHashes}（否则收尾时会把并发单元刚写入的点误标 {@code SUPERSEDED}）、
 * 其它完整性错误必须原样抛出（否则字段超长这类真 bug 会被永久藏起来）</b>。</p>
 *
 * <p><b>两阶段 API 是端到端验收抓出来的真设计错误</b>（见 §11.1 D-26）：
 * {@code mergeExtraction} 按<b>单元</b>做去重合并，{@code supersedeMissing} 按<b>整篇文档</b>
 * 做取代判定，两者时间尺度不同。曾经把它们写在同一个方法里，结果是多单元文档中
 * 单元之间互相踩——第 1 个单元处理完就把后面单元的产出标掉，ACTIVE 数随机。
 * 最后两条测试就是这个事故的回归锁。</p>
 *
 * @author 寇豆码
 */
@ExtendWith(MockitoExtension.class)
class TestPointServiceTest {

    /** 所属文档。 */
    private static final Long DOC = 900L;

    /** 来源定位。 */
    private static final String REF = "operation:createUser";

    /** 提示词版本。 */
    private static final String PROMPT_VERSION = "testpoint_extract.v1";

    /**
     * 「撞键」用例里那条被并发单元抢先写进去的 draft 标题。
     *
     * <p>用它把后到者从同单元其它 draft 里区分出来：只有这一条会让 {@code insert} 抛
     * {@link DuplicateKeyException}，其余照常返回 —— 这样"撞键之后是否继续处理剩余 draft"
     * 才能被观测到（一撞就 {@code break} 时，后面的 draft 连 {@code insert} 都不会调）。</p>
     */
    private static final String COLLIDING_TITLE = "创建用户";

    @Mock
    private TestPointMapper mapper;

    private TestPointService service;

    @BeforeEach
    void setUp() {
        service = new TestPointService(mapper);
    }

    /**
     * 安装 lambda 列缓存：排序用例要读 {@code wrapper.getSqlSegment()}，
     * 而 {@code orderBy(..., TestPoint::getCreatedAt)} 解析列名需要 TableInfo。
     * 类里其余用例不拼 wrapper，装了也无副作用（{@code install()} 幂等）。
     */
    @BeforeAll
    static void installLambdaCache() {
        MybatisPlusLambdaCache.install();
    }

    /**
     * 构造一条已有行。
     *
     * @param title    标题
     * @param category 分类
     * @param status   状态
     * @return 实体
     */
    private TestPoint row(String title, String category, String status) {
        TestPoint point = new TestPoint();
        point.setId((long) title.hashCode());
        point.setDocId(DOC);
        point.setTitle(title);
        point.setCategory(category);
        point.setStatus(status);
        point.setContentHash(TestPointHasher.hashOf(DOC, title, category));
        point.setDescription("人工修订过的描述，不该被覆盖");
        point.setRiskLevel("HIGH");
        return point;
    }

    /**
     * 构造一条模型产出。
     *
     * @param title    标题
     * @param category 分类
     * @return draft
     */
    private TestPointDraft draft(String title, String category) {
        return new TestPointDraft(title, category, "MEDIUM", "模型写的描述", REF);
    }

    /**
     * 构造一条 MySQL 1062 撞键异常（Spring 把 1062 归一成 {@link DuplicateKeyException}，
     * 原始文案原样保留在 message 里）。
     *
     * @param hash 撞上的去重键
     * @return 异常
     */
    private static DuplicateKeyException duplicateKey(String hash) {
        return new DuplicateKeyException(
                "Duplicate entry '" + hash + "' for key 'test_point.uk_test_point_doc_hash'");
    }

    @Test
    @DisplayName("④ 全新点：插入，返回新增条数")
    void insertsNewPoints() {
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>());

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft("创建用户", "FUNCTIONAL"), draft("name 超长报错", "BOUNDARY")),
                1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isEqualTo(2);
        assertThat(merged.keptHashes()).hasSize(2);
        verify(mapper, times(2)).insert(any(TestPoint.class));
        verify(mapper, never()).updateById(any(TestPoint.class));
    }

    @Test
    @DisplayName("④ 重复抽取：命中已有 ACTIVE 行时一字不动（人工修订的描述/风险等级必须活下来）")
    void keepsExistingActiveUntouched() {
        TestPoint existing = row("创建用户", "FUNCTIONAL", TestPointStatus.ACTIVE.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(existing));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(new TestPointDraft("创建用户", "FUNCTIONAL", "LOW", "模型这次写的另一版描述", REF)),
                1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isZero();
        verify(mapper, never()).insert(any(TestPoint.class));
        // 关键断言：一次 update 都不许有 —— 有就说明模型的值盖掉了人工修订
        verify(mapper, never()).updateById(any(TestPoint.class));
        assertThat(existing.getDescription()).isEqualTo("人工修订过的描述，不该被覆盖");
        assertThat(existing.getRiskLevel()).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("人停用的点不许被 AI 复活：命中 DISABLED 行时一字不动")
    void neverRevivesDisabled() {
        TestPoint disabled = row("创建用户", "FUNCTIONAL", TestPointStatus.DISABLED.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(disabled));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft("创建用户", "FUNCTIONAL")), 1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isZero();
        verify(mapper, never()).insert(any(TestPoint.class));
        verify(mapper, never()).updateById(any(TestPoint.class));
        assertThat(disabled.getStatus()).isEqualTo(TestPointStatus.DISABLED.code());
    }

    @Test
    @DisplayName("SUPERSEDED 的点被再次抽到时复活：模型漏抽是随机的，不该把点永久埋掉")
    void revivesSuperseded() {
        TestPoint superseded = row("创建用户", "FUNCTIONAL", TestPointStatus.SUPERSEDED.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(superseded));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft("创建用户", "FUNCTIONAL")), 1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isZero();      // 复活不算新增
        verify(mapper, never()).insert(any(TestPoint.class));
        assertThat(superseded.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());
        // 复活只改状态，描述仍是人工写的那版
        assertThat(superseded.getDescription()).isEqualTo("人工修订过的描述，不该被覆盖");
    }

    @Test
    @DisplayName("④ 本轮没再产出的 ACTIVE 行置 SUPERSEDED（不是删除：用例还引用着它们）")
    void supersedesVanishedPoints() {
        TestPoint kept = row("创建用户", "FUNCTIONAL", TestPointStatus.ACTIVE.code());
        TestPoint vanished = row("name 超长报错", "BOUNDARY", TestPointStatus.ACTIVE.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(kept, vanished));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft("创建用户", "FUNCTIONAL")), 1L, null, REF, PROMPT_VERSION);
        int superseded = service.supersedeMissing(DOC, merged.keptHashes());

        assertThat(superseded).isEqualTo(1);
        assertThat(kept.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());
        assertThat(vanished.getStatus()).isEqualTo(TestPointStatus.SUPERSEDED.code());
    }

    @Test
    @DisplayName("DISABLED 的点本轮没抽到也保持 DISABLED：状态是人定的，不由抽取轮次改写")
    void leavesDisabledAloneWhenVanished() {
        TestPoint disabled = row("创建用户", "FUNCTIONAL", TestPointStatus.DISABLED.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(disabled));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft("另一个点", "EXCEPTION")), 1L, null, REF, PROMPT_VERSION);
        service.supersedeMissing(DOC, merged.keptHashes());

        assertThat(disabled.getStatus()).isEqualTo(TestPointStatus.DISABLED.code());
    }

    @Test
    @DisplayName("同批内重复只留第一条：'哪条算数'必须确定，不能随模型措辞随机")
    void dedupesWithinBatch() {
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>());

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(new TestPointDraft("创建用户", "FUNCTIONAL", "HIGH", "第一条", REF),
                        new TestPointDraft("  创建用户  ", "FUNCTIONAL", "LOW", "第二条，同名同分类", REF)),
                1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isEqualTo(1);
        ArgumentCaptor<TestPoint> captor = ArgumentCaptor.forClass(TestPoint.class);
        verify(mapper, times(1)).insert(captor.capture());
        // 取的是第一条：描述是"第一条"
        assertThat(captor.getValue().getDescription()).isEqualTo("第一条");
    }

    @Test
    @DisplayName("sourceRef 用服务端的值，不采信模型写的")
    void usesServerSideSourceRef() {
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>());

        service.mergeExtraction(DOC,
                List.of(new TestPointDraft("创建用户", "FUNCTIONAL", "MEDIUM", "描述",
                        "operation:这个接口不存在")),   // 模型写错来源
                1L, null, REF, PROMPT_VERSION);

        ArgumentCaptor<TestPoint> captor = ArgumentCaptor.forClass(TestPoint.class);
        verify(mapper).insert(captor.capture());
        assertThat(captor.getValue().getSourceRef()).isEqualTo(REF);
        assertThat(captor.getValue().getPromptVersion()).isEqualTo(PROMPT_VERSION);
    }

    @Test
    @DisplayName("回归：单元级合并不做取代 —— 后面的单元不得标掉前面单元的产出")
    void mergeNeverSupersedesAcrossUnits() {
        // 库里已有单元 1 的产出
        TestPoint fromUnit1 = row("创建用户", "FUNCTIONAL", TestPointStatus.ACTIVE.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(fromUnit1));

        // 单元 2 抽出一个与单元 1 无关的新点
        service.mergeExtraction(DOC, List.of(draft("name 超长报错", "BOUNDARY")),
                2L, null, "operation:updateUser", PROMPT_VERSION);

        // 关键：单元 2 落库时，单元 1 的产出必须仍是 ACTIVE。
        // 取代是文档级动作，此刻还没轮到它做 —— 提前做就是那场 ACTIVE 数随机的事故
        assertThat(fromUnit1.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());
        verify(mapper, never()).updateById(any(TestPoint.class));
    }

    @Test
    @DisplayName("supersedeMissing 等所有单元完成后统一判定：只取代本轮真正没再产出的点")
    void supersedesOnceAfterAllUnits() {
        TestPoint keptByUnit1 = row("创建用户", "FUNCTIONAL", TestPointStatus.ACTIVE.code());
        TestPoint vanished = row("旧点", "EXCEPTION", TestPointStatus.ACTIVE.code());
        when(mapper.selectByDocId(DOC)).thenReturn(List.of(keptByUnit1, vanished));

        // 两个单元各抽各的，期间谁都不许动 vanished
        TestPointService.MergeOutcome u1 = service.mergeExtraction(DOC,
                List.of(draft("创建用户", "FUNCTIONAL")), 1L, null, "operation:createUser", PROMPT_VERSION);
        TestPointService.MergeOutcome u2 = service.mergeExtraction(DOC,
                List.of(draft("新点", "BOUNDARY")), 2L, null, "operation:updateUser", PROMPT_VERSION);
        assertThat(vanished.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());

        // 全部单元完成后，把 kept 汇总成一份，取代只做这一次
        Set<String> kept = new HashSet<>(u1.keptHashes());
        kept.addAll(u2.keptHashes());
        int superseded = service.supersedeMissing(DOC, kept);

        assertThat(superseded).isEqualTo(1);
        assertThat(keptByUnit1.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());
        assertThat(vanished.getStatus()).isEqualTo(TestPointStatus.SUPERSEDED.code());
    }

    // ------------------------------------------------------------------
    // 并发单元撞唯一键 uk_test_point_doc_hash（mergeExtraction 的 catch 分支）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("撞键只跳过该条：其余 draft 照常落库，方法不抛异常（一撞就跳出循环时这条红）")
    void skipsOnlyCollidingDraftAndInsertsRest() {
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>());
        // 模拟后到者的处境：本事务的 selectByDocId 看不到别的单元未提交的行，插入时才撞上唯一索引。
        // 只让 COLLIDING_TITLE 这一条抛，其余照常返回 —— 撞键前后都要有 draft，才看得出有没有跳出循环。
        when(mapper.insert(any(TestPoint.class))).thenAnswer(invocation -> {
            TestPoint entity = invocation.getArgument(0);
            if (COLLIDING_TITLE.equals(entity.getTitle())) {
                throw duplicateKey(entity.getContentHash());
            }
            return 1;
        });

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft(COLLIDING_TITLE, "FUNCTIONAL"),
                        draft("name 超长报错", "BOUNDARY"),
                        draft("重复提交订单", "EXCEPTION")),
                1L, null, REF, PROMPT_VERSION);

        // 撞键那条不算新增：3 条 draft、1 条撞键 → 2 条落库。
        // 这条断言挡的是「循环被中断」：inserted++ 在 insert 成功返回之后才执行，
        // 撞键那条是抛异常离开的、从不计数，所以 catch 里改写 break/return 时这里是 0，不是 1 或 2
        assertThat(merged.inserted()).isEqualTo(2);
        // 下面这条挡的是另外两件事，与上面那条分工不同、不能互相替代：
        // · 「撞键后把剩余 draft 静默跳过、但仍能凑出 inserted=2」（凑数能骗过 inserted，骗不过调用次数与标题序列）
        // · 「顺序被重排」：将来若改成"先筛一批再批量插"，只要漏掉撞键条之后的那两条，containsExactly 立刻红
        ArgumentCaptor<TestPoint> captor = ArgumentCaptor.forClass(TestPoint.class);
        verify(mapper, times(3)).insert(captor.capture());
        assertThat(captor.getAllValues()).extracting(TestPoint::getTitle)
                .containsExactly(COLLIDING_TITLE, "name 超长报错", "重复提交订单");
        verify(mapper, never()).updateById(any(TestPoint.class));
    }

    @Test
    @DisplayName("撞键时 hash 必须留在 keptHashes：否则收尾会把并发单元刚写入的点误标 SUPERSEDED")
    void keepsCollidingHashInKeptHashes() {
        // 并发单元先写入的那一行。两个视图分别对应两个时刻：
        // 第一次是 mergeExtraction 开盘时的快照（看不到对方未提交的插入），
        // 第二次是文档收尾时 supersedeMissing 的快照（那时对方的行已提交、已经可见）。
        TestPoint writtenByOtherUnit = row(COLLIDING_TITLE, "FUNCTIONAL", TestPointStatus.ACTIVE.code());
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>(), List.of(writtenByOtherUnit));
        when(mapper.insert(any(TestPoint.class)))
                .thenThrow(duplicateKey(TestPointHasher.hashOf(DOC, COLLIDING_TITLE, "FUNCTIONAL")));

        TestPointService.MergeOutcome merged = service.mergeExtraction(DOC,
                List.of(draft(COLLIDING_TITLE, "FUNCTIONAL")), 1L, null, REF, PROMPT_VERSION);

        assertThat(merged.inserted()).isZero();
        String collidingHash = TestPointHasher.hashOf(DOC, COLLIDING_TITLE, "FUNCTIONAL");
        // 本类最该锁的一条：seen.add(hash) 在插入之前执行，catch 里刻意不移除
        assertThat(merged.keptHashes())
                .as("撞键的 hash 是 supersedeMissing 的输入，少一个就会把这一点判成「本轮没再产出」")
                .contains(collidingHash);

        // 联动断言：把这次返回的 keptHashes 直接喂给文档级取代判定，
        // 证明"撞键"没有被误当成"本轮没抽到"。若 catch 里顺手 seen.remove(hash)，
        // 下面两条会同时红 —— 事故从「少插一条」恶化成「把已有的点标掉」
        int superseded = service.supersedeMissing(DOC, merged.keptHashes());

        assertThat(superseded).isZero();
        assertThat(writtenByOtherUnit.getStatus()).isEqualTo(TestPointStatus.ACTIVE.code());
        verify(mapper, never()).updateById(any(TestPoint.class));
    }

    @Test
    @DisplayName("只捕唯一键冲突：字段超长等其它完整性错误必须原样抛出（吞掉就等于把真 bug 藏起来）")
    void rethrowsOtherIntegrityViolations() {
        when(mapper.selectByDocId(DOC)).thenReturn(new ArrayList<>());
        when(mapper.insert(any(TestPoint.class)))
                .thenThrow(new DataIntegrityViolationException("Data too long for column 'title' at row 1"));

        // 注意继承方向：DuplicateKeyException 是 DataIntegrityViolationException 的**子类**，
        // 所以"窄的 catch"必然漏过父类异常。反过来说，谁把 catch 放宽到父类（想多兜一点），
        // 这条就会红 —— 那正是字段超长、非空约束这类真 bug 被永久咽下去的时刻
        assertThatThrownBy(() -> service.mergeExtraction(DOC,
                List.of(draft(COLLIDING_TITLE, "FUNCTIONAL")), 1L, null, REF, PROMPT_VERSION))
                .isExactlyInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("Data too long");
    }

    // ------------------------------------------------------------------
    // 列表排序方向（§11.1 D-55）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("列表默认 created_at DESC（把 isAsc 写回 desc 时这条必须红：新点会排到最后一页）")
    void pageDefaultSortsByCreatedAtDesc() {
        when(mapper.selectPage(any(), any())).thenReturn(emptyPage());

        service.page(DOC, null, null, new PageQuery());

        String sql = capturedWrapperSql();
        assertThat(sql).containsIgnoringCase("created_at DESC").containsIgnoringCase("id DESC");
        // 反向断言才是承重那句：正向断言在"整段 ORDER BY 消失"时也会绿，只有它能钉住方向
        assertThat(sql).as("默认必须是降序，升序会把最新测试点排到最后一页")
                .doesNotContainIgnoringCase("created_at ASC");
    }

    @Test
    @DisplayName("显式 sort=createdAt,asc 时按 ASC（与默认方向相反，才能证明是「跟参数走」而不是「恒降序」）")
    void pageHonoursAscendingSort() {
        when(mapper.selectPage(any(), any())).thenReturn(emptyPage());
        PageQuery query = new PageQuery();
        query.setSort("createdAt,asc");

        service.page(DOC, null, null, query);

        String sql = capturedWrapperSql();
        assertThat(sql).containsIgnoringCase("created_at ASC");
        assertThat(sql).as("显式 asc 时不能再出现 created_at DESC（方向被写死成降序时这条红）")
                .doesNotContainIgnoringCase("created_at DESC");
        // 末尾的 id DESC 与主排序无关，恒在：它是同时间戳下的稳定兜底
        assertThat(sql).containsIgnoringCase("id DESC");
    }

    /**
     * 捕获 {@code page} 发出的 wrapper 的 SQL 段（列名与方向都在里面，不需要连库）。
     *
     * @return SQL 片段，形如 {@code ORDER BY created_at DESC,id DESC}
     */
    @SuppressWarnings("unchecked")
    private String capturedWrapperSql() {
        ArgumentCaptor<LambdaQueryWrapper<TestPoint>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).selectPage(any(), captor.capture());
        return captor.getValue().getSqlSegment();
    }

    /**
     * 空分页结果（本类只关心 wrapper，不关心数据）。
     *
     * @return 分页对象
     */
    private static Page<TestPoint> emptyPage() {
        Page<TestPoint> page = new Page<>(1, 20);
        page.setRecords(List.of());
        page.setTotal(0L);
        return page;
    }
}
