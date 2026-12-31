// BOXP-1557: kohako CLI の「登録した端末」の登録簿。期待値は vault の Projects/is01/kohako-cui-trusted-device.md の
// 決まりと例、並びの性質は tests/codex-workspace/tla-kohako-cui-model/KohakoCliDevice.tla から取る（実装を読んで写さない）。
import { generateKeyPairSync, type KeyObject, randomBytes, sign } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { createCliDevices } from './cli-devices.js'
import { signedText } from './phone-relay.js'

const DAY = 86_400_000
const T0 = Date.parse('2027-01-10T00:00:00Z')

function pair(curve = 'prime256v1') {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: curve })
  return { privateKey, publicKey: publicKey.export({ format: 'der', type: 'spki' }).toString('base64url') }
}

/** 保存先。fail の間は書けない。gate を置くと、書き終わりを待たせられる。 */
function disk() {
  const d = {
    value: undefined as unknown,
    fail: false,
    gate: undefined as Promise<void> | undefined,
    load: async () => (d.value === undefined ? undefined : JSON.parse(JSON.stringify(d.value))),
    save: async (v: unknown) => {
      const copy = JSON.parse(JSON.stringify(v))
      await d.gate
      if (d.fail) throw Error('disk')
      d.value = copy
    },
  }
  return d
}

async function setup(store = disk(), clock = { t: T0 }) {
  const devices = await createCliDevices({ store, now: () => clock.t })
  const add = async (name: string, key = pair()) => {
    const r = await devices.register({ name, publicKey: key.publicKey })
    if (r.status !== 200 && r.status !== 201) throw Error(`register ${r.status}`)
    return { ...r.device, ...key }
  }
  type Signed = {
    time?: number
    nonce?: string
    method?: string
    path?: string
    body?: string
    key?: KeyObject
    sent?: Partial<{ method: string; path: string; body: string; time: string; nonce: string }>
  }
  /** 正しく署名した要求。sent で、署名した後に書き換えた値を渡せる。 */
  const signed = (d: { id: string; privateKey: KeyObject }, o: Signed = {}) => {
    const method = o.method ?? 'GET',
      path = o.path ?? '/kohako/cli-device/api/v1/conversation/transcript?rev=1',
      body = o.body ?? '',
      time = String(o.time ?? clock.t),
      nonce = o.nonce ?? `${devices.epoch}.${randomBytes(16).toString('base64url')}`
    const signature = sign('sha256', Buffer.from(signedText(method, path, time, nonce, body)), o.key ?? d.privateKey)
    return {
      id: d.id,
      method,
      path,
      body: Buffer.from(body),
      time,
      nonce,
      signature: signature.toString('base64url'),
      ...o.sent,
      ...(o.sent?.body === undefined ? {} : { body: Buffer.from(o.sent.body) }),
    }
  }
  const use = (d: { id: string; privateKey: KeyObject }, o?: Signed) => {
    const r = devices.check(signed(d, o))
    return r.ok ? 'ok' : r.error
  }
  return { devices, store, clock, add, signed, use, restart: () => setup(store, clock) }
}

describe('登録', () => {
  it('登録した端末の署名は通り、保存するのは公開鍵だけ', async () => {
    const s = await setup()
    const is01 = await s.add('IS01')
    expect(s.use(is01)).toBe('ok')
    expect(is01.expiresAt).toBe(T0 + 90 * DAY)
    const saved = JSON.stringify(s.store.value)
    expect(saved).toContain(is01.publicKey)
    expect(saved).not.toContain('PRIVATE')
    expect(s.devices.list()).toEqual([
      { id: is01.id, name: 'IS01', createdAt: T0, usedAt: T0, expiresAt: T0 + 90 * DAY },
    ])
  })
  it('同じ鍵でもう一度登録すると、台数も番号も変わらず期限が延びる', async () => {
    const s = await setup()
    const key = pair()
    const first = await s.add('IS01', key)
    s.clock.t += 20 * DAY
    expect(s.use(first)).toBe('ok')
    const again = await s.devices.register({ name: 'IS01 居間', publicKey: key.publicKey })
    expect(again).toMatchObject({ status: 200, device: { id: first.id, name: 'IS01 居間' } })
    for (let i = 0; i < 4; i++) {
      s.clock.t += 20 * DAY
      expect(s.use(first)).toBe('ok')
    }
    // 最初の登録からは 100 日、延ばしてからは 80 日。
    expect(s.devices.list()).toHaveLength(1)
  })
  it('5 台まで。期限切れは数えない', async () => {
    const s = await setup()
    for (let i = 1; i <= 5; i++) await s.add(`PC${i}`)
    expect(await s.devices.register({ name: '6 台目', publicKey: pair().publicKey })).toEqual({
      status: 409,
      error: 'too_many',
    })
    s.clock.t += 31 * DAY
    expect((await s.devices.register({ name: '6 台目', publicKey: pair().publicKey })).status).toBe(201)
    expect(s.devices.list().map((d) => d.name)).toEqual(['6 台目'])
  })
  it('同じ名前の端末があれば後ろに番号を付け、一覧で取り違えないようにする。失効した名前は空く', async () => {
    const s = await setup()
    const names = () => s.devices.list().map((d) => d.name)
    const key = pair()
    const first = await s.add('IS01'),
      second = await s.add('IS01', key)
    await s.add('IS01')
    expect(names()).toEqual(['IS01', 'IS01 (2)', 'IS01 (3)'])
    expect(second.name).toBe('IS01 (2)')
    // 期限を延ばす・同じ鍵で頼み直す時は、自分の名前とは重ならない。ほかの端末の名前にはならない。
    for (const name of ['IS01 (2)', 'IS01']) {
      const r = await s.devices.register({ name, publicKey: key.publicKey, renew: second.id })
      expect(r).toMatchObject({ status: 200, device: { id: second.id, name: 'IS01 (2)' } })
    }
    await s.devices.revoke(first.id)
    expect((await s.add('IS01')).name).toBe('IS01')
    expect(new Set(names()).size).toBe(3)
  })
  it('決まり 20: 久しぶりに使った記録は、その後に通信が無いまま家が落ちても残る', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    s.clock.t += 29 * DAY
    const again = await s.restart()
    expect(again.use(d)).toBe('ok')
    await vi.waitFor(() => expect(JSON.stringify(s.store.value)).toContain(`"usedAt":${s.clock.t}`))
    s.clock.t += 2 * DAY
    expect((await s.restart()).use(d)).toBe('ok')
  })
  it('番号を付けても、名前は 32 文字に収まる', async () => {
    const s = await setup()
    const long = '家'.repeat(32)
    await s.add(long)
    expect((await s.add(long)).name).toBe(`${'家'.repeat(28)} (2)`)
    expect((await s.restart()).devices.list().map((d) => d.name)).toEqual([long, `${'家'.repeat(28)} (2)`])
  })
  it.each([
    ['名前が空', { name: '  ' }],
    ['名前が 33 文字', { name: 'あ'.repeat(33) }],
    ['名前に改行', { name: 'IS\n01' }],
    ['名前に表示を乱す文字', { name: 'IS\u202e01' }],
    ['名前が無い', { name: undefined }],
    ['鍵が P-256 でない', { publicKey: pair('secp384r1').publicKey }],
    ['鍵が壊れている', { publicKey: 'A'.repeat(80) }],
    ['余計な項目', { admin: true }],
  ])('%s登録は断る', async (_, over) => {
    const s = await setup()
    const r = await s.devices.register({ name: 'IS01', publicKey: pair().publicKey, ...over })
    expect(r).toEqual({ status: 400, error: 'invalid' })
    expect(s.devices.list()).toEqual([])
  })
  it('保存できなければ登録しない', async () => {
    const s = await setup()
    s.store.fail = true
    const r = await s.devices.register({ name: 'IS01', publicKey: pair().publicKey })
    expect(r).toEqual({ status: 503, error: 'persist_failed' })
    expect(s.devices.list()).toEqual([])
  })
})

describe('署名の確認', () => {
  it.each([
    ['方法', { method: 'POST' }],
    ['場所', { path: '/kohako/cli-device/api/v1/board' }],
    ['問い合わせの値', { path: '/kohako/cli-device/api/v1/conversation/transcript?rev=2' }],
    ['本文', { body: '{"text":"別の文"}' }],
    ['時刻', { time: String(T0 + 1000) }],
  ])('署名の後に%sを変えると断る', async (_, sent) => {
    const s = await setup()
    const d = await s.add('IS01')
    expect(s.use(d, { sent })).toBe('bad_signature')
    expect(s.use(d)).toBe('ok')
  })
  it('別の端末の鍵では、番号を知っていても通らない', async () => {
    const s = await setup()
    const a = await s.add('IS01'),
      b = await s.add('PC')
    expect(s.use(a, { key: b.privateKey })).toBe('bad_signature')
  })
  it('時刻の差は 60 秒まで。外れたら家の時刻と起動の印を返す', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    expect(s.use(d, { time: T0 - 60_000 })).toBe('ok')
    expect(s.use(d, { time: T0 + 60_000 })).toBe('ok')
    expect(s.use(d, { time: T0 - 60_001 })).toBe('stale')
    expect(s.devices.check(s.signed(d, { time: T0 + 60_001 }))).toEqual({
      ok: false,
      error: 'stale',
      now: T0,
      epoch: s.devices.epoch,
    })
  })
  it('同じ要求の写しは断る。家を再起動しても、端末の時計が進んでいても断る', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    const once = s.signed(d, { time: T0 + 50_000 })
    expect(s.devices.check(once).ok).toBe(true)
    expect(s.devices.check(once)).toMatchObject({ error: 'stale' })
    const t = await s.restart()
    expect(t.devices.check(once)).toMatchObject({ error: 'stale' })
    expect(t.use(d)).toBe('ok')
  })
  it('壊れた見出しは断る', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    const good = s.signed(d)
    for (const bad of [
      { id: undefined },
      { time: undefined },
      { time: '1e3' },
      { nonce: 'short' },
      { nonce: undefined },
      { signature: undefined },
      { signature: '' },
      { signature: ['a', 'b'] },
    ])
      expect(s.devices.check({ ...good, ...bad } as never).ok).toBe(false)
    expect(s.devices.check(good).ok).toBe(true)
  })
})

describe('失効と期限', () => {
  it('1 台だけ失効し、家を再起動しても戻らない。ほかの端末は変わらない', async () => {
    const s = await setup()
    const is01 = await s.add('IS01'),
      pc = await s.add('PC')
    expect(await s.devices.revoke(is01.id)).toEqual({ status: 200 })
    expect([s.use(is01), s.use(pc)]).toEqual(['device_refused', 'ok'])
    expect(s.devices.active(is01.id)).toBe(false)
    expect(await s.devices.revoke(is01.id)).toEqual({ status: 404, error: 'unknown_device' })
    const t = await s.restart()
    expect([t.use(is01), t.use(pc)]).toEqual(['device_refused', 'ok'])
  })
  it('失効を保存できない時は、断り始めるが成功とは答えず、一覧に残して押し直せる', async () => {
    const s = await setup()
    const is01 = await s.add('IS01'),
      pc = await s.add('PC')
    s.store.fail = true
    expect(await s.devices.revoke(is01.id)).toEqual({ status: 503, error: 'persist_failed' })
    expect([s.use(is01), s.use(pc)]).toEqual(['device_refused', 'ok'])
    expect(s.devices.list().map((d) => d.name)).toEqual(['IS01', 'PC'])
    s.store.fail = false
    expect(await s.devices.revoke(is01.id)).toEqual({ status: 200 })
    expect((await s.restart()).devices.list().map((d) => d.name)).toEqual(['PC'])
  })
  it('保存の途中で失効しても、前の控えが後から書かれて戻ることは無い', async () => {
    const s = await setup()
    const is01 = await s.add('IS01')
    s.clock.t += DAY
    let open = () => {}
    s.store.gate = new Promise<void>((r) => {
      open = r
    })
    expect(s.use(is01)).toBe('ok') // 最後に使った時刻の保存が始まる
    await new Promise((r) => setTimeout(r))
    s.store.gate = undefined // 詰まっているのは前の保存だけ
    const revoked = s.devices.revoke(is01.id)
    expect(s.use(is01)).toBe('device_refused')
    await new Promise((r) => setTimeout(r))
    open()
    expect(await revoked).toEqual({ status: 200 })
    await s.devices.flush()
    expect((await s.restart()).devices.list()).toEqual([])
  })
  it('30 日使わないと切れる。使うと延び、使った時刻は家の再起動でも残る', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    s.clock.t += 30 * DAY - 1
    expect(s.use(d)).toBe('ok')
    await s.devices.flush()
    const t = await s.restart()
    t.clock.t += 30 * DAY - 1
    expect(t.use(d)).toBe('ok')
    t.clock.t += 30 * DAY
    expect(t.use(d)).toBe('device_refused')
    expect(t.devices.active(d.id)).toBe(false)
    expect(t.devices.list()).toEqual([])
  })
  it('家が普通に終わる時は、直前に使った時刻まで残す', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    expect(s.use(d)).toBe('ok')
    await s.devices.flush()
    s.clock.t += 60_000
    expect(s.use(d)).toBe('ok')
    await s.devices.flush()
    expect((await s.restart()).devices.list()[0].usedAt).toBe(T0 + 60_000)
  })
  it('決まり 20: 続けて使う間も、使った時刻を 1 時間ごとに保存する', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    for (let minutes = 0; minutes <= 70; minutes += 10) {
      s.clock.t = T0 + minutes * 60_000
      expect(s.use(d)).toBe('ok')
      await new Promise((r) => setTimeout(r))
    }
    expect((await s.restart()).devices.list()[0].usedAt).toBeGreaterThanOrEqual(T0 + 60 * 60_000)
  })
  it('決まり 20: 使った時刻を保存できなければ、次に使った時に保存し直す', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    s.clock.t += 29 * DAY
    s.store.fail = true
    expect(s.use(d)).toBe('ok')
    await new Promise((r) => setTimeout(r))
    s.store.fail = false
    s.clock.t += 60_000
    expect(s.use(d)).toBe('ok')
    await vi.waitFor(async () => expect((await s.restart()).devices.list()[0].usedAt).toBe(s.clock.t))
  })
  it('使い続けても、登録から 90 日で切れる', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    for (let i = 0; i < 8; i++) {
      s.clock.t += 10 * DAY
      expect(s.use(d)).toBe('ok')
    }
    expect(s.devices.list()[0].expiresAt).toBe(T0 + 90 * DAY)
    s.clock.t = T0 + 90 * DAY - 1
    expect(s.use(d)).toBe('ok')
    s.clock.t = T0 + 90 * DAY
    expect(s.use(d)).toBe('device_refused')
  })
  it('期限を延ばせるのは、その登録が生きている間だけ', async () => {
    const s = await setup()
    const key = pair()
    const d = await s.add('IS01', key),
      pc = await s.add('PC')
    const renew = (id: unknown) => s.devices.register({ name: 'IS01', publicKey: key.publicKey, renew: id })
    s.clock.t += 10 * DAY
    expect(await renew(d.id)).toMatchObject({ status: 200, device: { id: d.id, expiresAt: T0 + 100 * DAY } })
    // ほかの端末の番号では延ばせない。
    for (const id of [pc.id, '0'.repeat(16)]) expect(await renew(id)).toEqual({ status: 409, error: 'unknown_device' })
    for (const id of [7, null, '']) expect(await renew(id)).toMatchObject({ status: 400 })
    s.clock.t += 30 * DAY
    expect(await renew(d.id)).toEqual({ status: 409, error: 'unknown_device' })
    expect(s.devices.list()).toEqual([])
  })
  it('延長を保存できなければ、期限も名前も前のまま', async () => {
    const s = await setup()
    const is01 = await s.add('IS01')
    const before = s.devices.list()
    s.clock.t += 10 * DAY
    s.store.fail = true
    expect(await s.devices.register({ name: 'PC', publicKey: is01.publicKey, renew: is01.id })).toEqual({
      status: 503,
      error: 'persist_failed',
    })
    expect(s.devices.list()).toEqual(before)
  })

  it('延ばす保存を待つ間に前の期限が来たら、保存できるまで断る。保存できなければ、切れたまま', async () => {
    for (const saves of [true, false]) {
      const s = await setup()
      const d = await s.add('IS01')
      s.clock.t += 30 * DAY - 1000
      let open = () => {}
      s.store.gate = new Promise<void>((r) => {
        open = r
      })
      s.store.fail = !saves
      const renewal = s.devices.register({ name: 'IS01', publicKey: d.publicKey, renew: d.id })
      await new Promise((r) => setTimeout(r))
      s.clock.t += 2000
      expect(s.use(d)).toBe('device_refused')
      expect(s.devices.list()).toEqual([])
      open()
      expect((await renewal).status).toBe(saves ? 200 : 503)
      expect(s.use(d)).toBe(saves ? 'ok' : 'device_refused')
      expect(s.devices.list()).toHaveLength(saves ? 1 : 0)
    }
  })
  it('延ばす保存の途中に前の期限が来ても、失効は受ける。保存が終わっても生き返らない', async () => {
    const s = await setup()
    const d = await s.add('IS01')
    s.clock.t += 30 * DAY - 1000
    let open = () => {}
    s.store.gate = new Promise<void>((r) => {
      open = r
    })
    const renewal = s.devices.register({ name: 'IS01', publicKey: d.publicKey, renew: d.id })
    await new Promise((r) => setTimeout(r))
    s.clock.t += 2000
    const revoked = s.devices.revoke(d.id)
    open()
    await renewal
    expect((await revoked).status).toBe(200)
    expect(s.use(d)).toBe('device_refused')
    expect(s.devices.list()).toEqual([])
    expect((await s.restart()).devices.list()).toEqual([])
  })
  it('延長と失効が重なっても、失効した鍵は登録に戻らない', async () => {
    for (const renewFirst of [true, false]) {
      const s = await setup()
      const key = pair()
      const d = await s.add('IS01', key)
      const renew = () => s.devices.register({ name: 'IS01', publicKey: key.publicKey, renew: d.id })
      if (renewFirst) await Promise.all([renew(), s.devices.revoke(d.id)])
      else await Promise.all([s.devices.revoke(d.id), renew()])
      expect(s.devices.list()).toEqual([])
      expect((await s.restart()).devices.list()).toEqual([])
      expect(s.use(d)).toBe('device_refused')
    }
  })
  it('失効した鍵で登録し直しても、前の番号は使えないまま', async () => {
    const s = await setup()
    const key = pair()
    const old = await s.add('IS01', key)
    await s.devices.revoke(old.id)
    const next = await s.add('IS01', key)
    expect(next.id).not.toBe(old.id)
    expect([s.use(old), s.use(next)]).toEqual(['device_refused', 'ok'])
  })
  it('登録簿が読めない形なら、誰も登録されていない所から始める', async () => {
    for (const value of [null, [], { devices: 'x' }, { devices: [{ id: 'a' }, null] }]) {
      const store = disk()
      store.value = value
      const s = await setup(store)
      expect(s.devices.list()).toEqual([])
      expect((await s.devices.register({ name: 'IS01', publicKey: pair().publicKey })).status).toBe(201)
    }
  })
})

/** 決まりだけから作った手本。モデルの NoneAfterRevoke・NoRevival・OthersKept・NoReplay を並びごとに確かめる。 */
it('登録・使用・失効・再起動・保存の失敗を混ぜても、決まりどおりに通すか断る（乱数 300 通り）', async () => {
  let seed = 1557
  const rnd = (n: number) => {
    seed = (seed * 1103515245 + 12345) % 2147483648
    return Math.floor((seed / 2147483648) * n)
  }
  const keys = Array.from({ length: 3 }, () => pair())
  for (let round = 0; round < 300; round++) {
    let s = await setup()
    type Known = { id: string; privateKey: KeyObject; until: number; idle: number; state: 'on' | 'off' | 'unsaved' }
    const known: Known[] = []
    const sent: ReturnType<typeof s.signed>[] = []
    const live = (d: Known) => d.state === 'on' && s.clock.t < d.until && s.clock.t < d.idle
    for (let step = 0; step < 14; step++) {
      const op = rnd(8),
        d = known[rnd(known.length || 1)]
      if (op === 0) {
        const key = keys[rnd(3)]
        const old = known.find((x) => x.privateKey === key.privateKey && live(x))
        const added = await s.add('端末', key)
        if (old) expect(added.id).toBe(old.id)
        const next = {
          id: added.id,
          privateKey: key.privateKey,
          until: s.clock.t + 90 * DAY,
          idle: s.clock.t + 30 * DAY,
          state: 'on' as const,
        }
        if (old) Object.assign(old, next)
        else known.push(next)
      } else if (op === 1 && d) {
        s.store.fail = rnd(3) === 0
        const listed = live(d) || (d.state === 'unsaved' && s.clock.t < d.until && s.clock.t < d.idle)
        const r = await s.devices.revoke(d.id)
        // 期限の来た登録は、もう無くても、消してもよい。
        if (listed || (d.state !== 'off' && r.status !== 404)) {
          expect(r.status).toBe(s.store.fail ? 503 : 200)
          d.state = s.store.fail ? 'unsaved' : 'off'
        } else expect(r.status).toBe(404)
        s.store.fail = false
      } else if (op === 2) {
        await s.devices.flush()
        s = await s.restart()
        // 保存できなかった失効は、再起動で戻りうる（本人には「失効できませんでした」と出ている）。その後に別の保存が
        // 成っていれば戻らない。
        const back = new Set(s.devices.list().map((x) => x.id))
        for (const x of known) if (x.state === 'unsaved') x.state = back.has(x.id) ? 'on' : 'off'
      } else if (op === 3) s.clock.t += rnd(20) * DAY
      else if (op === 4 && sent.length) expect(s.devices.check(sent[rnd(sent.length)]).ok).toBe(false)
      else if (d) {
        const request = s.signed(d)
        const want = live(d)
        expect(s.devices.check(request).ok).toBe(want)
        expect(s.devices.active(d.id)).toBe(want)
        if (want) d.idle = s.clock.t + 30 * DAY
        sent.push(request)
      }
    }
    await s.devices.flush()
  }
})

/** 保存の途中に、ほかの事が割り込む並び。手本は決まり 3・16〜20 だけから作る（上の乱数の試験は、保存が終わってから次へ進む）。 */
it('保存の途中に失効・延長・期限・再起動が割り込んでも、失効した端末は通らず、期限は答えたとおり（乱数 2000 通り）', async () => {
  let seed = 20
  const rnd = (n: number) => {
    seed = (seed * 1103515245 + 12345) % 2147483648
    return Math.floor((seed / 2147483648) * n)
  }
  const keys = Array.from({ length: 3 }, () => pair()),
    seen = { revoke: 0, expiry: 0, crash: 0, passed: 0 }
  type Key = (typeof keys)[0]
  /** until・idle: 家が答えた期限。revoked: 失効を頼んだ。gone: 「失効した」「もう無い」と答えた。 */
  type Known = Key & { id: string; until: number; idle: number; revoked: boolean; gone: boolean }
  for (let round = 0; round < 2000; round++) {
    const clock = { t: T0 },
      known: Known[] = [],
      /** 鍵ごとの、登録か延長を頼んだ時刻。答えが届かなくても、家では成っていることがある。 */
      asked = new Map(keys.map((k) => [k.publicKey, [] as number[]]))
    let saved: { devices: { id: string; publicKey: string }[] } = { devices: [] }
    let writing: { copy: typeof saved; end: (ok: boolean) => void } | undefined
    const learn = (key: Key, id: string) => {
      const x = known.find((k) => k.id === id) ?? { ...key, id, until: 0, idle: 0, revoked: false, gone: false }
      if (!known.includes(x)) known.push(x)
      return x
    }
    /** 期限は、頼んだ時から今までのどこかの 90 日後。 */
    const honest = (key: Key, expiresAt: number) =>
      asked.get(key.publicKey)?.some((from) => from <= expiresAt - 90 * DAY && expiresAt - 90 * DAY <= clock.t)
    /** 家の 1 回の起動。落ちた後は、前の起動の保存も答えも届かない。 */
    const boot = async () => {
      const life = { up: true }
      const save = (v: unknown) =>
        new Promise<void>((done, fail) => {
          if (!life.up) return
          const copy = JSON.parse(JSON.stringify(v))
          writing = {
            copy,
            end: (ok) => {
              writing = undefined
              if (ok) saved = copy
              ok ? done() : fail(Error('disk'))
            },
          }
        })
      return { ...(await setup({ ...disk(), load: async () => saved, save }, clock)), life }
    }
    let s = await boot()
    const register = (key: Key, renew?: string) => {
      const { life } = s
      asked.get(key.publicKey)?.push(clock.t)
      void s.devices.register({ name: '端末', publicKey: key.publicKey, ...(renew ? { renew } : {}) }).then((r) => {
        if (!life.up || (r.status !== 200 && r.status !== 201)) return
        const { id, expiresAt } = r.device
        expect(known.some((x) => x.id === id)).toBe(r.status === 200)
        expect(honest(key, expiresAt)).toBe(true)
        const x = learn(key, id)
        Object.assign(x, { until: expiresAt, idle: Math.max(x.idle, expiresAt - 60 * DAY) })
      })
    }
    for (let step = 0; step < 24; step++) {
      // 新しい 2 台を中心に触り、同じ端末に事を重ねる。
      const op = rnd(16),
        recent = known.filter((x) => !x.gone).slice(-2),
        d = recent[rnd(recent.length)]
      if (op > 10 || (!d && writing)) writing?.end(rnd(4) > 0)
      else if (op === 0 || !d) register(keys[rnd(3)])
      else if (op < 4) register(d, d.id)
      else if (op < 6) {
        const { life } = s
        if (writing) seen.revoke++
        d.revoked = true
        void s.devices.revoke(d.id).then((r) => {
          if (life.up && r.status !== 503) d.gone = true
        })
      } else if (op < 8) {
        if (writing) seen.expiry++
        clock.t = Math.max(clock.t, Math.min(d.until, d.idle) - rnd(2))
      } else if (op === 8) clock.t += rnd(20) * DAY
      else if (op === 9) {
        const ok = !d.revoked && clock.t < Math.min(d.until, d.idle)
        expect(s.use(d)).toBe(ok ? 'ok' : 'device_refused')
        if (ok) d.idle = clock.t + 30 * DAY
      } else {
        // 書いている途中で落ちた時は、書けていることも、いないこともある。
        if (writing) seen.crash++
        if (writing && rnd(2)) saved = writing.copy
        writing = undefined
        s.life.up = false
        s = await boot()
        for (const { id, publicKey } of saved.devices) learn(keys.find((k) => k.publicKey === publicKey) as Key, id)
        for (const x of known) {
          const found = s.devices.list().find((v) => v.id === x.id)
          // 失効と答えた端末は戻らない。失効を頼んでいなければ、登録か延長から 30 日は必ず残る（使った記録は失うことがある）。
          if (x.gone) expect(found).toBeUndefined()
          else if (!x.revoked && clock.t < x.until - 60 * DAY) expect(found).toBeDefined()
          if (!found) x.gone = true
          else {
            expect(found.expiresAt === x.until || honest(x, found.expiresAt)).toBe(true)
            const idle = Math.max(found.expiresAt - 90 * DAY, found.usedAt ?? 0) + 30 * DAY
            Object.assign(x, { until: found.expiresAt, idle, revoked: false })
          }
        }
      }
      await new Promise((r) => setImmediate(r))
      const listed = s.devices.list().map((v) => v.id)
      for (const x of known) {
        const on = !x.gone && !x.revoked && clock.t < Math.min(x.until, x.idle)
        expect(s.devices.active(x.id)).toBe(on)
        if (on) expect(listed).toContain(x.id)
        if (on) seen.passed++
      }
    }
    s.life.up = false
  }
  // 割り込みが、実際に何度も起きている。
  for (const n of Object.values(seen)) expect(n).toBeGreaterThan(500)
})

it('署名する文は、CLI と同じ約束（contract/cli-device-v1.json）どおり', () => {
  const { signed } = JSON.parse(readFileSync(new URL('../contract/cli-device-v1.json', import.meta.url), 'utf8'))
  expect(signedText(signed.method, signed.path, signed.time, signed.nonce, signed.body)).toBe(signed.text)
})
