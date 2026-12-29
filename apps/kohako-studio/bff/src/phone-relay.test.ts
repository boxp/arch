// BOXP-1304: コハコ用 Android 中継アプリの依頼箱。期待値は Obsidian の
// Projects/kohako-android-relay/relay-spec.md（受付の表・決まり・具体例）と、Lean のモデル
// contract/phone-relay-model/（cases.txt.gz）から取る。実装を読んで写さない。
import { generateKeyPairSync, type KeyObject, sign } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { expect, it } from 'vitest'
import { createPhoneRelay, signedText } from './phone-relay.js'

const T0 = Date.parse('2026-12-18T10:00:00Z')
const STATUS = {
  battery: 80,
  charging: false,
  powerSave: false,
  volume: { music: 7, max: 15 },
  ringer: 'normal',
  dnd: false,
  screenOn: true,
  locked: true,
  network: 'wifi',
  freeGb: 32.5,
}

function memory() {
  const m: { value: unknown } = { value: undefined }
  return {
    m,
    store: {
      load: async () => m.value,
      save: async (v: unknown) => {
        m.value = JSON.parse(JSON.stringify(v))
      },
    },
  }
}
const newKey = () => {
  const { privateKey, publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  return { privateKey, spki: publicKey.export({ format: 'der', type: 'spki' }).toString('base64url') }
}
type Key = ReturnType<typeof newKey>

function setup() {
  const clock = { now: T0 },
    { m, store } = memory()
  let n = 0,
    nonce = 0
  const make = () =>
    createPhoneRelay({
      store,
      now: () => clock.now,
      id: () => `req-${String(n++).padStart(4, '0')}-0000`,
      code: () => 'ABCD2345',
    })
  const headers = (key: KeyObject, method: string, path: string, body: string, at = clock.now) => {
    const time = String(at),
      nn = `nonce-${String(nonce++).padStart(12, '0')}`
    return {
      time,
      nonce: nn,
      signature: sign('sha256', Buffer.from(signedText(method, path, time, nn, body)), key).toString('base64'),
    }
  }
  return { clock, m, make, headers }
}
type Relay = Awaited<ReturnType<typeof createPhoneRelay>>
type S = ReturnType<typeof setup>

/** 本人が家で端末を登録して、機能を ON にした状態。 */
async function ready(s: S, r: Relay, key: Key, on: ('status' | 'media' | 'search')[] = ['status', 'media', 'search']) {
  await r.pair()
  const body = JSON.stringify({ code: 'ABCD2345', publicKey: key.spki })
  expect(
    await r.register(
      s.headers(key.privateKey, 'POST', '/phone-relay/device/register', body),
      'POST',
      '/phone-relay/device/register',
      body,
    ),
  ).toEqual({ status: 200 })
  for (const v of on) await r.setFeature(v, true)
}
/** 端末の受け取り（署名を確かめてから）。 */
async function claim(s: S, r: Relay, key: Key) {
  if (
    !r.verifyDevice(
      s.headers(key.privateKey, 'GET', '/phone-relay/device/next', ''),
      'GET',
      '/phone-relay/device/next',
      '',
    )
  )
    return 'unauth' as const
  return r.claim(0)
}
async function result(s: S, r: Relay, key: Key, id: string, x: unknown) {
  const path = `/phone-relay/device/requests/${id}/result`,
    body = JSON.stringify(x)
  if (!r.verifyDevice(s.headers(key.privateKey, 'POST', path, body), 'POST', path, body)) return 'unauth' as const
  return r.result(id, x)
}
const states = async (r: Relay) => (await r.view()).requests.map((q) => q.state)

it('例 1: 家で「音楽止めて」。media ON・端末接続中なら、受け取り → 完了 { sent: true, musicActive: false }', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  const c = await r.create('home', { verb: 'media', args: { action: 'pause' } })
  expect(c).toMatchObject({ status: 201, state: 'pending' })
  const got = await claim(s, r, k)
  expect(got).toEqual({
    id: 'req-0000-0000',
    verb: 'media',
    args: { action: 'pause' },
    expiresAt: new Date(T0 + 10_000).toISOString(),
  })
  expect(
    await result(s, r, k, 'req-0000-0000', { outcome: 'done', result: { sent: true, musicActive: false } }),
  ).toEqual({ status: 200 })
  expect(await r.get('req-0000-0000')).toMatchObject({
    status: 200,
    request: { state: 'done', result: { sent: true, musicActive: false } },
  })
})

it('例 2: スマホが圏外なら 30 秒で期限切れ。その後に端末が来ても渡さない', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'pause' } })
  s.clock.now += 29_999
  expect(await states(r)).toEqual(['pending'])
  s.clock.now += 1
  expect(await claim(s, r, k)).toBeUndefined()
  expect(await states(r)).toEqual(['expired'])
})

it('例 3・4: Even AI は media を置けるが search は 403 forbidden。家と Even とコハコ以外の起点も 403', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  expect(await r.create('evenai', { verb: 'search', args: { query: '夜に駆ける' } })).toEqual({
    status: 403,
    error: 'forbidden',
  })
  expect(await r.create('g2', { verb: 'media', args: { action: 'next' } })).toEqual({ status: 403, error: 'forbidden' })
  expect(await r.create('evenai', { verb: 'media', args: { action: 'next' } })).toMatchObject({
    status: 201,
    state: 'pending',
  })
})

it('受付の表: 一覧にない動詞・引数（URL・パッケージ名・余計な項目・長すぎる検索語・改行）は 400 invalid', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  for (const x of [
    { verb: 'open', args: { url: 'https://example.com' } },
    { verb: 'media', args: { action: 'stop' } },
    { verb: 'media', args: { action: 'play', package: 'com.google.android.apps.youtube.music' } },
    { verb: 'status', args: { what: 'location' } },
    { verb: 'search', args: { query: '' } },
    { verb: 'search', args: { query: 'あ'.repeat(101) } },
    { verb: 'search', args: { query: 'a\nb' } },
    { verb: 'media', args: { action: 'play' }, extra: 1 },
    'media',
  ])
    expect(await r.create('home', x)).toEqual({ status: 400, error: 'invalid' })
  expect(await r.create('home', { verb: 'search', args: { query: 'あ'.repeat(100) } })).toMatchObject({ status: 201 })
})

it('受付の表の順: 未登録 → no_device、停止中 → stopped、OFF → feature_off、未完了あり → busy（invalid・forbidden が先）', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toEqual({
    status: 409,
    error: 'no_device',
  })
  expect(await r.create('evenai', { verb: 'search', args: { query: 'x' } })).toEqual({
    status: 403,
    error: 'forbidden',
  })
  await ready(s, r, k, [])
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toEqual({
    status: 409,
    error: 'feature_off',
  })
  await r.setStopped(true)
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toEqual({ status: 409, error: 'stopped' })
  await r.setStopped(false)
  await r.setFeature('media', true)
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toEqual({ status: 409, error: 'busy' })
})

it('例 5: 家の停止中に「再生して」は 409 stopped。停止は再起動をまたいで残り、読めない保存は停止中に倒す', async () => {
  const s = setup(),
    k = newKey()
  let r = await s.make()
  await ready(s, r, k)
  await r.setStopped(true)
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toEqual({ status: 409, error: 'stopped' })
  r = await s.make()
  expect((await r.view()).stopped).toBe(true)
  s.m.value = { stopped: 'broken' }
  r = await s.make()
  expect((await r.view()).stopped).toBe(true)
})

it('決まり 5: 停止で確認待ち・配達待ちは取消。実行中はそのまま結果を待ち、解除しても取消は戻らない', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'status' })
  await claim(s, r, k)
  await r.setStopped(true)
  expect(await states(r)).toEqual(['running'])
  expect(await result(s, r, k, 'req-0000-0000', { outcome: 'done', result: STATUS })).toEqual({ status: 200 })
  await r.setStopped(false)
  await r.create('home', { verb: 'status' })
  await r.setStopped(true)
  await r.setStopped(false)
  expect(await states(r)).toEqual(['done', 'cancelled'])
  expect(await claim(s, r, k)).toBeUndefined()
})

it('例 6: 端末で止めた後に受け取った依頼は device_stopped で端末で拒否。受け取らなければ 30 秒で期限切れ', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  const got = await claim(s, r, k)
  expect(await result(s, r, k, (got as { id: string }).id, { outcome: 'refused', reason: 'device_stopped' })).toEqual({
    status: 200,
  })
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  s.clock.now += 30_000
  expect(await states(r)).toEqual(['refused', 'expired'])
})

it('例 7: status が OFF なら 409 feature_off。OFF にするとその機能の配達待ちは取消', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k, ['media'])
  expect(await r.create('home', { verb: 'status' })).toEqual({ status: 409, error: 'feature_off' })
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  await r.setFeature('status', false)
  expect(await states(r)).toEqual(['pending'])
  await r.setFeature('media', false)
  expect(await states(r)).toEqual(['cancelled'])
})

it('例 8: media next が実行中のうちに media next は 409 busy', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'next' } })
  await claim(s, r, k)
  expect(await r.create('evenai', { verb: 'media', args: { action: 'next' } })).toEqual({ status: 409, error: 'busy' })
})

it('例 9: 受け取った端末が 10 秒返事しないと結果不明。11 秒目の結果は 409 not_running で状態は変わらない。自動でやり直さない', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'next' } })
  await claim(s, r, k)
  s.clock.now += 9_999
  expect(await states(r)).toEqual(['running'])
  s.clock.now += 1_001
  expect(
    await result(s, r, k, 'req-0000-0000', { outcome: 'done', result: { sent: true, musicActive: true } }),
  ).toEqual({
    status: 409,
    error: 'not_running',
  })
  expect(await states(r)).toEqual(['unknown'])
  expect(await claim(s, r, k)).toBeUndefined()
})

it('例 10: 1 時間に search を 11 回置くと 11 回目は 429 too_many（作った数で数え、1 時間で戻る）', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  for (let i = 0; i < 10; i++) {
    expect(await r.create('home', { verb: 'search', args: { query: `曲${i}` } })).toMatchObject({ status: 201 })
    await r.setStopped(true)
    await r.setStopped(false)
  }
  expect(await r.create('home', { verb: 'search', args: { query: '曲10' } })).toEqual({
    status: 429,
    error: 'too_many',
  })
  expect(await r.create('home', { verb: 'media', args: { action: 'play' } })).toMatchObject({ status: 201 })
  await r.setStopped(true)
  await r.setStopped(false)
  s.clock.now += 3600_000
  expect(await r.create('home', { verb: 'search', args: { query: '曲11' } })).toMatchObject({ status: 201 })
})

it('例 11: 登録を取り消した後の端末の要求は 401。取消で配達待ちは取消', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'status' })
  await r.unregister()
  expect(await claim(s, r, k)).toBe('unauth')
  expect(await states(r)).toEqual(['cancelled'])
  expect((await r.view()).registered).toBe(false)
})

it('例 12・決まり 10: 同じ要求の送り直し、60 秒より古い時刻、再起動より前の時刻、別の鍵、別のパスの署名は 401', async () => {
  const s = setup(),
    k = newKey(),
    other = newKey()
  let r = await s.make()
  await ready(s, r, k)
  const h = s.headers(k.privateKey, 'GET', '/phone-relay/device/next', '')
  expect(r.verifyDevice(h, 'GET', '/phone-relay/device/next', '')).toBe(true)
  expect(r.verifyDevice(h, 'GET', '/phone-relay/device/next', '')).toBe(false)
  expect(
    r.verifyDevice(
      s.headers(k.privateKey, 'GET', '/phone-relay/device/next', '', T0 - 60_001),
      'GET',
      '/phone-relay/device/next',
      '',
    ),
  ).toBe(false)
  expect(
    r.verifyDevice(
      s.headers(other.privateKey, 'GET', '/phone-relay/device/next', ''),
      'GET',
      '/phone-relay/device/next',
      '',
    ),
  ).toBe(false)
  expect(
    r.verifyDevice(
      s.headers(k.privateKey, 'GET', '/phone-relay/device/next', ''),
      'POST',
      '/phone-relay/device/next',
      '',
    ),
  ).toBe(false)
  expect(r.verifyDevice({ time: String(T0), nonce: 'x', signature: 'y' }, 'GET', '/', '')).toBe(false)
  const old = s.headers(k.privateKey, 'GET', '/phone-relay/device/next', '')
  s.clock.now += 5_000
  r = await s.make()
  expect(r.verifyDevice(old, 'GET', '/phone-relay/device/next', '')).toBe(false)
  expect(
    r.verifyDevice(
      s.headers(k.privateKey, 'GET', '/phone-relay/device/next', ''),
      'GET',
      '/phone-relay/device/next',
      '',
    ),
  ).toBe(true)
})

it('端末の登録: 合い言葉は 1 回だけ・5 分まで。鍵の署名がない・P-256 でない鍵は断る。置き換えで前の端末の未完了は取消', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey(),
    k2 = newKey()
  const path = '/phone-relay/device/register'
  const reg = (key: Key, code: string, signer = key) => {
    const body = JSON.stringify({ code, publicKey: key.spki })
    return r.register(s.headers(signer.privateKey, 'POST', path, body), 'POST', path, body)
  }
  expect(await reg(k, 'ABCD2345')).toEqual({ status: 401, error: 'pairing_none' })
  await r.pair()
  expect((await r.view()).pairing?.code).toBe('ABCD2345')
  expect(await reg(k, 'ABCD2345', k2)).toEqual({ status: 401, error: 'unauthenticated' })
  expect(await reg(k, 'abcd2345')).toEqual({ status: 200 })
  expect(await reg(k2, 'ABCD2345')).toEqual({ status: 401, error: 'pairing_none' })
  await r.pair()
  s.clock.now += 300_000
  expect(await reg(k2, 'ABCD2345')).toEqual({ status: 401, error: 'pairing_expired' })
  expect(await reg(k2, 'ABCD2345')).toEqual({ status: 401, error: 'pairing_none' })
  const rsa = generateKeyPairSync('rsa', { modulusLength: 2048 })
    .publicKey.export({ format: 'der', type: 'spki' })
    .toString('base64url')
  await r.pair()
  const body = JSON.stringify({ code: 'ABCD2345', publicKey: rsa })
  expect(await r.register(s.headers(k.privateKey, 'POST', path, body), 'POST', path, body)).toEqual({
    status: 400,
    error: 'invalid',
  })
  await r.setFeature('status', true)
  await r.create('home', { verb: 'status' })
  expect(await reg(k2, 'ABCD2345')).toEqual({ status: 200 })
  expect(await states(r)).toEqual(['cancelled'])
  expect(await claim(s, r, k)).toBe('unauth')
})

it('例 13・14・15: コハコが置いた search は確認待ち。許可から 30 秒の配達待ち、2 分許可がなければ期限切れ。家の画面で本人が置いた search は直接配達待ち', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  expect(await r.create('kohako', { verb: 'search', args: { query: '夜に駆ける' } })).toMatchObject({
    status: 201,
    state: 'awaiting',
  })
  expect(await claim(s, r, k)).toBeUndefined()
  s.clock.now += 60_000
  expect(await r.approve('req-0000-0000')).toEqual({ status: 200 })
  s.clock.now += 29_000
  expect(await claim(s, r, k)).toMatchObject({ verb: 'search', args: { query: '夜に駆ける' } })
  expect(await result(s, r, k, 'req-0000-0000', { outcome: 'done', result: { notified: true } })).toEqual({
    status: 200,
  })
  await r.create('kohako', { verb: 'search', args: { query: 'x' } })
  s.clock.now += 120_000
  expect(await r.approve('req-0001-0000')).toEqual({ status: 409, error: 'not_waiting' })
  expect(await r.create('home', { verb: 'search', args: { query: 'y' } })).toMatchObject({
    status: 201,
    state: 'pending',
  })
  expect(await states(r)).toEqual(['done', 'expired', 'pending'])
})

it('決まり 6: やめるは確認待ちにだけ効く（配達待ちは 409 not_waiting）。無い依頼は 404', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('kohako', { verb: 'search', args: { query: 'x' } })
  expect(await r.cancel('req-0000-0000')).toEqual({ status: 200 })
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await r.cancel('req-0001-0000')).toEqual({ status: 409, error: 'not_waiting' })
  expect(await r.approve('req-0001-0000')).toEqual({ status: 409, error: 'not_waiting' })
  expect(await r.cancel('nothing-0000')).toEqual({ status: 404, error: 'not_found' })
})

it('決まり 8: 再起動で実行中は結果不明、配達待ちは取消（期限を過ぎていれば期限切れ）', async () => {
  const s = setup(),
    k = newKey()
  let r = await s.make()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  await claim(s, r, k)
  r = await s.make()
  expect(await states(r)).toEqual(['unknown'])
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  r = await s.make()
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  s.clock.now += 31_000
  r = await s.make()
  expect(await states(r)).toEqual(['unknown', 'cancelled', 'expired'])
})

it('決まり 9: 保存には検索語・端末の状態の値を入れない。値はメモリ上で、終わって 5 分で消える。履歴は最新 50 件', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'search', args: { query: '秘密の曲名' } })
  await claim(s, r, k)
  await result(s, r, k, 'req-0000-0000', { outcome: 'done', result: { notified: true } })
  await r.create('home', { verb: 'status' })
  await claim(s, r, k)
  await result(s, r, k, 'req-0001-0000', { outcome: 'done', result: { ...STATUS, ssid: 'home-wifi', imei: '123' } })
  const saved = JSON.stringify(s.m.value)
  expect(saved).not.toContain('秘密の曲名')
  expect(saved).not.toContain('battery')
  const got = await r.get('req-0001-0000')
  expect(got).toMatchObject({ request: { result: STATUS } })
  expect(JSON.stringify(got)).not.toMatch(/ssid|imei/)
  s.clock.now += 300_000
  expect(await r.get('req-0001-0000')).not.toHaveProperty('request.result')
  for (let i = 0; i < 60; i++) {
    await r.create('home', { verb: 'status' })
    await r.setStopped(true)
    await r.setStopped(false)
    s.clock.now += 60_000
  }
  expect((await r.view()).requests).toHaveLength(50)
})

it('結果の形: 一覧にない outcome・reason・欠けた状態の値は 400 で実行中のまま', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'status' })
  await claim(s, r, k)
  for (const x of [
    { outcome: 'ok' },
    { outcome: 'refused', reason: 'busy' },
    { outcome: 'done', result: { ...STATUS, battery: 101 } },
    { outcome: 'done', result: { ...STATUS, network: 'ssid:home' } },
  ])
    expect(await result(s, r, k, 'req-0000-0000', x)).toEqual({ status: 400, error: 'invalid' })
  expect(await states(r)).toEqual(['running'])
})

it('受け取り口は依頼が来たらすぐ返す（待っている間に置かれた依頼）', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  const waiting = r.claim(1_000)
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await waiting).toMatchObject({ id: 'req-0000-0000' })
})

it('家の BFF が終わる時は待ちをすぐ返し、以後は配達待ちの依頼を渡さない (BOXP-1422)', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  const waiting = r.claim(60_000)
  await r.view()
  r.drain()
  expect(await waiting).toBeUndefined()
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await r.claim(60_000)).toBeUndefined()
  expect(await states(r)).toEqual(['pending'])
})

/**
 * モデルとの照合: Lean のモデルが出した操作の並び（cases.txt.gz）を実装に流し、各操作の結果と、
 * 並びの後の登録・停止・機能 2 つ・各依頼の状態がモデルと同じであることを確かめる。
 * C=家が media を置く A=コハコが search を置く P0/P1=依頼 0/1 を許可 X0=依頼 0 をやめる K=端末の受け取り
 * D0/D1=依頼 0/1 の結果（完了） F0=依頼 0 の結果（端末で拒否） S=停止 U=解除 M/Q=media/search の ON・OFF
 * G=新しい鍵で登録（置き換え） N=登録の取消 T=期限が過ぎる（121 秒） R=再起動
 */
it('モデルの並び（長さ 4 まで）と実装が一致する', async () => {
  const lines = gunzipSync(readFileSync(new URL('../contract/phone-relay-model/cases.txt.gz', import.meta.url)))
    .toString('utf8')
    .split('\n')
    .filter(Boolean)
  expect(lines.length).toBeGreaterThan(80_000)
  const keys = Array.from({ length: 5 }, newKey)
  const letter: Record<string, string> = {
    done: 'D',
    refused: 'F',
    unknown: 'U',
    expired: 'E',
    cancelled: 'X',
    awaiting: 'a',
    pending: 'p',
    running: 'r',
  }
  const name = (x: { status: number; error?: string } | 'unauth') =>
    x === 'unauth' ? 'unauth' : x.error === 'not_found' ? 'none' : (x.error ?? 'ok')
  for (const line of lines) {
    const [seq] = line.split(' ')
    const s = setup()
    let r = await s.make()
    let ki = 0
    await ready(s, r, keys[ki])
    await r.setFeature('status', false)
    const ids: string[] = []
    const verbs: string[] = []
    const got: string[] = []
    for (const op of seq.split('.')) {
      const target = (i: string) => ids[Number(i)] ?? `missing-${i}-0000`
      if (op === 'C' || op === 'A') {
        const c = await (op === 'C'
          ? r.create('home', { verb: 'media', args: { action: 'pause' } })
          : r.create('kohako', { verb: 'search', args: { query: 'x' } }))
        if (c.status === 201) {
          ids.push(c.id)
          verbs.push(op === 'C' ? 'media' : 'search')
        }
        got.push(name(c))
      } else if (op[0] === 'P') got.push(name(await r.approve(target(op.slice(1)))))
      else if (op[0] === 'X') got.push(name(await r.cancel(target(op.slice(1)))))
      else if (op === 'K') {
        const d = await claim(s, r, keys[ki])
        got.push(d === 'unauth' ? 'unauth' : d ? `got${ids.indexOf(d.id)}` : 'empty')
      } else if (op[0] === 'D' || op[0] === 'F') {
        const x =
          op[0] === 'D'
            ? {
                outcome: 'done',
                result:
                  verbs[Number(op.slice(1))] === 'search' ? { notified: true } : { sent: true, musicActive: true },
              }
            : { outcome: 'refused', reason: 'device_stopped' }
        got.push(name(await result(s, r, keys[ki], target(op.slice(1)), x)))
      } else if (op === 'S' || op === 'U') got.push(name(await r.setStopped(op === 'S')))
      else if (op === 'M' || op === 'Q') {
        const verb = op === 'M' ? 'media' : 'search'
        got.push(name(await r.setFeature(verb, !(await r.view()).features[verb])))
      } else if (op === 'G') {
        ki++
        await r.pair()
        const path = '/phone-relay/device/register',
          body = JSON.stringify({ code: 'ABCD2345', publicKey: keys[ki].spki })
        got.push(name(await r.register(s.headers(keys[ki].privateKey, 'POST', path, body), 'POST', path, body)))
      } else if (op === 'N') got.push(name(await r.unregister()))
      else if (op === 'T') {
        s.clock.now += 121_000
        got.push('ok')
      } else {
        r = await s.make()
        got.push('ok')
      }
    }
    const v = await r.view()
    const b = (x: boolean) => (x ? '1' : '0')
    const sts = v.requests.map((q) => letter[q.state]).join('') || '-'
    expect(
      `${seq} ${got.join('.')} ${b(v.registered)}${b(v.stopped)}${b(v.features.media)}${b(v.features.search)} ${sts}`,
    ).toBe(line)
  }
}, 600_000)

it('受け取り待ちの始まりと同時に置かれた依頼も、知らせを取り逃さずすぐ返す', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  const started = Date.now()
  const waiting = r.claim(2_000)
  const made = r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await waiting).toMatchObject({ id: 'req-0000-0000' })
  await made
  expect(Date.now() - started).toBeLessThan(1_000)
})

it('受け取り待ちを途中でやめたら（切断）、後から置かれた依頼を渡さない', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  const ac = new AbortController()
  const waiting = r.claim(2_000, ac.signal)
  ac.abort()
  expect(await waiting).toBeUndefined()
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  expect(await states(r)).toEqual(['pending'])
})

it('決まり 9: 操作が無くても、終わって 5 分で結果の値を消す。期限を過ぎた配達待ちも見回りで期限切れ', async () => {
  const clock = { now: T0 },
    { store } = memory()
  const r = await createPhoneRelay({ store, now: () => clock.now, code: () => 'ABCD2345', sweepMs: 10 })
  try {
    const k = newKey()
    const s = { ...setup(), clock }
    s.clock.now = T0
    await r.pair()
    const body = JSON.stringify({ code: 'ABCD2345', publicKey: k.spki })
    const sig = (path: string, b: string) => {
      const time = String(clock.now),
        nonce = `nonce-${Math.random().toString(36).slice(2).padEnd(16, '0')}`
      return {
        time,
        nonce,
        signature: sign('sha256', Buffer.from(signedText('POST', path, time, nonce, b)), k.privateKey).toString(
          'base64',
        ),
      }
    }
    expect(await r.register(sig('/r', body), 'POST', '/r', body)).toEqual({ status: 200 })
    await r.setFeature('status', true)
    const c = await r.create('home', { verb: 'status' })
    if (!('id' in c)) throw Error('not created')
    const got = await r.claim(0)
    expect(got?.id).toBe(c.id)
    expect(await r.result(c.id, { outcome: 'done', result: STATUS })).toEqual({ status: 200 })
    clock.now += 300_000
    await new Promise((res) => setTimeout(res, 50))
    // 見回りが消した後は、時計を戻しても値は無い。
    clock.now = T0 + 1_000
    const after = await r.get(c.id)
    expect(after).toMatchObject({ status: 200, request: { state: 'done' } })
    expect(JSON.stringify(after)).not.toContain('battery')
    // 期限切れ: 置いたまま 30 秒過ぎれば、見回りで期限切れになる（引数をメモリに残さない）。
    clock.now = T0 + 400_000
    const p = await r.create('home', { verb: 'status' })
    if (!('id' in p)) throw Error('not created')
    clock.now += 30_000
    await new Promise((res) => setTimeout(res, 50))
    clock.now -= 30_000
    expect(await r.get(p.id)).toMatchObject({ status: 200, request: { state: 'expired' } })
  } finally {
    r.close()
  }
})

it('受け取りの処理待ちの間に切断したら、配達待ちの依頼を実行中にせず渡さない', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  await ready(s, r, k)
  await r.create('home', { verb: 'media', args: { action: 'play' } })
  const ac = new AbortController()
  const waiting = r.claim(2_000, ac.signal)
  ac.abort()
  expect(await waiting).toBeUndefined()
  expect(await states(r)).toEqual(['pending'])
})

// TD-01: 仕様「登録の結果と見え方」の表。
it('登録の結果: 合い言葉の違い・期限切れ・無しを分け、最後の試みと登録の時刻・端末が最後に来た時刻を出す', async () => {
  const s = setup(),
    r = await s.make(),
    k = newKey()
  const path = '/phone-relay/device/register'
  const reg = (code: string) => {
    const body = JSON.stringify({ code, publicKey: k.spki })
    return r.register(s.headers(k.privateKey, 'POST', path, body), 'POST', path, body)
  }
  const v0 = (await r.view()) as Record<string, unknown>
  expect(v0.lastRegister).toBeUndefined()
  expect(v0.registeredAt).toBeUndefined()
  expect(v0.deviceSeenAt).toBeUndefined()
  await r.pair()
  // 違う合い言葉では合い言葉を残す（入れ直せる）。
  expect(await reg('WXYZ6789')).toEqual({ status: 401, error: 'pairing_mismatch' })
  expect((await r.view()).pairing?.code).toBe('ABCD2345')
  expect((await r.view()).lastRegister).toEqual({ at: new Date(T0).toISOString(), result: 'pairing_mismatch' })
  // 本文の形が違うのも覚える。
  expect(await r.register(s.headers(k.privateKey, 'POST', path, '{'), 'POST', path, '{')).toEqual({
    status: 400,
    error: 'invalid',
  })
  expect((await r.view()).lastRegister?.result).toBe('invalid')
  s.clock.now += 1000
  expect(await reg('abcd2345')).toEqual({ status: 200 })
  const v1 = await r.view()
  expect(v1.registered).toBe(true)
  expect(v1.registeredAt).toBe(new Date(T0 + 1000).toISOString())
  expect(v1.lastRegister).toEqual({ at: new Date(T0 + 1000).toISOString(), result: 'ok' })
  expect(v1.deviceSeenAt).toBeUndefined()
  // 署名の通った端末の要求で「最後に来た時刻」が進む。通らない要求では進まない。
  s.clock.now += 5000
  const hp = '/phone-relay/device/claim'
  expect(r.verifyDevice(s.headers(k.privateKey, 'POST', hp, '{}'), 'POST', hp, '{}')).toBe(true)
  expect((await r.view()).deviceSeenAt).toBe(new Date(T0 + 6000).toISOString())
  s.clock.now += 5000
  expect(r.verifyDevice(s.headers(newKey().privateKey, 'POST', hp, '{}'), 'POST', hp, '{}')).toBe(false)
  expect((await r.view()).deviceSeenAt).toBe(new Date(T0 + 6000).toISOString())
  // 登録の時刻は保存され、再起動の後も出る。最後の試み・最後に来た時刻はメモリだけ。
  const r2 = await s.make()
  const v2 = await r2.view()
  expect(v2.registeredAt).toBe(new Date(T0 + 1000).toISOString())
  expect(v2.lastRegister).toBeUndefined()
  expect(v2.deviceSeenAt).toBeUndefined()
  // 取り消すと登録の時刻も消える。
  await r2.unregister()
  expect((await r2.view()).registeredAt).toBeUndefined()
})
