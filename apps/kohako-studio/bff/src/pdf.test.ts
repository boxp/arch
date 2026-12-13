import { test } from 'vitest'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { createPdfReader, pdfPathOk } from './pdf.js'

// 期待値は vault の note-preview-spec.md「PDF の閲覧（BOXP-1233）」から。
test('PDF のパスは vault 相対で隠し要素を含まない', () => {
  for (const p of ['Projects/sample/slides.pdf', '資料/例.PDF']) assert.equal(pdfPathOk(p), true)
  for (const p of ['../slides.pdf', '/a.pdf', 'a/.hidden.pdf', 'a//b.pdf', 'a\\b.pdf', 'a.md', 'a.pdf\n'])
    assert.equal(pdfPathOk(p), false)
})
test('合成 PDF のバイト列と sha256 を返し、変更しない', async () => {
  const bytes = Buffer.from('%PDF-1.7\nsynthetic\n')
  let url = ''
  const read = createPdfReader({
    base: 'http://reader:8091',
    fetch: async (input) => {
      url = String(input)
      return new Response(bytes)
    },
  })
  const result = await read('Projects/sample/slides.pdf')
  assert.equal(url, 'http://reader:8091/files?path=Projects%2Fsample%2Fslides.pdf')
  assert.equal(result.state, 'ok')
  if (result.state === 'ok') {
    assert.deepEqual(result.bytes, bytes)
    assert.equal(result.version, createHash('sha256').update(bytes).digest('hex'))
  }
})
test('異常なパスや上限超過は拒否する', async () => {
  let calls = 0
  const read = createPdfReader({
    base: 'http://reader:8091',
    fetch: async () => {
      calls++
      return new Response(new Uint8Array(30 * 1024 * 1024 + 1))
    },
  })
  assert.equal((await read('../secret.pdf')).state, 'invalid')
  assert.equal(calls, 0)
  assert.equal((await read('Projects/sample/slides.pdf')).state, 'too_large')
})
test('読み取り口の 404・413・障害を区別する', async () => {
  for (const [status, state] of [
    [404, 'not_found'],
    [413, 'too_large'],
    [500, 'unavailable'],
  ] as const) {
    const read = createPdfReader({ base: 'http://reader:8091', fetch: async () => new Response(null, { status }) })
    assert.equal((await read('Projects/sample/slides.pdf')).state, state)
  }
})

test('ちょうど 30 MiB は許可し、通信失敗は取得不能', async () => {
  const read = createPdfReader({
    base: 'http://reader:8091',
    fetch: async () => new Response(new Uint8Array(30 * 1024 * 1024)),
  })
  assert.equal((await read('Projects/sample/slides.pdf')).state, 'ok')
  const broken = createPdfReader({
    base: 'http://reader:8091',
    fetch: async () => {
      throw new Error('offline')
    },
  })
  assert.equal((await broken('Projects/sample/slides.pdf')).state, 'unavailable')
})
