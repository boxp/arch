// 期待値は vault Projects/is01/kohako-cui-spec.md「IS01 向けの合成 kohako-voice」から。
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { test } from 'node:test'
import { startNative } from '../../../docker/codex-workspace/kohako-cui/src/engine.mjs'

const file = fileURLToPath(new URL('fake-voice.mjs', import.meta.url))
const models = [Buffer.alloc(300_000, 1), Buffer.alloc(5, 2), Buffer.from('辞書')]
const names = (text) => (text.includes('Hermes') ? [['Hermes', 'ヘルメス'], ['一箱', 'ヒトハコ']] : [])
// 合成のプロセスには環境を渡さない（PATH も無い）ので、node を直接起動する。
const open = (args = []) => startNative(models, { file: process.execPath, args: [file, ...args], names })

test('重みを渡して読み込み、文と名前の読みを渡し、24000Hz の音を受け取る', async () => {
  const e = await open()
  assert.deepEqual(await e.speak('Hermesです。'), { pcm: Buffer.from('Hermes\tヘルメス\n一箱\tヒトハコ\0Hermesです。'), rate: 24000 })
  assert.deepEqual(await e.speak('はい。'), { pcm: Buffer.from('\0はい。'), rate: 24000 })
  e.close()
  await e.closed
})

test('続けて頼んでも、頼んだ順に返る', async () => {
  const e = await open()
  const got = await Promise.all(['一。', '二。', '三。'].map((t) => e.speak(t)))
  assert.deepEqual(got.map((r) => r.pcm.toString()), ['\0一。', '\0二。', '\0三。'])
  e.close()
})

test('1 つの文に失敗しても、次の文は読める', async () => {
  const e = await open()
  await assert.rejects(e.speak('だめ。'), { code: 'engine' })
  assert.equal((await e.speak('次。')).pcm.toString(), '\0次。')
  e.close()
})

test('途中で消えたら失敗として知らせ、待たせない', async () => {
  const e = await open()
  await assert.rejects(e.speak('落ちて'), { code: 'engine' })
  await e.closed
  await assert.rejects(e.speak('次。'), { code: 'engine' })
})

test('読み込めない・起動できない時は、始められないと知らせる', async () => {
  await assert.rejects(open(['--broken']), { code: 'engine' })
  await assert.rejects(startNative(models, { file: file + '.none', names }), { code: 'engine' })
})
