/**
 * 任务详情页「重投失败项」的回归（`POST /api/tasks/{id}/retry`，§4.2 #28）。
 *
 * 锁五件事，每一条都是"实现写错了但页面看起来正常"的典型形态：
 *
 * 1. **状态闸门只有 `PARTIAL`/`FAILED`**：参数化跑全部 6 个状态。只测一两个的话，
 *    把 `RETRYABLE_STATUS` 写成"非 RUNNING 即可"这种漏判也能绿。
 * 2. **确认框挡在请求之前**：重投会重新调用模型、真花钱。断言"点开弹窗时
 *    `retryTask` 还没被调用"，以及"确认后只传了 taskId（body 整体省略）"——
 *    后者是契约本身（省略 body = `onlyFailed:true`），传成 `{}` 或
 *    `{onlyFailed:false}` 都会静默改变重投范围。
 * 3. **toast 里的数字必须是后端返回的 `requeued`**，不是 `task.failed`：
 *    并发重投时后者会偏大，而"看起来成功的错数字"比报错更难发现。
 * 4. **`43001` 的 message 原样展示**：后端文案里带当前状态的中文名，是用户
 *    唯一的排查线索。替换成"操作失败"就等于把它删了。
 * 5. **成功后必须重新订阅 SSE**：终态时后端已经 `close()` 了连接且重投时
 *    不推事件，漏了 `reconnect()` 的症状是"toast 说成功、页面永远停在已失败"。
 *
 * 另有一组 `— 终态兜底 refetch`，锁的是**另一个既有缺陷**：兜底请求原先写在渲染体里，
 * 每次重渲染都会重发（详见那组用例的注释）。
 *
 * `useTaskStream` 被整体打桩（而不是打桩 `@/api/sse`）：本页对流的依赖只有
 * `{items, terminal, connection, reconnect}` 四个字段，打桩 hook 能直接断言
 * `reconnect` 被调用、也能在用例中途翻转 `terminal`；打桩 EventSource 则要伪造帧序列，
 * 与本次改动的关注点无关。
 */

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ThemeProvider } from '@mui/material/styles';
import type { ReactElement } from 'react';
import theme from '@/theme';
import { TASK_STATUS } from '@/constants/status';
import { ApiError } from '@/api/http';
import type { GenTaskItemVO, GenTaskVO, TaskStreamState } from '@/types/task';

// 页面用到 4 个 task API，少 mock 一个会报「未导出」
vi.mock('@/api/task', () => ({
  getTask: vi.fn(),
  listTaskItems: vi.fn(),
  cancelTask: vi.fn(),
  retryTask: vi.fn(),
}));

/**
 * toast 打桩：断言**文案本身**（含 `requeued` 的数字），而不是"它被打印了"。
 *
 * `utils/toast.ts` 是"注册表 + console 降级"两段式，页面没挂 `ToastBridge` 时
 * 走 `console.error`——不打桩就既断言不了文案，又会把测试输出刷满。
 */
vi.mock('@/utils/toast', () => ({ toast: vi.fn(), registerToastHandler: vi.fn() }));

// hook 整体打桩：只为拿到可控的 `reconnect` 探针
vi.mock('@/hooks/useTaskStream', () => ({ useTaskStream: vi.fn() }));

import { getTask, listTaskItems, retryTask } from '@/api/task';
import { useTaskStream } from '@/hooks/useTaskStream';
import { toast } from '@/utils/toast';
import TaskDetail from '@/pages/tasks/TaskDetail';

const toastMock = vi.mocked(toast);
const getTaskMock = vi.mocked(getTask);
const listTaskItemsMock = vi.mocked(listTaskItems);
const retryTaskMock = vi.mocked(retryTask);
const useTaskStreamMock = vi.mocked(useTaskStream);

/** 重新订阅探针：重投成功后必须被调用一次。 */
const reconnectMock = vi.fn();

/**
 * `useTaskStream` 的可变返回：`terminal` 必须能在用例中途翻转，
 * 否则"终态兜底 refetch 只在终态那一刻跑一次"这件事根本没法测
 * （固定值只能测到"一直真"或"一直假"，两种都测不出"由假变真"）。
 *
 * 用 `mockImplementation` 而不是 `mockReturnValue`：每次渲染都会重新读这两个变量，
 * 用例里改完再 `rerender(ui())` 就能把新值送进页面。
 */
let streamTerminal = false;
let streamItems: TaskStreamState['items'] = [];

/** 6 个任务状态里，只有这两个允许重投（与后端 `TaskStatus#isRetryable()` 一致）。 */
const RETRYABLE_STATUS = ['PARTIAL', 'FAILED'];

/** 其余四个一律不可重投。 */
const NOT_RETRYABLE_STATUS = ['SUCCESS', 'CANCELED', 'RUNNING', 'PENDING'];

/**
 * 造一份任务详情。
 *
 * @param overrides 需要覆盖的字段
 * @returns `GenTaskVO`
 */
function buildTask(overrides: Partial<GenTaskVO> = {}): GenTaskVO {
  return {
    taskId: '7001',
    taskNo: 'T20261116-000007',
    scene: 'CASE_GENERATE',
    status: 'PARTIAL',
    progress: 100,
    done: 10,
    total: 10,
    success: 7,
    // 默认 3：与 `requeued: 3` 的用例刻意取同一个值，避免"数字对不对"被巧合掩盖；
    // 另有一条用例让两者不等，专门证明 toast 用的是 `requeued` 而不是 `task.failed`
    failed: 3,
    produced: 21,
    provider: 'mock',
    model: 'mock-1',
    docId: '100',
    errorCode: '',
    errorMsg: '',
    startedAt: '2026-11-16T10:00:00Z',
    finishedAt: '2026-11-16T10:05:00Z',
    createdAt: '2026-11-16T09:59:00Z',
    ...overrides,
  };
}

/** 造一条子项明细。 */
function buildItem(overrides: Partial<GenTaskItemVO> = {}): GenTaskItemVO {
  return {
    id: '8001',
    testPointId: '6001',
    unitRef: 'LoginService#login',
    status: 'FAILED',
    attempts: 2,
    caseCount: 0,
    degraded: false,
    promptTokens: 0,
    completionTokens: 0,
    costMicro: '0',
    latencyMs: 1200,
    errorCode: 'E_LLM_TIMEOUT',
    errorMsg: 'upstream timeout',
    startedAt: '2026-11-16T10:00:00Z',
    finishedAt: '2026-11-16T10:01:00Z',
    ...overrides,
  };
}

/**
 * `renderPage` 的返回值：RTL 的 render 结果 + 同一个 UI 工厂。
 *
 * `ui` 必须一起返回：`rerender` 要重新给一个 element，而 `QueryClient` 必须是**同一个实例**
 * （换实例等于整页重挂，`terminal` 由假变真这件事就测不出来了）。
 */
type RenderPageResult = ReturnType<typeof render> & { ui: () => ReactElement };

/**
 * 渲染任务详情页（必须走 `<Routes>` 才能拿到 `useParams().id`）。
 *
 * `retry: 0`：默认重试三次会让拒绝态用例多等两轮退避，CI 上表现为随机超时。
 *
 * @returns RTL 的 render 结果 + UI 工厂（供 `rerender` 复用同一个 QueryClient）
 */
function renderPage(): RenderPageResult {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: 0, refetchOnWindowFocus: false } },
  });

  const ui = (): ReactElement => (
    <QueryClientProvider client={queryClient}>
      <ThemeProvider theme={theme}>
        <MemoryRouter initialEntries={['/tasks/7001']}>
          <Routes>
            <Route path="/tasks/:id" element={<TaskDetail />} />
          </Routes>
        </MemoryRouter>
      </ThemeProvider>
    </QueryClientProvider>
  );

  return { ...render(ui()), ui };
}

/** 打开确认框并确认重投（三条用例共用，避免各自复制一遍点击序列）。 */
async function openAndConfirmRetry(): Promise<void> {
  fireEvent.click(await screen.findByRole('button', { name: '重投失败项' }));
  const dialog = await screen.findByRole('dialog');
  fireEvent.click(within(dialog).getByRole('button', { name: '确认重投' }));
}

/**
 * 把微任务队列跑空，给异步 refetch 一个"落地"的机会。
 *
 * 断言**没有**发请求时必须先给对方机会：直接 `expect(count).toBe(n)` 在 refetch
 * 还没来得及调 `queryFn` 时就已经通过了，那种绿是"什么都没等到"的绿。
 */
async function flushAsync(): Promise<void> {
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 20));
  });
}

beforeEach(() => {
  getTaskMock.mockReset().mockResolvedValue(buildTask());
  listTaskItemsMock.mockReset().mockResolvedValue([buildItem()]);
  retryTaskMock.mockReset().mockResolvedValue({ requeued: 3 });
  toastMock.mockClear();
  reconnectMock.mockReset();

  // 稳定的空数组：每次渲染换新数组会让 `useMemo` 的依赖永远变化
  streamItems = [];
  // 默认 false 的理由（**不是**为了绕开终态兜底的缺陷——那个缺陷已修）：
  // 本文件绝大多数用例断言的是"重投这个动作发了几次请求"，`terminal` 给真会让
  // 基线凭空多出两次兜底请求，`toBeGreaterThan(1)` 之类的断言就退化成"恒真"。
  // 终态兜底本身由文件末尾 `— 终态兜底 refetch` 的两条用例覆盖，那里显式把
  // `streamTerminal` 切成 true，是本缺陷的判别器。
  streamTerminal = false;
  useTaskStreamMock.mockReset().mockImplementation(() => ({
    snapshot: null,
    items: streamItems,
    terminal: streamTerminal,
    connection: 'closed',
    errorFrame: null,
    reconnect: reconnectMock,
  }));
});

afterEach(() => {
  cleanup();
});

describe('pages/tasks/TaskDetail — 重投按钮的状态闸门', () => {
  it.each(RETRYABLE_STATUS)('%s 状态下「重投失败项」可点', async (status) => {
    getTaskMock.mockResolvedValue(buildTask({ status: status as GenTaskVO['status'] }));

    renderPage();

    const button = (await screen.findByRole('button', { name: '重投失败项' })) as HTMLButtonElement;
    expect(button.disabled).toBe(false);
  });

  it.each(NOT_RETRYABLE_STATUS)(
    '%s 状态下「重投失败项」不可点，且 tooltip 说清当前状态',
    async (status) => {
      getTaskMock.mockResolvedValue(buildTask({ status: status as GenTaskVO['status'], failed: 0 }));

      renderPage();

      const button = (await screen.findByRole('button', {
        name: '重投失败项',
      })) as HTMLButtonElement;
      expect(button.disabled).toBe(true);

      // disabled 的按钮本身不收鼠标事件，tooltip 挂在外层 span 上（真实交互也是悬停 span）。
      // 直接 hover 按钮的话这条断言永远拿不到 tooltip，会静默变成"没测"。
      fireEvent.mouseOver(button.parentElement as HTMLElement);
      const tooltip = await screen.findByRole('tooltip');
      // 只说"不可重投"等于没说：用户会去猜是不是权限问题，所以必须带上当前状态的中文名
      expect(tooltip.textContent).toContain(TASK_STATUS[status].label);
    },
  );

  it('「重投失败项」与「取消任务」不共存于同一状态（终态没有取消）', async () => {
    getTaskMock.mockResolvedValue(buildTask({ status: 'PARTIAL' }));

    renderPage();

    expect(await screen.findByRole('button', { name: '重投失败项' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: '取消任务' })).toBeNull();
  });
});

describe('pages/tasks/TaskDetail — 重投前的二次确认', () => {
  it('点开确认框时一个请求都不发，并显示预计重投条数', async () => {
    renderPage();

    fireEvent.click(await screen.findByRole('button', { name: '重投失败项' }));

    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByText(/本次预计重投/)).toBeTruthy();
    // 条数来自 `task.failed`（number），不给数字的话用户对"这一下要花多少"没有参照
    expect(within(dialog).getByText('3')).toBeTruthy();
    // 会重新调用模型这件事必须在"点下去之前"说清，而不是点完再看 toast
    expect(within(dialog).getByText(/产生额外费用/)).toBeTruthy();
    expect(retryTaskMock).not.toHaveBeenCalled();
  });

  it('取消确认框时既不发请求，也不重新订阅 SSE', async () => {
    renderPage();

    fireEvent.click(await screen.findByRole('button', { name: '重投失败项' }));
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: '取消' }));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(retryTaskMock).not.toHaveBeenCalled();
    expect(reconnectMock).not.toHaveBeenCalled();
  });

  it('确认后调用 retryTask，且只传 taskId（body 整体省略 = onlyFailed:true）', async () => {
    renderPage();

    await openAndConfirmRetry();

    await waitFor(() => expect(retryTaskMock).toHaveBeenCalledTimes(1));
    // 断言"实参个数为 1"而不是只断言第一个参数：传 `{}` 或 `{onlyFailed:false}`
    // 都会静默改变重投范围（后者会把 SKIPPED 也重投，多花钱且用户没要求）
    expect(retryTaskMock.mock.calls[0]).toEqual(['7001']);
    expect(retryTaskMock.mock.calls[0]).toHaveLength(1);
  });
});

describe('pages/tasks/TaskDetail — 重投成功', () => {
  it('toast 报出后端返回的 requeued 数值，详情与明细重拉，并重新订阅 SSE', async () => {
    retryTaskMock.mockResolvedValue({ requeued: 3 });

    renderPage();

    await openAndConfirmRetry();

    await waitFor(() => expect(toastMock).toHaveBeenCalledWith('已重投 3 条子项', 'success'));

    // 任务状态、进度、失败数都被后端回滚了，详情不重拉就是"说成功了但页面没变"
    await waitFor(() => {
      expect(getTaskMock.mock.calls.length).toBeGreaterThan(1);
      expect(listTaskItemsMock.mock.calls.length).toBeGreaterThan(1);
    });

    // 终态时后端已 close() SSE，重投时又不推事件 → 重连只能由前端做。
    // 漏了这一步的症状是"toast 说成功、页面永远停在已失败"，而且不报错。
    await waitFor(() => expect(reconnectMock).toHaveBeenCalledTimes(1));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('toast 用的是 requeued 而不是 task.failed（并发下两者会不一致）', async () => {
    // 用户看到「有 5 条失败」，但实际只重投进去 2 条（其余已被另一次重投抢先置为 PENDING）
    getTaskMock.mockResolvedValue(buildTask({ failed: 5 }));
    retryTaskMock.mockResolvedValue({ requeued: 2 });

    renderPage();

    await openAndConfirmRetry();

    await waitFor(() => expect(toastMock).toHaveBeenCalledWith('已重投 2 条子项', 'success'));
    // 反向断言：不许拿 task.failed 凑数（那会报出 5，用户以为全重投了）
    expect(toastMock).not.toHaveBeenCalledWith('已重投 5 条子项', 'success');
  });
});

describe('pages/tasks/TaskDetail — 重投失败', () => {
  /** 后端 `43001` 的真实文案（`GenTaskService#retry` 拼的，含当前状态中文名）。 */
  const NOT_RETRYABLE_MESSAGE =
    '只有「部分成功」或「失败」的任务可以重投子项，当前状态：「执行中」';

  it('43001 时把后端 message 原样展示，并重拉任务详情', async () => {
    retryTaskMock.mockRejectedValue(new ApiError(43001, NOT_RETRYABLE_MESSAGE, 'trace-43001'));

    renderPage();

    await openAndConfirmRetry();

    // 断言的是**后端原文**：它带着当前状态，是用户唯一的排查线索
    expect(await screen.findByText(NOT_RETRYABLE_MESSAGE)).toBeTruthy();
    // 反向断言：不许被兜成通用文案（那正是"把线索删掉"的形态）
    expect(screen.queryByText('重投失败，请稍后重试')).toBeNull();
    expect(screen.queryByText('操作失败')).toBeNull();

    // 43001 的另一半来源是"状态被别人改了"，刷新后按钮会跟着变灰
    await waitFor(() => expect(getTaskMock.mock.calls.length).toBeGreaterThan(1));
    // 失败不算成功：不许弹 success toast
    expect(toastMock).not.toHaveBeenCalledWith(expect.stringContaining('已重投'), 'success');
  });

  it('40001（没有可重投的子项）也要提示，不许静默失败', async () => {
    retryTaskMock.mockRejectedValue(new ApiError(40001, '没有可重投的子项', 'trace-40001'));

    renderPage();

    await openAndConfirmRetry();

    expect(await screen.findByText('没有可重投的子项')).toBeTruthy();
    expect(reconnectMock).not.toHaveBeenCalled();
  });

  it('重新打开确认框时清掉上一次的失败文案', async () => {
    retryTaskMock.mockRejectedValue(new ApiError(40001, '没有可重投的子项', 'trace-40001'));

    renderPage();

    await openAndConfirmRetry();
    expect(await screen.findByText('没有可重投的子项')).toBeTruthy();

    // 关掉再打开：旧错误挂着会让人以为"这一次也失败了"
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: '取消' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

    fireEvent.click(await screen.findByRole('button', { name: '重投失败项' }));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).queryByText('没有可重投的子项')).toBeNull();
  });
});

/**
 * 终态兜底 refetch：**这条 describe 是一个真实缺陷的判别器**。
 *
 * 旧实现把兜底写在渲染体里（`if (terminal) { refetchItems(); refetchTask(); }`），
 * 注释却写着"一次性"。它一次都不是——只要 `terminal` 为真，每次重渲染都会重发两个请求。
 * 之所以线上没炸，是因为 react-query 默认的 `structuralSharing` 在数据深度相等时
 * 保持引用不变、不触发重渲染；**那是运气**，数据一变（另一个客户端改了任务、
 * SSE 补了一条 item）就进入"引用变 → 重渲染 → 再发两个请求"的风暴。
 *
 * 而重投这个功能恰好就在终态打开弹窗：打开、关掉、再打开，每次两个请求。
 * 所以下面第一条用例不是"顺手补个覆盖"，它是"旧实现必红"的那条。
 */
describe('pages/tasks/TaskDetail — 终态兜底 refetch', () => {
  it('terminal 由假变真时恰好兜一次底（不是零次，也不是两次）', async () => {
    const { rerender, ui } = renderPage();
    await screen.findByRole('button', { name: '重投失败项' });
    await flushAsync();

    // 基线：首屏那两次（详情 + 明细），此时 terminal 还是假
    const taskBefore = getTaskMock.mock.calls.length;
    const itemsBefore = listTaskItemsMock.mock.calls.length;
    expect(streamTerminal).toBe(false);

    streamTerminal = true;
    rerender(ui());

    // 恰好 +1：零次说明兜底没生效（SSE 丢了 item 就永远补不回来），
    // 两次说明又在别处发了一遍
    await waitFor(() => expect(getTaskMock.mock.calls.length).toBe(taskBefore + 1));
    await waitFor(() => expect(listTaskItemsMock.mock.calls.length).toBe(itemsBefore + 1));

    // 再给一轮机会：确认没有"第二发"在路上
    await flushAsync();
    expect(getTaskMock.mock.calls.length).toBe(taskBefore + 1);
    expect(listTaskItemsMock.mock.calls.length).toBe(itemsBefore + 1);
  });

  it('终态下无关重渲染（打开/关闭重投确认框、rerender）不会重发兜底请求', async () => {
    const { rerender, ui } = renderPage();
    await screen.findByRole('button', { name: '重投失败项' });
    await flushAsync();

    // 先把页面推到终态，并等那次兜底落地
    streamTerminal = true;
    rerender(ui());
    await flushAsync();

    const taskSettled = getTaskMock.mock.calls.length;
    const itemsSettled = listTaskItemsMock.mock.calls.length;

    // ① 打开确认框（一次重渲染）
    fireEvent.click(screen.getByRole('button', { name: '重投失败项' }));
    const dialog = await screen.findByRole('dialog');
    // ② 关掉（又一次重渲染）
    fireEvent.click(within(dialog).getByRole('button', { name: '取消' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    // ③ 再来一次与数据无关的 rerender
    rerender(ui());
    await flushAsync();

    // 旧实现里这三步会各打两次请求；修好后一次都不该多。
    // 断言"计数不变"必须先 `flushAsync()` 给对方机会——否则绿的是"什么都没等到"。
    expect(getTaskMock.mock.calls.length).toBe(taskSettled);
    expect(listTaskItemsMock.mock.calls.length).toBe(itemsSettled);
    // 顺带钉住：整个过程一次重投都没发生（别把"没发请求"测成"没渲染"）
    expect(retryTaskMock).not.toHaveBeenCalled();
  });

  it('terminal 回到假（重投成功后任务变回 RUNNING）会重置守卫，下次终态还能再兜一次底', async () => {
    const { rerender, ui } = renderPage();
    await screen.findByRole('button', { name: '重投失败项' });
    await flushAsync();

    // 第一次终态 → 兜一次
    streamTerminal = true;
    rerender(ui());
    await flushAsync();
    const afterFirstTerminal = getTaskMock.mock.calls.length;
    expect(afterFirstTerminal).toBeGreaterThanOrEqual(2);

    // 重投成功 → 任务回到 RUNNING，terminal 变假
    streamTerminal = false;
    rerender(ui());
    await flushAsync();

    // 第二次终态 → 必须再兜一次（漏了守卫的 reset，这里会是 0 次增量）
    streamTerminal = true;
    rerender(ui());
    await waitFor(() =>
      expect(getTaskMock.mock.calls.length).toBe(afterFirstTerminal + 1),
    );
  });
});
