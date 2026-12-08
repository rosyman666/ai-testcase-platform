import { createTheme } from '@mui/material/styles';
import type { Theme, ThemeOptions } from '@mui/material/styles';

/**
 * 中文字体栈：优先系统字体，避免首屏字体抖动（不引外部 webfont）。
 * 与 tailwind.config.js 的 fontFamily.sans 保持完全一致，否则 MUI 组件与
 * Tailwind 容器的字号/字距会出现细微差异。
 */
export const FONT_FAMILY_SANS = [
  'Inter',
  '-apple-system',
  'BlinkMacSystemFont',
  'PingFang SC',
  'Hiragino Sans GB',
  'Microsoft YaHei',
  'Helvetica Neue',
  'Arial',
  'sans-serif',
].join(',');

/**
 * 状态色板：任务状态、用例状态、执行结果三类状态共用一个映射，
 * 避免各页面自己写颜色导致同状态不同色。
 *
 * 分工：`constants/status.ts` 是文案与状态映射的唯一真源，本文只提供色值；
 * `StatusChip` 经 `constants/status.ts` 间接消费这里的 `STATUS_COLORS`，
 * 不要在页面里直接引用本文的常量。
 */
export const STATUS_COLORS = {
  PENDING: 'default',
  RUNNING: 'info',
  SUCCESS: 'success',
  PARTIAL: 'warning',
  FAILED: 'error',
  CANCELED: 'default',
  DRAFT: 'default',
  ACCEPTED: 'success',
  EDITED: 'info',
  REJECTED: 'error',
  PASSED: 'success',
  SKIPPED: 'default',
} as const;

/** 状态枚举 → MUI Chip color 的键类型。 */
export type StatusKey = keyof typeof STATUS_COLORS;

/** 主题配置：紧凑密度（信息密度优先，测试平台以表格为主）+ 中文友好的字体栈。 */
export const themeOptions: ThemeOptions = {
  palette: {
    mode: 'light',
    primary: { main: '#2563eb', light: '#3b82f6', dark: '#1d4ed8', contrastText: '#ffffff' },
    secondary: { main: '#7c3aed' },
    success: { main: '#16a34a' },
    warning: { main: '#d97706' },
    error: { main: '#dc2626' },
    info: { main: '#0284c7' },
    background: { default: '#f6f8fb', paper: '#ffffff' },
    divider: 'rgba(15, 23, 42, 0.08)',
    text: { primary: '#0f172a', secondary: '#475569' },
  },
  shape: { borderRadius: 8 },
  typography: {
    fontFamily: FONT_FAMILY_SANS,
    fontSize: 14,
    h1: { fontSize: '1.75rem', fontWeight: 700 },
    h2: { fontSize: '1.5rem', fontWeight: 700 },
    h3: { fontSize: '1.25rem', fontWeight: 600 },
    h4: { fontSize: '1.125rem', fontWeight: 600 },
    h5: { fontSize: '1rem', fontWeight: 600 },
    h6: { fontSize: '0.9375rem', fontWeight: 600 },
    button: { textTransform: 'none', fontWeight: 600 },
    subtitle2: { fontWeight: 600 },
  },
  components: {
    MuiCssBaseline: {
      styleOverrides: {
        body: { backgroundColor: '#f6f8fb' },
        // 细滚动条（A 档）：默认 15px 的滚动条在 1280 宽的表格页会吞掉一列的空间，
        // 这里收窄到 6px。风险方向是"可用宽度变大"，但表格仍按 982 预算实测复核。
        '*::-webkit-scrollbar': { width: 6, height: 6 },
        '*::-webkit-scrollbar-thumb': {
          backgroundColor: 'rgba(15, 23, 42, 0.2)',
          borderRadius: 3,
        },
        '*::-webkit-scrollbar-track': { backgroundColor: 'transparent' },
      },
    },
    // 表面层级（A 档）：灰底 #f6f8fb 上叠默认 elevation 阴影会发脏，
    // 统一改成 0 阴影 + 1px divider 边框，靠边框而不是阴影分层。
    MuiPaper: {
      styleOverrides: {
        root: { backgroundImage: 'none', borderRadius: 8, border: '1px solid rgba(15, 23, 42, 0.08)' },
        elevation0: { border: '1px solid rgba(15, 23, 42, 0.08)' },
      },
    },
    MuiCard: {
      styleOverrides: {
        root: { borderRadius: 10 },
      },
    },
    MuiButton: {
      defaultProps: { disableElevation: true },
      styleOverrides: {
        root: {
          textTransform: 'none', borderRadius: 8, fontWeight: 600,
          '&:hover': {
            backgroundColor: 'rgba(15, 23, 42, 0.04)',
          },
        },
        sizeSmall: { paddingTop: 4, paddingBottom: 4 },
        containedPrimary: {
          '&:hover': { backgroundColor: '#1d4ed8' },
        },
        outlined: {
          borderColor: 'rgba(15, 23, 42, 0.08)',
          '&:hover': {
            borderColor: '#2563eb',
            backgroundColor: 'rgba(37, 99, 235, 0.04)',
          },
        },
      },
    },
    MuiTextField: {
      defaultProps: { size: 'small', variant: 'outlined' },
    },
    MuiSelect: {
      defaultProps: { size: 'small' },
    },
    MuiOutlinedInput: {
      styleOverrides: {
        notchedOutline: { borderColor: 'rgba(15, 23, 42, 0.16)' },
        root: {
          // hover/focus 边框色统一；宽度必须保持 1px，变 2px 会让控件高度跳 1px，
          // 进而影响表格筛选行与卡片内的垂直对齐。
          '&:hover .MuiOutlinedInput-notchedOutline': { borderColor: 'rgba(15, 23, 42, 0.23)' },
          '&.Mui-focused .MuiOutlinedInput-notchedOutline': { borderColor: '#2563eb' },
        },
      },
    },
    MuiTableCell: {
      styleOverrides: {
        // padding / fontSize / lineHeight 一个字都不动：ExecutionDetail 的 8 列明细表
        // 在 1280 下按 982 预算排过，改密度会让那张表重新溢出（见 A 档验收）。
        root: { paddingTop: 8, paddingBottom: 8, borderColor: 'rgba(15, 23, 42, 0.06)' },
        head: { fontWeight: 600, backgroundColor: '#f8fafc' },
      },
    },
    MuiTableRow: {
      styleOverrides: {
        root: {
          '&:hover': { backgroundColor: 'rgba(37, 99, 235, 0.04)' },
        },
      },
    },
    MuiChip: {
      styleOverrides: {
        root: { fontWeight: 600, borderRadius: 6 },
        sizeSmall: { height: 22, fontSize: '0.75rem' },
        outlined: { borderWidth: 1, opacity: 0.85 },
      },
    },
    MuiSkeleton: {
      styleOverrides: {
        root: { borderRadius: 6 },
      },
      defaultProps: { animation: 'wave' },
    },
    MuiTooltip: {
      defaultProps: { arrow: true },
      styleOverrides: {
        tooltip: {
          backgroundColor: '#0f172a',
          borderRadius: 6,
          fontSize: '0.75rem',
          padding: '6px 8px',
        },
      },
    },
    MuiDialog: {
      styleOverrides: {
        paper: { borderRadius: 12 },
      },
    },
    MuiDialogTitle: {
      styleOverrides: {
        root: { padding: '16px 20px 8px', fontSize: '1rem', fontWeight: 600 },
      },
    },
    MuiDialogActions: {
      styleOverrides: {
        root: { borderTop: '1px solid rgba(15, 23, 42, 0.08)', padding: '12px 20px' },
      },
    },
    MuiTab: {
      styleOverrides: {
        root: { fontSize: '0.875rem', minHeight: 40 },
      },
    },
    MuiTabs: {
      styleOverrides: {
        indicator: { height: 2, borderRadius: 1 },
      },
    },
  },
};

/** 全局唯一主题实例。 */
const theme: Theme = createTheme(themeOptions);

export default theme;
