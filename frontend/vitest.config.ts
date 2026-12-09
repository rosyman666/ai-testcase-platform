import { fileURLToPath, URL } from 'node:url';
import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

/**
 * Vitest 配置。**本批提前落地**（原属 T13）：没有它 `npm test` 是 `--passWithNoTests`，
 * 0 个测试也算绿——与 D-46"探针永远判不出失败"同类问题。
 */
export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    include: ['src/**/*.{test,spec}.{ts,tsx}'],
    // 单进程跑全部测试文件。**这不是为了省事，是唯一能让"跑全了"成立的做法。**
    //
    // 默认并行池下，启动瞬间 N 个 fork 同时请求同一批公共依赖（react / MUI /
    // testing-library）。worker 读不到主进程的 module graph，所以转换产物要由主进程写到
    // os.tmpdir()/<E-随机>/<transformMode>/<sha1(id)> 再把路径回传（`cacheFs` 硬编码 true，
    // 没有配置项能关）。而写之前有一句 `await mkdir(dir)`，把"同一路径是否已在写"的去重判断
    // 与真正的 writeFile 拆成了两步——于是同一路径被并发写，Windows 上偶发
    // `EPERM: operation not permitted, open '...\web\<sha1>'`。
    //
    // 后果不是"红一下"那么轻：撞掉的文件在**模块加载阶段**就失败，它的用例一条都没跑，
    // 报数从 20 files / 169 tests 变成 18~19 files / 147~162 tests。CHANGELOG 的 Fixed 段
    // 记过更糟的形态——那次连 Unhandled Error 都没有，显示全绿而实际少跑了一批。
    // 当时只在命令行临时加了 singleFork、没落进本文件，于是复发过一次。
    //
    // 代价是零：并行 collect 33.6s、单进程 2.96s，实测两边墙钟都是 11s 上下。并行池的
    // collect 阶段被 rpc.fetch 串行化拖垮，本来就没换来吞吐。
    pool: 'forks',
    poolOptions: {
      forks: { singleFork: true },
    },
  },
});

