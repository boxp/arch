import { defineConfig } from 'vite'
import { resolve } from 'node:path'
export default defineConfig({
  base: '/kohako/',
  // BOXP-1320: chibi-tts の Worker は chibi-runtime を動的に読み込む（分割あり）ため ES 形式で出す。
  worker: { format: 'es' },
  build: {
    rollupOptions: {
      input: {
        index: resolve('index.html'),
        home: resolve('home.html'),
        studio: resolve('studio.html'),
        live2d: resolve('live2d.html'),
        candidates: resolve('candidates.html'),
        deviceTrial: resolve('device-trial.html'),
      },
    },
  },
})
