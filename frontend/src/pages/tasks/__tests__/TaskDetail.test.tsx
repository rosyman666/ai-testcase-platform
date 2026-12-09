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
 * `useTaskStream` 被整体打桩（而不是打桩 `@/api/sse`）：本页对流的依赖只有
 * `{items, terminal, connection, reconnect}` 四个字段，打桩 hook 能直接断言
 * `reconnect` 被调用；打桩 EventSource 则要伪造帧序列，与本次改动的关注点无关。
 */

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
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
 * 渲染任务详情页（必须走 `<Routes>` 才能拿到 `useParams().id`）。
 *
 * `retry: 0`：默认重试三次会让拒绝态用例多等两轮退避，CI 上表现为随机超时。
 *
 * @returns RTL 的 render 结果
 */
function renderPage(): ReturnType<typeof render> {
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

  return render(ui());
}

/** 打开确认框并确认重投（三条用例共用，避免各自复制一遍点击序列）。 */
async function openAndConfirmRetry(): Promise<void> {
  fireEvent.click(await screen.findByRole('button', { name: '重投失败项' }));
  const dialog = await screen.findByRole('dialog');
  fireEvent.click(within(dialog).getByRole('button', { name: '确认重投' }));
}

beforeEach(() => {
  getTaskMock.mockReset().mockResolvedValue(buildTask());
  listTaskItemsMock.mockReset().mockResolvedValue([buildItem()]);
  retryTaskMock.mockReset().mockResolvedValue({ requeued: 3 });
  toastMock.mockClear();
  reconnectMock.mockReset();

  // 一个稳定的返回对象：每次渲染换新对象会让 `useMemo` 的依赖永远变化
  const streamState: TaskStreamState & { reconnect: () => void } = {
    snapshot: null,
    items: [],
    // 刻意给 false：为 true 时页面在渲染期就会 refetch（既有实现），
    // 会让"调用次数"这类断言变成测渲染次数，而不是测重投行为
    terminal: false,
    connection: 'closed',
    errorFrame: null,
    reconnect: reconnectMock,
  };
  useTaskStreamMock.mockReturnValue(streamState);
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
