/**
 * 任务域 API。全部走 `http.ts` 统一出口（自动解包 `ApiResponse.data`）。
 *
 * `retryTask` 对应的 `POST /api/tasks/{id}/retry` 已交付（§4.2 #28）；
 * 状态闸门（只有 `PARTIAL`/`FAILED` 可重投）由后端状态机兜底，
 * UI 层仍应前置禁用按钮——让用户在点下去之前就知道不能重投，
 * 比点完弹一条 `43001` 的 toast 要好。
 */

import { get, post } from '@/api/http';
import type {
  GenTaskVO,
  GenTaskItemVO,
  GenTaskCreateReq,
  GenTaskCreateResult,
  GenTaskCancelResult,
  GenTaskRetryReq,
  GenTaskRetryResult,
} from '@/types/task';
import type { PageResult } from '@/types/common';

/**
 * 创建任务。
 *
 * ⚠️ **入参必填 `scene`**（D-49），缺了直接 40001「场景不能为空」。
 * `unitRefs` 与 `testPointIds` 二选一。**没有 `templateCode`/`timeoutSec`**，传了被静默忽略。
 *
 * @param req 创建参数
 * @returns `{taskId, taskNo}`
 */
export function createTask(req: GenTaskCreateReq): Promise<GenTaskCreateResult> {
  return post<GenTaskCreateResult>('/tasks', req);
}

/**
 * 获取任务详情。
 *
 * @param taskId 任务 ID
 * @returns `GenTaskVO`（18 字段，**不含 tokens/cost**，D-51）
 */
export function getTask(taskId: string): Promise<GenTaskVO> {
  return get<GenTaskVO>(`/tasks/${taskId}`);
}

/**
 * 任务列表（分页）。
 *
 * @param params 筛选与分页参数
 * @returns 分页结果
 */
export function listTasks(params?: {
  scene?: string;
  status?: string;
  docId?: string;
  page?: number;
  size?: number;
}): Promise<PageResult<GenTaskVO>> {
  // 若返回 40401，先确认 GET /api/tasks 是否已交付，而不是先怀疑筛选条件——
  // "静默空列表"会被误读成"筛选条件写错了"，排查方向完全相反。
  return get<PageResult<GenTaskVO>>('/tasks', params);
}

/**
 * 获取任务的逐 item 明细。
 *
 * **这是明细的唯一权威来源**（SSE 是有损通道），渲染顺序必须"先拉全量再叠 SSE 增量"。
 *
 * @param taskId 任务 ID
 * @returns item 列表（按 `id ASC` = 插入顺序）
 */
export function listTaskItems(taskId: string): Promise<GenTaskItemVO[]> {
  return get<GenTaskItemVO[]>(`/tasks/${taskId}/items`);
}

/**
 * 取消任务。
 *
 * @param taskId 任务 ID
 * @returns 取消结果
 */
export function cancelTask(taskId: string): Promise<GenTaskCancelResult> {
  return post<GenTaskCancelResult>(`/tasks/${taskId}/cancel`);
}

/**
 * 重投失败子项（`POST /api/tasks/{id}/retry`，§4.2 #28）。
 *
 * 三件读代码的人一定会问的事，先说清：
 *
 * 1. **`req` 可以整体省略**，省略等价于 `{onlyFailed: true}`——后端
 *    `@RequestBody(required = false)` + `onlyFailedOrDefault()` 把"没传 body"
 *    和"传了空对象"归一到同一分支。所以 `retryTask(id)` 就是"把失败的再跑一遍"，
 *    不需要为了表达这个意思多拼一个对象出来。
 * 2. **`itemIds` 与 `onlyFailed` 同时传时前者优先、不做交集**。见
 *    {@link GenTaskRetryReq} 的注释：点名了具体子项，筛选条件就没有作用对象了。
 * 3. **`requeued` 是实际重投条数，并发下可能拿到 `40001` 而不是 0**。后端靠
 *    `UPDATE` 的 affected rows 判定（不是先 SELECT 再 UPDATE），两个请求同时重投
 *    同一批时后到的那次一行都没改到，直接抛 `40001`「没有可重投的子项」。
 *    因此调用方**不要写 `requeued === 0` 的成功分支**，那是不可达代码。
 *
 * 错误码（`http.ts` 已统一 toast 后端 message，这里只负责把 `ApiError` 抛给页面）：
 * - `43001` 当前任务状态不支持重投（只有 `PARTIAL`/`FAILED` 可以），
 *   message 里带当前状态的中文名，**原样展示**即可，不要替换成"操作失败"；
 *   并发重投导致状态被改走时也复用这个码（处置动作同为"刷新后再说"）。
 * - `40001` 没有可重投的子项 / `itemIds` 不合法（不存在、跨任务、状态不允许）。
 *
 * @param taskId 任务 ID（字符串，与 `GenTaskVO.taskId` 同口径）
 * @param req 重投范围，省略 = `{onlyFailed: true}`
 * @returns `{requeued}`：实际被重新置为待执行的子项条数
 */
export function retryTask(taskId: string, req?: GenTaskRetryReq): Promise<GenTaskRetryResult> {
  // 注意是 `req` 而不是 `req ?? {}`：传 `{}` 与不传在后端等价，但显式传空对象会让
  // 网络面板里看起来"前端做了选择"，排查时容易误判是谁在决定重投范围。
  return post<GenTaskRetryResult>(`/tasks/${taskId}/retry`, req);
}
