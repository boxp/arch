import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

// 期待値は現行仕様 Projects/kohako-home/note-preview-spec.md「ログに本文もパスも書かない」（BOXP-1017 段 2）から。
// ノートのパスは題名を含むので、前段の nginx もアクセスログにクエリを書かず、upstream エラー（要求行をクエリごと書く）も出さない。
const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')
const lines = conf.split('\n')

it('ノートの口だけ、クエリを除いた形式でアクセスログを書き、エラーログは crit 未満を書かない', () => {
  const line = lines.find((l) => l.includes('location = /kohako/api/v1/notes '))
  expect(line).toBeDefined()
  expect(line).toContain('proxy_pass http://kohako_bff;')
  expect(line).toMatch(/access_log \/dev\/stdout kohako_noquery;/)
  expect(line).toMatch(/error_log \/dev\/stderr crit;/)
  // BFF 停止中の 503 は内部転送先のログ設定で書かれるので、転送先もクエリを除いた形式にする。
  expect(line).toContain('error_page 502 504 = @note_bff_unavailable;')
  const fallback = lines.find((l) => l.includes('location @note_bff_unavailable '))
  expect(fallback).toBeDefined()
  expect(fallback).toMatch(/access_log \/dev\/stdout kohako_noquery;/)
  expect(fallback).toMatch(/error_log \/dev\/stderr crit;/)
  expect(fallback).toContain('return 503 \'{"error":"bff_unavailable"}\';')
  expect(fallback).toContain('add_header Retry-After "5" always;')
})

it('クエリを除いた形式は $request・$args・$request_uri・$query_string・$http_referer を使わない', () => {
  const start = lines.findIndex((l) => l.includes('log_format kohako_noquery'))
  expect(start).toBeGreaterThanOrEqual(0)
  const body: string[] = []
  for (let i = start; i < lines.length; i++) {
    body.push(lines[i])
    if (lines[i].trimEnd().endsWith(';')) break
  }
  const fmt = body.join('\n')
  expect(fmt).toContain('$uri')
  expect(fmt).toContain('$status')
  for (const v of ['$request ', '$request"', '$args', '$request_uri', '$query_string', '$http_referer', '$arg_']) {
    expect(fmt).not.toContain(v)
  }
})

it('ほかの API のログの形は変えない（server 全体の既定は combined と同じ並び）', () => {
  const api = lines.find((l) => l.includes('location /kohako/api/ '))
  expect(api).not.toContain('access_log')
  expect(api).not.toContain('error_log')
  expect(conf).toMatch(/^ {2}access_log \/dev\/stdout kohako_main;$/m)
  expect(conf).toContain(
    `log_format kohako_main '$remote_addr - $remote_user [$time_local] "$kohako_log_request" $status $body_bytes_sent "$kohako_log_referer" "$http_user_agent"';`,
  )
})

it('location を選ぶ前に断られた要求（414・400）でも、ノートの要求は既定のログで要求行のクエリと Referer を伏せる', () => {
  const flag = conf.match(/map \$request \$kohako_log_redact \{([^}]*)\}/)
  expect(flag).not.toBeNull()
  const body = flag?.[1] ?? ''
  expect(body).toMatch(/default 0;/)
  // 仕様の条件を正規表現として取り出し、例に当てる（期待は仕様から）。
  const patterns = [...body.matchAll(/"~\*([^"]+)" 1;/g)].map((m) => new RegExp(m[1], 'i'))
  const redacted = (req: string) => patterns.some((p) => p.test(req))
  expect(redacted('GET /kohako/api/v1/notes?path=Projects%2Fa.md HTTP/1.1')).toBe(true)
  expect(redacted('GET /kohako/api/v1/NOTES?path=x HTTP/1.1')).toBe(true)
  expect(redacted('GET /kohako/api/v1/notes/?path=x HTTP/1.1')).toBe(true)
  // 414 では要求行が途中で切れる
  expect(redacted('GET /kohako/api/v1/notes?path=%E3%81%82%E3%81')).toBe(true)
  expect(redacted('GET /kohako/api/v1/other?a=1&path=x HTTP/1.1')).toBe(true)
  expect(redacted('GET /kohako/api/v1/board?x=1 HTTP/1.1')).toBe(false)
  expect(redacted('GET /kohako/home.html HTTP/1.1')).toBe(false)
  expect(redacted('GET /kohako/api/v1/board?q=notes HTTP/1.1')).toBe(false)
  const req = conf.match(/map \$kohako_log_redact \$kohako_log_request \{([^}]*)\}/)?.[1] ?? ''
  expect(req).toContain('1 "$request_method $uri $server_protocol";')
  expect(req).toContain('default $request;')
  const ref = conf.match(/map \$kohako_log_redact \$kohako_log_referer \{([^}]*)\}/)?.[1] ?? ''
  expect(ref).toContain('1 "-";')
  expect(ref).toContain('default $http_referer;')
})

it('仕様内のパス（全角 1500 文字 ≒ 13.5 KB）が 414 にならないよう要求行の上限を 16 KB にする', () => {
  expect(conf).toMatch(/^ {2}large_client_header_buffers 4 16k;$/m)
  const encoded = encodeURIComponent('あ'.repeat(1500))
  expect(`GET /kohako/api/v1/notes?path=${encoded} HTTP/1.1`.length).toBeLessThan(16 * 1024)
})

it('綴りの違うノートの要求（notes/・大文字）も汎用の API 口に入れず、ノートの口と同じログ設定で BFF へ渡す', () => {
  const line = lines.find((l) => l.includes('location ~* ^/kohako/api/v1/notes '))
  expect(line).toBeDefined()
  expect(line).toContain('proxy_pass http://kohako_bff;')
  expect(line).toMatch(/access_log \/dev\/stdout kohako_noquery;/)
  expect(line).toMatch(/error_log \/dev\/stderr crit;/)
  expect(line).toContain('error_page 502 504 = @note_bff_unavailable;')
  // 正規表現の location は汎用の /kohako/api/ より前に書いて、その口より優先されることを読み手にも示す。
  expect(lines.indexOf(line as string)).toBeLessThan(lines.findIndex((l) => l.includes('location /kohako/api/ ')))
})
