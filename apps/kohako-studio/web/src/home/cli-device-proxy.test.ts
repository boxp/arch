import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

// 期待値は vault Projects/is01/kohako-cui-trusted-device.md「できること・できないこと」から（BOXP-1557）。
// 実際の nginx での動きは /home/boxp/verification-artifacts/BOXP-1557/ の通しの試験で確かめた。
const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')
const block = (path: string) => new RegExp(`location \\^~ ${path} \\{([^}]*)\\}`).exec(conf)?.[1]

it('登録した端末の入口から届くのは、署名を確かめる BFF の口と、声の読みのモデルだけ', () => {
  expect(block('/kohako/cli-device/')?.trim()).toBe('return 404;')
  const api = block('/kohako/cli-device/api/v1/') ?? ''
  // 署名は届いた URL そのものに付くので、書き換えずに渡す。
  expect(api).toContain('proxy_pass http://kohako_bff;')
  expect(api).not.toMatch(/rewrite|try_files|alias|root /)
  // 声のデータは家の口と同じく、nginx に写しを残さない。
  expect(api).toContain('proxy_buffering off;')
  expect(block('/kohako/cli-device/chibi/')?.trim()).toBe('alias /srv/www/kohako/chibi/;')
  expect(conf.match(/cli-device/g)?.length).toBe(3)
})
