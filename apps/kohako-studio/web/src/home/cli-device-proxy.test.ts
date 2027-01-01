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
  // 隣には、CLI が使わない認識と合成のモデルもある。
  expect(block('/kohako/cli-device/chibi/chibi-yomi/')?.trim()).toBe('alias /srv/www/kohako/chibi/chibi-yomi/;')
  expect(conf.match(/kohako\/cli-device\//g)?.length).toBe(3)
})

it('決まり 22: 端末の番号や発言の番号が場所に入る口は、nginx の通信記録を取らない（BFF が番号を伏せて書く）', () => {
  // 記録するかは要求の場所だけで決める。location の access_log off は、BFF が応答せず @bff_unavailable へ移った時に効かない。
  const [, off] = /map \$uri \$kohako_logged \{\s*default 1;\s*~(\S+) 0;\s*\}/.exec(conf) ?? []
  expect(conf).toContain('access_log /dev/stdout combined if=$kohako_logged;')
  const logged = (uri: string) => !new RegExp(off).test(uri)
  const id = '0123456789abcdef'
  for (const uri of [
    `/kohako/cli-device/api/v1/cli-devices/${id}/revoke`,
    '/kohako/cli-device/api/v1/requests/dev-00000001/cancel',
    `/kohako/api/v1/cli-devices/${id}/revoke`,
  ])
    expect(logged(uri), uri).toBe(false)
  // ほかの口の記録は変えない。
  for (const uri of ['/kohako/home.html', '/kohako/api/v1/messages', '/kohako/cli-device/chibi/chibi-yomi/words.tsv'])
    expect(logged(uri), uri).toBe(true)
})
