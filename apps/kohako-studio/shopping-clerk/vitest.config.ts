import { defineConfig } from 'vitest/config'

// Firefox を起動する試験は 1 つずつ（同じ専用プロファイルと模擬店のポートを取り合わないように）。
export default defineConfig({
  test: { include: ['src/**/*.test.ts'], fileParallelism: false, testTimeout: 120_000, hookTimeout: 120_000 },
})
