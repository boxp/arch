// BOXP-1198: 家の BFF が持つ「最後に分かっている位置」と共有の状態。期待値は Obsidian の
// Projects/kohako-home/location-spec.md（決まり B・C・D・F、例）と、Lean のモデル
// contract/location-model/（cases.txt）から取る。実装を読んで写さない。位置はすべて架空。
import { mkdtemp, readFile, readdir, stat, writeFile } from 'node:fs/promises'
import { readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { expect, it } from 'vitest'
import { createLocationStore, fileText, locationGuide, redactCoordinates, type PushBody } from './location-share.js'

// now = 2026-12-12 13:06 JST
const NOW = Date.parse('2026-12-12T04:06:00Z')
const FIX = { lat: 35.681236, lon: 139.767125, accuracy: 25, capturedAt: Date.parse('2026-12-12T04:02:10Z') }

function memory(initial?: string) {
  const m = { text: initial as string | undefined, writes: 0, fail: false }
  return {
    m,
    file: {
      load: async () => m.text,
      save: async (text: string) => {
        if (m.fail) throw Error('disk')
        m.text = text
        m.writes++
      },
      remove: async () => {
        m.text = undefined
      },
    },
  }
}
function setup(initial?: string) {
  const clock = { now: NOW },
    mem = memory(initial),
    pushed: PushBody[] = []
  let n = 0
  const make = (slot: 'owner' | 'verifier' = 'owner') =>
    createLocationStore({
      slot,
      file: mem.file,
      now: () => clock.now,
      token: () => `tok-${String(++n).padStart(4, '0')}-aaaaaaaaaaaaaaaa`,
      push: async (body) => {
        pushed.push(JSON.parse(JSON.stringify(body)))
        return 'ok'
      },
    })
  return { clock, mem, pushed, make }
}

it('例 1: ON の合い札で送った位置は丸めずに 1 件だけ保存され、plugin へ同じ値が渡る', async () => {
  const s = setup(),
    st = await s.make()
  const on = await st.sharing(true)
  expect(on.status).toBe(200)
  const token = on.body.token as string
  expect(await st.update({ token, fix: FIX })).toEqual({ status: 200, body: { state: 'on', applied: true } })
  const saved = JSON.parse(s.mem.m.text as string)
  expect(saved.fix).toEqual(FIX)
  expect(saved.state).toBe('on')
  await st.sync()
  expect(s.pushed.at(-1)).toMatchObject({ slot: 'owner', state: 'on', fix: FIX, failure: null })
})

it('画面へ返す状態に座標は含まない（決まり 10）', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  const v = st.view()
  expect(v).toEqual({ state: 'on', capturedAt: FIX.capturedAt, accuracy: 25, failure: null })
  expect(JSON.stringify(v)).not.toContain('35.68')
})

it('例 6・7: より新しい取得時刻だけ上書き、古いものは無視（ファイルは常に 1 件）', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  const later = { ...FIX, lat: 35.69, capturedAt: FIX.capturedAt + 180_000 }
  expect((await st.update({ token, fix: later })).body).toEqual({ state: 'on', applied: true })
  expect((await st.update({ token, fix: { ...FIX, lat: 1 } })).body).toEqual({ state: 'on', applied: false })
  const saved = JSON.parse(s.mem.m.text as string)
  expect(saved.fix).toEqual(later)
  expect(s.mem.m.text).not.toContain('35.681236')
})

it('例 8: 取得失敗は値を消さず理由を持つ。新しい位置で失敗の印は消える', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  expect(await st.update({ token, failure: { reason: 'denied', at: FIX.capturedAt + 60_000 } })).toEqual({
    status: 200,
    body: { state: 'on', applied: true },
  })
  expect(st.view()).toEqual({
    state: 'on',
    capturedAt: FIX.capturedAt,
    accuracy: 25,
    failure: { reason: 'denied', at: FIX.capturedAt + 60_000 },
  })
  await st.update({ token, fix: { ...FIX, capturedAt: FIX.capturedAt + 120_000 } })
  expect(st.view().failure).toBeNull()
})

it('例 9・10: OFF で値が消え plugin へ off。OFF 後・ON し直した後の古い合い札は 409', async () => {
  const s = setup(),
    st = await s.make()
  const t1 = (await st.sharing(true)).body.token as string
  await st.update({ token: t1, fix: FIX })
  expect(await st.sharing(false)).toEqual({ status: 200, body: { state: 'off' } })
  expect(s.mem.m.text).not.toContain('35.68')
  await st.sync()
  expect(s.pushed.at(-1)).toMatchObject({ state: 'off', fix: null, failure: null })
  expect(await st.update({ token: t1, fix: { ...FIX, capturedAt: FIX.capturedAt + 1 } })).toEqual({
    status: 409,
    body: { error: 'sharing_off' },
  })
  const t2 = (await st.sharing(true)).body.token as string
  expect(t2).not.toBe(t1)
  expect((await st.update({ token: t1, fix: FIX })).status).toBe(409)
  expect(st.view().capturedAt).toBeNull()
})

it('明示 ON が ON の間は今の合い札を返す（別の端末の参加）', async () => {
  const s = setup(),
    st = await s.make()
  const t1 = (await st.sharing(true)).body.token
  expect((await st.sharing(true)).body).toEqual({ state: 'on', token: t1 })
})

it('例 16・18: 移行は unset から 1 回だけ ON、明示 OFF の後は 409 で OFF のまま', async () => {
  const s = setup(),
    st = await s.make()
  const m1 = await st.migrate()
  expect(m1.status).toBe(200)
  expect(m1.body).toMatchObject({ state: 'on', notice: true })
  // 同じ引き継ぎに後から加わる端末は同じ合い札（状態は変えない）
  expect((await st.migrate()).body).toEqual({ state: 'on', token: m1.body.token, notice: true })
  await st.sharing(false)
  expect(await st.migrate()).toEqual({ status: 409, body: { error: 'sharing_off' } })
  expect(st.view().state).toBe('off')
  // 明示 ON → 明示 OFF → ON の後でも、everOff の後の移行は断る
  await st.sharing(true)
  expect((await st.migrate()).status).toBe(409)
})

it('例 20: 壊れたファイルは消して OFF・everOff で起動し、移行で戻らない', async () => {
  const s = setup('{"v":1,"state":"on","fix":{"lat":35.681236'),
    st = await s.make()
  expect(st.view()).toEqual({ state: 'off', capturedAt: null, accuracy: null, failure: null })
  expect(s.mem.m.text ?? '').not.toContain('35.68')
  expect((await st.migrate()).status).toBe(409)
  for (const bad of [
    '[]',
    '{"v":2}',
    '{"v":1,"state":"on","everOff":false,"token":null,"rev":1,"fix":null,"failure":null}',
  ]) {
    const t = setup(bad)
    expect((await t.make()).view().state).toBe('off')
  }
})

it('再起動しても値と状態はファイルから戻る（例 5 の BFF 側）', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  const again = await s.make()
  expect(again.view()).toEqual(st.view())
  expect((await again.update({ token, fix: { ...FIX, capturedAt: FIX.capturedAt + 1000 } })).body.applied).toBe(true)
})

it('形の違う更新は 400（範囲外・非数・2 分超未来・余計な欄）', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  const bad: unknown[] = [
    null,
    'x',
    { token },
    { token, fix: FIX, failure: { reason: 'denied', at: NOW } },
    { token, fix: { ...FIX, lat: 90.1 } },
    { token, fix: { ...FIX, lon: -180.5 } },
    { token, fix: { ...FIX, accuracy: -1 } },
    { token, fix: { ...FIX, lat: Number.NaN } },
    { token, fix: { ...FIX, capturedAt: NOW + 120_001 } },
    { token, fix: { ...FIX, extra: 1 } },
    { token, failure: { reason: 'nope', at: NOW } },
    { token, failure: { reason: 'denied', at: NOW + 200_000 } },
    { token: 3, fix: FIX },
    { token, fix: FIX, extra: true },
  ]
  for (const x of bad) expect((await st.update(x)).status, JSON.stringify(x)).toBe(400)
  expect((await st.update({ token, fix: { ...FIX, capturedAt: NOW + 120_000 } })).status).toBe(200)
})

it('書き込みに失敗したら 503 で状態は変わらない', async () => {
  const s = setup(),
    st = await s.make()
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  s.mem.m.fail = true
  expect(await st.sharing(false)).toEqual({ status: 503, body: { error: 'persist_failed' } })
  expect(st.view().state).toBe('on')
  expect(await st.update({ token, fix: { ...FIX, capturedAt: FIX.capturedAt + 1 } })).toEqual({
    status: 503,
    body: { error: 'persist_failed' },
  })
  expect(st.view().capturedAt).toBe(FIX.capturedAt)
})

it('版（rev）は状態が変わるたびに増え、BFF の時計より小さくならない（決まり 13）', async () => {
  const s = setup(),
    st = await s.make()
  const revs: number[] = []
  const token = (await st.sharing(true)).body.token as string
  revs.push(st.snapshot().rev)
  await st.update({ token, fix: FIX })
  revs.push(st.snapshot().rev)
  s.clock.now -= 60_000 // 時計が戻っても版は戻らない
  await st.sharing(false)
  revs.push(st.snapshot().rev)
  expect(revs[0]).toBeGreaterThanOrEqual(NOW)
  expect(revs[1]).toBeGreaterThan(revs[0])
  expect(revs[2]).toBeGreaterThan(revs[1])
  // 無視された更新では版は変わらない
  const before = st.snapshot().rev
  expect((await st.update({ token, fix: FIX })).status).toBe(409)
  expect(st.snapshot().rev).toBe(before)
})

it('plugin への送信は 1 本ずつで、送る時の状態を読む（決まり 12）', async () => {
  let release: () => void = () => undefined
  const order: string[] = []
  const mem = memory()
  let n = 0
  const st = await createLocationStore({
    slot: 'owner',
    file: mem.file,
    now: () => NOW,
    token: () => `tok-${++n}-bbbbbbbbbbbbbbbbbbbb`,
    push: async (body) => {
      order.push(`start ${body.state}`)
      if (order.length === 1) await new Promise<void>((r) => (release = r))
      order.push(`end ${body.state}`)
      return 'ok'
    },
  })
  const first = st.sync()
  await new Promise((r) => setTimeout(r, 0))
  await st.sharing(true)
  await st.sharing(false)
  const second = st.sync()
  release()
  await Promise.all([first, second])
  // 2 本目は 1 本目の後で、その時の状態（off）を送る
  expect(order.slice(0, 3)).toEqual(['start unset', 'end unset', 'start off'])
  expect(order.at(-1)).toBe('end off')
})

it('送信の失敗は投げず、log に座標を書かない（決まり 15・22）', async () => {
  const mem = memory()
  const logs: string[] = []
  const orig = console.log
  console.log = (...a: unknown[]) => logs.push(a.join(' '))
  try {
    const st = await createLocationStore({
      slot: 'owner',
      file: mem.file,
      now: () => NOW,
      push: async () => {
        throw Error('down')
      },
    })
    const token = (await st.sharing(true)).body.token as string
    await st.update({ token, fix: FIX })
    await st.sync()
  } finally {
    console.log = orig
  }
  expect(logs.some((l) => l.includes('kohako_location_sync slot=owner status=error'))).toBe(true)
  expect(logs.join('\n')).not.toMatch(/35\.68|139\.76/)
})

it('実ファイル: 権限 0600 で location/owner.json に置き、一時ファイルを残さない', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-loc-'))
  const st = await createLocationStore({
    slot: 'owner',
    file: fileText(join(dir, 'location', 'owner.json')),
    now: () => NOW,
  })
  const token = (await st.sharing(true)).body.token as string
  await st.update({ token, fix: FIX })
  const path = join(dir, 'location', 'owner.json')
  expect(((await stat(path)).mode & 0o777).toString(8)).toBe('600')
  expect(await readdir(join(dir, 'location'))).toEqual(['owner.json'])
  expect(JSON.parse(await readFile(path, 'utf8')).fix).toEqual(FIX)
  // 壊れたファイルは消える（退避して残さない）
  await writeFile(path, '{broken 35.681236')
  const again = await createLocationStore({ slot: 'owner', file: fileText(path), now: () => NOW })
  expect(again.view().state).toBe('off')
  const names = await readdir(join(dir, 'location'))
  for (const name of names) expect(await readFile(join(dir, 'location', name), 'utf8')).not.toContain('35.68')
})

it('例 14: Even へ返す文の座標の数値を伏せる（差 0.001 未満・小数 3 桁以上）', () => {
  expect(redactCoordinates('いまは 35.681236, 139.767125 付近です', FIX)).toBe('いまは ［位置］, ［位置］ 付近です')
  expect(redactCoordinates('35.6815 と 139.7679', FIX)).toBe('［位置］ と ［位置］')
  expect(redactCoordinates('35.69 と 35.6830 と 139.77 と 2.5km', FIX)).toBe('35.69 と 35.6830 と 139.77 と 2.5km')
  expect(redactCoordinates('35.681236', null)).toBe('35.681236')
})

it('固定の指示文は座標・時刻を含まず、道具と古い位置の扱いを伝える（決まり 18）', () => {
  expect(locationGuide).toContain('kohako_location')
  expect(locationGuide).toContain('最後に分かっている位置')
  expect(locationGuide).toContain('【家の画面からの現在地メモ】')
  expect(locationGuide).not.toMatch(/\d{2}\.\d{3}/)
})

/**
 * モデルとの照合: Lean のモデルが出した操作の並び（cases.txt）を実装に流し、各操作の結果と、
 * 並びの後の共有・everOff・合い札の番号・取得時刻を照合する。
 */
it('モデルの並び（contract/location-model/cases.txt）と結果・状態が一致する', async () => {
  const lines = readFileSync(new URL('../contract/location-model/cases.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(lines).toHaveLength(16104)
  const BASE = NOW - 60_000
  for (const line of lines) {
    const [seq, results, st, everOff, token, fix] = line.split(' ')
    const s = setup()
    let store = await s.make()
    const issued: string[] = []
    const index = (t: unknown) => {
      if (typeof t !== 'string') return 0
      if (!issued.includes(t)) issued.push(t)
      return issued.indexOf(t) + 1
    }
    const tokenOf = (k: number) => issued[k - 1] ?? `never-issued-${k}-cccccccccccccccc`
    const got: string[] = []
    for (const ev of seq.split('.')) {
      let r: { status: number; body: Record<string, unknown> } | undefined
      if (ev === 'N') r = await store.sharing(true)
      else if (ev === 'F') r = await store.sharing(false)
      else if (ev === 'M') r = await store.migrate()
      else if (ev.startsWith('U'))
        r = await store.update({
          token: tokenOf(Number(ev[1])),
          fix: { ...FIX, capturedAt: BASE + Number(ev[2]) * 1000 },
        })
      else if (ev.startsWith('E'))
        r = await store.update({ token: tokenOf(Number(ev[1])), failure: { reason: 'timeout', at: BASE } })
      else if (ev === 'R') store = await s.make()
      else if (ev === 'C') {
        s.mem.m.text = '{"v":1,"state":"on"'
        store = await s.make()
      }
      if (!r) got.push('ok')
      else if (r.status === 409) got.push('sharing_off')
      else if (r.body.token !== undefined) got.push(`tok${index(r.body.token)}`)
      else if (r.body.state === 'off') got.push('off')
      else if (ev.startsWith('E')) got.push(r.body.applied ? 'failed' : 'unexpected')
      else got.push(r.body.applied ? 'applied' : 'ignored')
    }
    const snap = store.snapshot()
    const saved = s.mem.m.text ? JSON.parse(s.mem.m.text) : undefined
    const view = store.view()
    const actual = [
      got.join('.'),
      view.state,
      saved?.everOff ? '1' : '0',
      String(snap.state === 'on' ? index(saved?.token) : 0),
      snap.fix ? String((snap.fix.capturedAt - BASE) / 1000) : '-',
    ].join(' ')
    expect(`${seq} ${actual}`).toBe(`${seq} ${results} ${st} ${everOff} ${token} ${fix}`)
  }
}, 120_000)
