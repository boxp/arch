import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

// 期待値は現行仕様 Projects/kohako-home/voice-lab-1322-spec.md「本人限定の試聴ページ」から（BOXP-1322）。
const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')

it('試聴ページは静的ファイルでなく、証明を確かめる BFF だけが返し、nginx の一時ファイルに写しを作らない', () => {
  const block = /location = \/kohako\/voice-lab \{([^}]*)\}/.exec(conf)?.[1] ?? ''
  expect(block).toContain('proxy_pass http://kohako_bff/kohako/api/v1/voice-lab;')
  expect(block).toContain('proxy_buffering off;')
  expect(block).toContain('proxy_request_buffering off;')
  expect(block).toContain('client_max_body_size 64m;')
  expect(block).not.toMatch(/try_files|alias|root /)
})

it('動画の姿の素材（SHA-256 の名前だけ）も BFF だけが返し、nginx の一時ファイルに写しを作らない', () => {
  const [, name, block] = /location ~ "(\^\/kohako\/api\/v1\/avatar\/[^"]+)" \{([^}]*)\}/.exec(conf) ?? []
  const path = new RegExp(name)
  expect(path.test(`/kohako/api/v1/avatar/${'a1'.repeat(32)}`)).toBe(true)
  expect(path.test(`/kohako/api/v1/avatar/${'a1'.repeat(32)}/x`)).toBe(false)
  expect(path.test('/kohako/api/v1/avatar/set.json')).toBe(false)
  expect(block).toContain('proxy_pass http://kohako_bff;')
  expect(block).toContain('proxy_buffering off;')
  expect(block).toContain('proxy_request_buffering off;')
  expect(block).toContain('client_max_body_size 8m;')
  expect(block).not.toMatch(/try_files|alias|root /)
})
