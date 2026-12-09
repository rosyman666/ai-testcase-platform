/**
 * 任务详情页。顶部汇总 + 进度条 + item 明细表 + 取消/重投失败项按钮。
 *
 * ⚠️ **渲染顺序必须"先 `GET /items` 拉全量，再叠 SSE 增量"**（§4.6）：
 * 终态后打开页面时 SSE 只有一帧 snapshot、明细一条都拿不到；
 * 反过来的后果是"页面先显示 3 条、200ms 后突然变成 40 条"。
 *
 * ⚠️ **顶部汇总只显示 done/total/success/failed/produced**（D-51）：
 * `GenTaskVO` 没有 tokens/cost，照文档写会渲染空值被误判成"后端没算成本"。
 *
 * ⚠️ **重投成功后必须 `stream.reconnect()`**：任务从终态回到 `RUNNING`，但终态那一刻
 * 后端已经 `close()` 了 SSE 连接（§4.5，否则浏览器会自动重连造成无限循环），
 * 且后端在重投时**刻意不推事件**——那一刻没人连着，推了也是丢。所以"重新订阅"
 * 是前端的责任，漏了它的症状是"点了重投、toast 说成功、页面永远停在已失败"。
 */

import { useEffect, useMemo, useRef, useState } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Typography from '@mui/material/Typography';
import Paper from '@mui/material/Paper';
import Table from '@mui/material/Table';
import TableBody from '@mui/material/TableBody';
import TableCell from '@mui/material/TableCell';
import TableContainer from '@mui/material/TableContainer';
import TableHead from '@mui/material/TableHead';
import TableRow from '@mui/material/TableRow';
import Chip from '@mui/material/Chip';
import Tooltip from '@mui/material/Tooltip';
import Alert from '@mui/material/Alert';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import ArrowBackIcon from '@mui/icons-material/ArrowBack';
import { useMutation, useQuery } from '@tanstack/react-query';
import PageHeader from '@/components/common/PageHeader';
import StatusChip from '@/components/common/StatusChip';
import EmptyState from '@/components/common/EmptyState';
import ProgressTimeline from '@/pages/tasks/ProgressTimeline';
import { getTask, listTaskItems, cancelTask, retryTask } from '@/api/task';
import { ApiError } from '@/api/http';
import { useTaskStream } from '@/hooks/useTaskStream';
import { TASK_STATUS } from '@/constants/status';
import { toast } from '@/utils/toast';
import type { GenTaskItemVO, ItemFramePayload, TaskStatusCode } from '@/types/task';

/**
 * 允许重投的任务状态。
 *
 * **只放 `PARTIAL` / `FAILED`**，与后端 `TaskStatus#isRetryable()` 逐字一致：
 * - `SUCCESS`：没有需要重跑的子项，放行等于"花一次模型调用重算已有产出"；
 * - `CANCELED`：用户主动停的，重投等于撤销自己的取消意图（要跑就该重新建任务）；
 * - `PENDING` / `RUNNING`：子项本来就在队列里/正在跑，重投会与在跑的 worker
 *   抢同一条 item（后端因此在状态机之前就把这种情况拦成 `43001`）。
 *
 * 这里前置禁用不是为了替代后端校验，而是为了让用户在**点下去之前**就知道不能重投，
 * 而不是点完再看一条 toast。
 */
const RETRYABLE_STATUS: ReadonlySet<TaskStatusCode> = new Set<TaskStatusCode>(['PARTIAL', 'FAILED']);

/**
 * 任务详情页。
 *
 * @returns 页面
 */
export default function TaskDetail(): JSX.Element {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const [retryConfirmOpen, setRetryConfirmOpen] = useState<boolean>(false);

  // REST：任务基础信息 + 逐 item 明细（权威来源）
  const { data: task, isLoading: taskLoading, error: taskError, refetch: refetchTask } = useQuery({
    queryKey: ['task', id],
    queryFn: () => getTask(id!),
    enabled: !!id,
  });

  const { data: items, refetch: refetchItems } = useQuery({
    queryKey: ['task-items', id],
    queryFn: () => listTaskItems(id!),
    enabled: !!id,
  });

  // SSE：增量加速
  const stream = useTaskStream(id);
  // 提到局部变量：`stream` 对象每次渲染都是新的，effect/mutation 里直接引用会读到旧闭包
  const reconnectStream = stream.reconnect;

  /**
   * 重投失败子项。
   *
   * 成功后三件事都要做，缺一件用户就会看到"说成功了但页面没变"：
   * 1. `toast` 报出**实际**条数（`requeued` 可能小于用户预期的条数）；
   * 2. 任务详情 + item 明细重新拉取（状态、进度、失败数都被后端回滚了）；
   * 3. `reconnectStream()` 重新订阅 SSE（终态时连接已被后端关掉，见文件头注释）。
   */
  const retryMutation = useMutation({
    mutationFn: () => retryTask(id!),
    onSuccess: (result) => {
      toast(`已重投 ${result.requeued} 条子项`, 'success');
      setRetryConfirmOpen(false);
      void refetchTask();
      void refetchItems();
      reconnectStream();
    },
    onError: () => {
      // 错误文案**不在这里替换**：`43001` 的 message 里带当前状态的中文名
      // （"只有「部分成功」或「失败」的任务可以重投子项，当前状态：「执行中」"），
      // 改成"操作失败"就把用户唯一的排查线索删了。原文由弹窗内的 Alert 展示。
      //
      // 重拉一次详情：`43001` 的另一半来源是"状态被别人改了"（并发重投 / 超时回收），
      // 刷新后按钮会跟着变灰，用户能看懂"不是我点错了，是任务已经不是那个状态了"。
      void refetchTask();
    },
  });

  // 合并：先 /items 全量，再叠 SSE 增量（SSE 的更新覆盖同 itemId 的行）
  const mergedItems = useMemo(() => {
    const base = new Map<string, GenTaskItemVO | ItemFramePayload>();
    for (const item of items ?? []) {
      base.set(item.id, item);
    }
    for (const item of stream.items) {
      const existing = base.get(item.itemId);
      if (existing) {
        // SSE 增量覆盖 status/latencyMs/errorCode 等（/items 可能是旧快照）
        base.set(item.itemId, { ...existing, ...item, id: item.itemId } as GenTaskItemVO);
      } else {
        base.set(item.itemId, item as unknown as GenTaskItemVO);
      }
    }
    return Array.from(base.values());
  }, [items, stream.items]);

  // 终态后 refetch 兜底（SSE 是有损通道，`done` 之后仍可能丢 item，/items 才是权威来源）。
  //
  // ⚠️ **必须用 effect + ref 守卫，不能写在渲染体里**。写在渲染体里的版本是
  // `if (terminal) { refetchItems(); refetchTask(); }`，注释还写着"一次性"——它一次都不是：
  // 只要 `terminal` 为真，**每次重渲染都会重新发两个请求**。打开/关闭重投确认框、
  // 展开任意一行、切一下筛选，都各打两次。
  //
  // 之所以看起来没出问题，是因为 react-query 默认的 `structuralSharing` 在数据深度相等时
  // 保持引用不变、不触发重渲染。**那是运气，不是设计**：数据一旦真的变了（另一个客户端
  // 改了任务、SSE 补了一条 item），引用变化 → 重渲染 → 又发两个请求，形成请求风暴。
  //
  // 守卫的两个方向都要有：
  // - `terminal` 由假变真 → 兜一次底（且只一次）；
  // - `terminal` 回到假（重投成功后任务变回 RUNNING）→ 重置守卫，让**下一次**终态
  //   还能再兜一次底。漏了这行，重投后的那次终态就再也不会补拉。
  const terminal = stream.terminal;
  const refetchedOnTerminalRef = useRef<boolean>(false);
  useEffect(() => {
    if (!terminal) {
      refetchedOnTerminalRef.current = false;
      return;
    }
    if (refetchedOnTerminalRef.current) return;
    refetchedOnTerminalRef.current = true;
    // 组件挂载时 `terminal` 已经是真（直接打开一个已完成任务）也走这里：
    // 那种情况本来就需要兜一次底，不要加"跳过首次"的逻辑。
    void refetchItems();
    void refetchTask();
  }, [terminal, refetchItems, refetchTask]);

  const handleCancel = async (): Promise<void> => {
    try {
      await cancelTask(id!);
      toast('任务已取消', 'success');
      refetchTask();
    } catch {
      // http.ts 已统一 toast
    }
  };

  if (taskLoading) {
    return <EmptyState variant="loading" title="加载中…" />;
  }

  if (taskError || !task) {
    return (
      <EmptyState
        variant="error"
        title="任务不存在或加载失败"
        description={taskError ? '请检查网络或后端服务是否已启动' : '该任务可能已被删除'}
        action={
          // 两个动作都要给：只给「返回列表」的话，一次网络抖动人就得重新找回来路
          <Box className="flex gap-2">
            <Button onClick={() => void refetchTask()}>重新加载</Button>
            <Button onClick={() => navigate('/tasks')}>返回列表</Button>
          </Box>
        }
      />
    );
  }

  const isTerminal = ['SUCCESS', 'PARTIAL', 'FAILED', 'CANCELED'].includes(task.status);

  // ---------- 重投失败项：可用性判定 ----------
  const canRetry = RETRYABLE_STATUS.has(task.status);
  const statusLabel = TASK_STATUS[task.status]?.label ?? task.status;
  /**
   * 禁用原因（可读版）。
   *
   * 只说"当前不可重投"等于没说——用户会去猜是不是权限问题。所以把**当前状态的中文名**
   * 和**允许的状态**都写出来，与后端 `43001` 的 message 同一个口径。
   */
  const retryDisabledReason = `只有「部分成功」或「失败」的任务可以重投子项，当前状态：「${statusLabel}」`;
  const retryErrorText =
    retryMutation.error instanceof ApiError
      ? retryMutation.error.message
      : retryMutation.error instanceof Error
        ? retryMutation.error.message
        : retryMutation.error
          ? '重投失败，请稍后重试'
          : '';

  /** 打开确认弹窗（同时清掉上一次的失败文案，避免旧错误挂着让人误以为是这次的结果）。 */
  const openRetryConfirm = (): void => {
    retryMutation.reset();
    setRetryConfirmOpen(true);
  };

  return (
    <Box className="mx-auto max-w-6xl p-6">
      <PageHeader
        title={`任务 ${task.taskNo}`}
        subtitle={`场景 ${task.scene} · 模型 ${task.model || task.provider}`}
        actions={
          <>
            <Button
              startIcon={<ArrowBackIcon />}
              onClick={() => navigate('/tasks')}
            >
              返回
            </Button>
            {!isTerminal && (
              <Button color="error" variant="outlined" onClick={handleCancel}>
                取消任务
              </Button>
            )}
            {/*
              按钮叫「重投失败项」而不是「重试」：本页已经有「重新加载」（加载失败态）
              这个"重试"，同一个词指两个动作，用户点错一次就多发一次模型调用。
              `disabled` 的按钮不触发鼠标事件，**必须用 span 包一层** Tooltip 才出得来
              （与 `ExecutionDetail.tsx` 的「重跑映射」同一个坑）。
            */}
            <Tooltip
              title={canRetry ? '只重投失败的子项，会重新调用模型并产生费用' : retryDisabledReason}
            >
              <span>
                <Button
                  variant="outlined"
                  disabled={!canRetry || retryMutation.isPending}
                  onClick={openRetryConfirm}
                >
                  {retryMutation.isPending ? '重投中…' : '重投失败项'}
                </Button>
              </span>
            </Tooltip>
          </>
        }
      />

      {/* 顶部汇总：done/total/success/failed/produced（D-51：不含 tokens/cost） */}
      <Paper className="mb-4 p-4">
        <Box className="flex items-center gap-4">
          <StatusChip code={task.status} size="medium" />
          <Typography variant="body2">
            进度 {task.done}/{task.total}
          </Typography>
          <Typography variant="body2" color="success.main">
            成功 {task.success}
          </Typography>
          <Typography variant="body2" color={task.failed > 0 ? 'error' : 'text.secondary'}>
            失败 {task.failed}
          </Typography>
          <Typography variant="body2">
            产出 {task.produced} 条
          </Typography>
        </Box>
        {task.failed > 0 && (
          <Typography variant="body2" color="text.secondary" className="mt-2">
            有 {task.failed} 条子项失败，详见下方明细
            {/* D-42：任务级错误码聚合规则未定，不显示任务级 errorMsg */}
          </Typography>
        )}
      </Paper>

      {/* 进度时间线（SSE 增量） */}
      <Box className="mb-4">
        <ProgressTimeline snapshot={stream.snapshot ?? {
          taskId: task.taskId, status: task.status, progress: task.progress,
          done: task.done, total: task.total, success: task.success,
          failed: task.failed, produced: task.produced,
        }} items={stream.items} />
      </Box>

      {/* item 明细表（先 /items 全量，再叠 SSE 增量） */}
      <Typography variant="h6" className="mb-2">
        子项明细
      </Typography>
      {mergedItems.length === 0 ? (
        <EmptyState variant="empty" title="暂无子项明细" />
      ) : (
        <TableContainer component={Paper}>
          <Table size="small">
            <TableHead>
              <TableRow>
                <TableCell>定位</TableCell>
                <TableCell>状态</TableCell>
                <TableCell>产出</TableCell>
                <TableCell>耗时</TableCell>
                <TableCell>尝试</TableCell>
                <TableCell>错误码</TableCell>
              </TableRow>
            </TableHead>
            <TableBody>
              {mergedItems.map((item) => {
                const it = item as GenTaskItemVO & ItemFramePayload;
                return (
                  <TableRow key={it.id ?? it.itemId}>
                    <TableCell className="font-mono text-xs">
                      {it.unitRef ?? it.testPointId ?? it.id ?? it.itemId}
                    </TableCell>
                    <TableCell>
                      <StatusChip code={it.status} />
                    </TableCell>
                    <TableCell>{it.caseCount ?? 0} 条</TableCell>
                    <TableCell>{it.latencyMs != null ? `${it.latencyMs}ms` : '-'}</TableCell>
                    <TableCell>{it.attempts ?? '-'}</TableCell>
                    <TableCell>
                      {it.errorCode ? (
                        <Chip label={it.errorCode} size="small" color="error" variant="outlined" />
                      ) : (
                        '-'
                      )}
                    </TableCell>
                  </TableRow>
                );
              })}
            </TableBody>
          </Table>
        </TableContainer>
      )}

      {/* 连接状态提示 */}
      {stream.connection === 'lost' && (
        <Box className="mt-4 text-center">
          <Typography variant="body2" color="text.secondary" className="mb-2">
            连接已断开
          </Typography>
          <Button variant="outlined" onClick={stream.reconnect}>
            重新连接
          </Button>
        </Box>
      )}

      {/* ---------- 重投失败项：二次确认 ----------
          重投会重新调用模型、真花钱，所以不做到"点一下就发请求"。
          确认框里同时给出"预计条数"（`task.failed`，number）：不给数字的话，
          用户对"这一下要花多少"完全没有参照。 */}
      <Dialog
        open={retryConfirmOpen}
        onClose={() => {
          if (retryMutation.isPending) return;
          setRetryConfirmOpen(false);
        }}
        fullWidth
        maxWidth="sm"
      >
        <DialogTitle>重投失败子项</DialogTitle>
        <DialogContent dividers>
          <Typography variant="body2">
            将把该任务中<strong>失败</strong>的子项重新置为待执行，并重新调用模型生成用例。
          </Typography>
          <Typography variant="body2" className="mt-2">
            本次预计重投 <strong>{task.failed}</strong> 条子项。
          </Typography>
          <Alert severity="warning" sx={{ mt: 2 }}>
            重投会重新调用模型，<strong>产生额外费用</strong>。已经成功的子项不会被重跑。
          </Alert>
          {/* 后端 message 原文：43001 里带当前状态、40001 说明"没有可重投的子项"。
              不替换成"操作失败"——那句话删掉了用户唯一的排查线索。 */}
          {retryErrorText && (
            <Alert severity="error" sx={{ mt: 2 }}>
              {retryErrorText}
            </Alert>
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setRetryConfirmOpen(false)} disabled={retryMutation.isPending}>
            取消
          </Button>
          <Button
            variant="contained"
            disabled={retryMutation.isPending || !canRetry}
            onClick={() => retryMutation.mutate()}
          >
            {retryMutation.isPending ? '重投中…' : '确认重投'}
          </Button>
        </DialogActions>
      </Dialog>
    </Box>
  );
}
