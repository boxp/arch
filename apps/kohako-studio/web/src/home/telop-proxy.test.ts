import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

// 期待値は現行仕様 Projects/kohako-home/crystal701-clock-spec.md §7.7.1-2（BOXP-944）から。
// ひとことの入口は BFF が最大 3 分（180 秒）待つ。中継は 240 秒待つ。nginx の応答待ちはその間（200 秒）。
it('Crystal701 のひとこと入口だけ、nginx の応答待ちを 200 秒にする（§7.7.1）', () => {
  const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')
  const line = conf.split('\n').find((l) => l.includes('location = /kohako/api/v1/telop/generate '))
  expect(line).toBeDefined()
  expect(line).toContain('proxy_read_timeout 200s;')
  expect(line).toContain('proxy_pass http://kohako_bff;')
  expect(line).toContain('client_max_body_size 1m;')
  expect(line).toContain('error_page 502 504 = @bff_unavailable;')
  // ほかの API の既定（60 秒）は変えない。
  const api = conf.split('\n').find((l) => l.includes('location /kohako/api/ '))
  expect(api).not.toContain('proxy_read_timeout')
})
