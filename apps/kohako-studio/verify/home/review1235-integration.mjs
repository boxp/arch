// BFF と runner の実際の適用処理を一時 Vault につなぐ。Hermes は合成応答のみ。
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { createServer } from 'node:http'
import { createHash, randomUUID } from 'node:crypto'
import { spawn } from 'node:child_process'
import * as fs from 'node:fs'
import readline from 'node:readline'
import assert from 'node:assert/strict'
const dist = process.env.BFF_DIST ?? fileURLToPath(new URL('../../bff/dist/', import.meta.url))
const { createApp } = await import(pathToFileURL(join(dist, 'app.js')))
const { createKanbanApply } = await import(pathToFileURL(join(dist, 'kanban.js')))
const root = fs.mkdtempSync(join(tmpdir(), 'review1235-'))
fs.mkdirSync(join(root, 'Projects'))
const bb = spawn('bb', [fileURLToPath(new URL('./review1235-runner.bb', import.meta.url))], {
  stdio: ['pipe', 'pipe', 'inherit'],
  env: {
    ...process.env,
    FIXTURE: root,
    TASK_BOARD_VAULT_WRITER_LOCK_DIR: join(root, 'lock'),
    RUNNER:
      process.env.RUNNER ?? fileURLToPath(new URL('../../../../docker/codex-workspace/task-board/', import.meta.url)),
  },
})
const lines = readline.createInterface({ input: bb.stdout })[Symbol.asyncIterator]()
const hash = (s) => createHash('sha256').update(s).digest('hex')
const notes = {
  note: async (path) => {
    let text = fs.readFileSync(root + '/' + path, 'utf8')
    return { state: 'ok', note: { path, text, version: hash(text) } }
  },
}
let drop = false,
  refuse = true
const received = [],
  keys = [],
  ops = []
const apply = createKanbanApply({
  url: 'https://test',
  token: 'a'.repeat(16),
  fetch: async (_, init) => {
    const x = JSON.parse(init.body)
    ops.push(x.action ?? x.op)
    if (drop && x.action === 'mark') {
      drop = false
      throw Error('lost')
    }
    bb.stdin.write(init.body + '\n')
    const r = JSON.parse((await lines.next()).value)
    return Response.json(r, { status: r.result === 'rejected' ? 400 : 200 })
  },
})
const app = createApp({
  authenticate: async () => 'owner',
  notes,
  kanbanApply: apply,
  pdf: async (path) => ({ state: 'ok', version: hash(fs.readFileSync(root + '/' + path)) }),
  hermes: {
    run: async (id, body, sid, guide, cb, _, accepted, key) => {
      keys.push(key)
      if (refuse) {
        refuse = false
        return { status: 'failed', error: '429' }
      }
      received.push({ body, sid, guide })
      accepted('run123')
      return { status: 'done', text: '分かりました' }
    },
  },
})
const server = createServer(app)
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
const post = async (data) => {
  const res = await fetch('http://127.0.0.1:' + server.address().port + '/kohako/api/v1/board/review', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(data),
  })
  return res.json()
}
try {
  for (const kind of ['md', 'pdf']) {
    const path = 'Projects/資料.' + kind,
      orig = kind === 'md' ? '段落\n' : '%PDF synthetic',
      sha = hash(orig)
    fs.writeFileSync(root + '/' + path, orig)
    const anchor =
      kind === 'md'
        ? { kind, sha, index: 0, quote: '引用' }
        : { kind, sha, index: 1, count: 1, x: 0, y: 0.5, title: '引用' }
    for (const text of ['  原文\n改行  ', '選択外'])
      assert.equal(
        (await apply.apply({ op: 'review-add', op_id: randomUUID(), path, text, anchor })).body.result,
        'applied',
      )
    const selection = {
      path,
      sha,
      mode: kind === 'md' ? 'consult' : 'fix',
      items: [{ id: 1, rev: 1 }],
      ticket: 'BOXP-90001',
      message: '試験',
    }
    const preview = await post({ ...selection, op: 'preview' })
    const { id, digest, text } = preview
    assert.ok(
      text?.includes('  原文\n改行  ') && !text.includes('選択外') && text.includes('引用'),
      JSON.stringify(preview),
    )
    const send = { ...selection, id, digest, op: 'send' }
    const attempt = { path, id, digest }
    if (kind === 'md') {
      assert.deepEqual(await post(send), { error: 'pending' })
      assert.equal(received.length, 0)
      drop = true
      assert.deepEqual(await post({ ...attempt, op: 'retry' }), { error: 'unavailable' })
      assert.equal(keys[0], keys[1])
      assert.deepEqual(await post({ ...attempt, op: 'recover' }), { result: 'applied' })
    } else {
      const results = await Promise.all([post(send), post(send)])
      assert.equal(results.filter((r) => r.result === 'applied').length, 1, JSON.stringify(results))
    }
    const saved = fs.readFileSync(root + '/Reviews/' + path + '.review.md', 'utf8')
    assert.equal(
      JSON.parse(
        saved
          .split('\n')
          .find((l) => l.startsWith('R '))
          .slice(2),
      ).phase,
      'sent',
    )
    assert.equal(received.at(-1).body, text)
    assert.equal(hash(fs.readFileSync(root + '/' + path)), sha)
    assert.equal((await post({ ...attempt, op: 'retry' })).error, 'changed')
  }
  assert.equal(received.length, 2)
  assert.equal(received[0].sid, received[1].sid)
  console.log(
    'OK: MD + PDF, stable key, replay, interrupted mark, concurrent send, same session, exact body, originals unchanged',
    ops,
  )
} finally {
  const stopped = new Promise((resolve) => bb.once('close', resolve))
  bb.stdin.end()
  server.close()
  await stopped
  fs.rmSync(root, { recursive: true })
}
