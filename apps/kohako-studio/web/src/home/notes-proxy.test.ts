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

it('ほかの API のログの形は変えない', () => {
  const api = lines.find((l) => l.includes('location /kohako/api/ '))
  expect(api).not.toContain('access_log')
  expect(api).not.toContain('error_log')
  expect(conf).toContain('  access_log /dev/stdout;')
})
