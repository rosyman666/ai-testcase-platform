/**
 * `api/task.ts` 的 `retryTask` 契约回归（`POST /api/tasks/{id}/retry`，§4.2 #28）。
 *
 * 页面层的测试（`pages/tasks/__tests__/TaskDetail.test.tsx`）把 `retryTask` 整个打桩了，
 * 因此只能锁住"页面怎么调它"，锁不住"它怎么发请求"。而这条端点的语义恰好全在
 * **body 传不传**上：后端把 `req == null` 与 `req.onlyFailed == null` 都归一到
 * `onlyFailed = true`，所以前端多传一个 `{}` 或 `{onlyFailed: false}` 都不会报错，
 * 只会静默改变重投范围（后者会把 `SKIPPED` 也重投，多花钱且用户没要求）。
 * 这类"不报错的错"只能在 HTTP 边界上钉死。
 */

import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@/api/http', () => ({
  get: vi.fn(),
  post: vi.fn(),
}));

import { post } from '@/api/http';
import { retryTask } from '@/api/task';

const postMock = vi.mocked(post);

describe('api/task — retryTask', () => {
  beforeEach(() => {
    postMock.mockReset().mockResolvedValue({ requeued: 3 });
  });

  it('省略 req 时**不发 body**（等价 onlyFailed=true），返回值原样透出 requeued', async () => {
    await expect(retryTask('7001')).resolves.toEqual({ requeued: 3 });

    expect(postMock).toHaveBeenCalledTimes(1);
    const args = postMock.mock.calls[0];
    expect(args[0]).toBe('/tasks/7001/retry');
    // 关键断言：第二个实参必须是 `undefined`（axios 收到 undefined 就不发 body），
    // 不能是 `{}`。补一个 `req ?? {}` 之类的"看起来更整洁"的兜底，后端行为不变，
    // 但网络面板会显示前端显式选了 `{}`——排查"到底谁决定重投范围"时这就是一条
    // 误导线索。**不能用 `toHaveLength(1)` 来锁**：调用点是 `post(url, req)`，
    // 省略 req 时实参个数仍是 2、只是值为 undefined，那条断言会恒红。
    expect(args[1]).toBeUndefined();
  });

  it('传了 req 就原样透出：itemIds 与 onlyFailed 都不做本地裁剪/合并', async () => {
    // 后端约定"itemIds 优先、不与 onlyFailed 取交集"；前端若自作聪明删掉 onlyFailed
    // 或反过来做交集，这里必须红——两种做法都会让"我选了三条只重投两条"无法解释。
    const req = { itemIds: ['8001', '8002'], onlyFailed: false };

    await retryTask('7001', req);

    expect(postMock).toHaveBeenCalledWith('/tasks/7001/retry', req);
  });

  it('taskId 是字符串且原样拼进路径（Long 全局序列化为 String）', async () => {
    await retryTask('9007199254740993');

    // 超过 Number.MAX_SAFE_INTEGER 的 ID：写死成 number 会在这一位被截断
    expect(postMock.mock.calls[0][0]).toBe('/tasks/9007199254740993/retry');
  });
});
