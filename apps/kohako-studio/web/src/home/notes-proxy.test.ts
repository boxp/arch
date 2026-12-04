import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

// 期待値は現行仕様 Projects/kohako-home/note-preview-spec.md「ログに本文もパスも書かない」（BOXP-1017 段 2）から。
// ノートのパスは題名を含む。nginx はどのログ（アクセスログ・location 選択前の 414/400・upstream エラー・一時ファイルの crit）でも
// 要求行を書くので、パスは URL に載せず POST の本文で渡す（BFF は URL にクエリが付いた notes 要求を断る。bff/src/app.test.ts）。
// そのため nginx はノートのために特別な設定を持たず、汎用の /kohako/api/ 口で BFF へ渡す。
const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')

it('ノートは汎用の /kohako/api/ 口を通り、nginx にノート専用の location やログの伏字を持たない', () => {
  expect(conf).not.toMatch(/notes/i)
  expect(conf).toMatch(/location \/kohako\/api\/ \{[^}]*proxy_pass http:\/\/kohako_bff;/)
})
