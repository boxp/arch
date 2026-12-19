import { describe, expect, it } from 'vitest'
import {
  checkQuery,
  createErrorText,
  decisionErrorText,
  outcomeText,
  recent,
  registrationText,
  requestActions,
  statusLine,
  validateRelayView,
} from './phone-relay'

// 期待値は vault Projects/kohako-android-relay/relay-spec.md「家の画面（設定の「スマホ中継」欄）」から取る。
const view = (over: Record<string, unknown> = {}) => ({
  registered: true,
  stopped: false,
  features: { status: true, media: true, search: false },
  requests: [],
  ...over,
})
const req = (id: string, state: string, createdAt: string, extra: Record<string, unknown> = {}) => ({
  id,
  verb: 'media',
  origin: 'home',
  state,
  createdAt,
  ...extra,
})

describe('validateRelayView', () => {
  it('読める形なら登録・停止・機能・端末側の停止・合い言葉を返す', () => {
    const v = validateRelayView(
      view({ deviceStopped: true, pairing: { code: 'ABCD2345', expiresAt: '2026-12-18T19:00:00.000Z' } }),
    )
    expect(v).toMatchObject({
      registered: true,
      stopped: false,
      features: { status: true, media: true, search: false },
      deviceStopped: true,
      pairing: { code: 'ABCD2345', expiresAt: Date.parse('2026-12-18T19:00:00.000Z') },
    })
  })
  it('形が違えば null（欄を隠す）', () => {
    expect(validateRelayView(null)).toBeNull()
    expect(validateRelayView({ error: 'phone_relay_disabled' })).toBeNull()
    expect(validateRelayView(view({ features: { status: 'yes' } }))).toBeNull()
  })
  it('知らない動詞・状態の依頼は読み飛ばす', () => {
    const v = validateRelayView(
      view({
        requests: [
          req('aaaaaaaa-1', 'done', '2026-12-18T18:00:00.000Z'),
          req('aaaaaaaa-2', 'weird', '2026-12-18T18:01:00.000Z'),
          { ...req('aaaaaaaa-3', 'done', '2026-12-18T18:02:00.000Z'), verb: 'shell' },
        ],
      }),
    )
    expect(v?.requests.map((r) => r.id)).toEqual(['aaaaaaaa-1'])
  })
})

describe('recent', () => {
  it('最近の依頼 5 件を新しい順に', () => {
    const rs = Array.from({ length: 7 }, (_, i) => ({
      id: `id-0000${i}`,
      verb: 'status' as const,
      origin: 'home' as const,
      state: 'done' as const,
      createdAt: Date.parse('2026-12-18T18:00:00.000Z') + i * 1000,
    }))
    expect(recent(rs).map((r) => r.id)).toEqual(['id-00006', 'id-00005', 'id-00004', 'id-00003', 'id-00002'])
  })
})

describe('requestActions', () => {
  it('確認待ちには許可と取消（例 U5）、ほかには無し', () => {
    expect(requestActions('awaiting')).toEqual(['approve', 'cancel'])
    expect(requestActions('pending')).toEqual([])
    expect(requestActions('done')).toEqual([])
  })
})

describe('checkQuery', () => {
  it('前後の空白を除いて 1〜100 文字・改行なしなら送る', () => {
    expect(checkQuery('  夜に駆ける  ')).toEqual({ ok: true, query: '夜に駆ける' })
    expect(checkQuery('あ'.repeat(100))).toEqual({ ok: true, query: 'あ'.repeat(100) })
  })
  it('空・101 文字・改行入りは送らない（例 U4）', () => {
    const msg = '曲名は 1〜100 文字で、改行なしで入れてください'
    expect(checkQuery('   ')).toEqual({ ok: false, message: msg })
    expect(checkQuery('あ'.repeat(101))).toEqual({ ok: false, message: msg })
    expect(checkQuery('一行目\n二行目')).toEqual({ ok: false, message: msg })
    expect(checkQuery('a\u0007b')).toEqual({ ok: false, message: msg })
  })
})

describe('statusLine', () => {
  it('例 U3 の 1 行', () => {
    expect(
      statusLine({
        battery: 80,
        charging: true,
        powerSave: false,
        volume: { music: 7, max: 15 },
        ringer: 'normal',
        dnd: false,
        screenOn: false,
        locked: false,
        network: 'wifi',
        freeGb: 12.5,
      }),
    ).toBe('電池 80%（充電中）・音量 7/15・通常・Wi-Fi・空き 12.5 GB')
  })
  it('省電力・おやすみモード・ロック中は該当時だけ足す', () => {
    const line = statusLine({
      battery: 15,
      charging: false,
      powerSave: true,
      volume: { music: 0, max: 15 },
      ringer: 'silent',
      dnd: true,
      screenOn: true,
      locked: true,
      network: 'cellular',
      freeGb: 3,
    })
    expect(line).toContain('電池 15%')
    expect(line).not.toContain('充電中')
    expect(line).toContain('省電力')
    expect(line).toContain('おやすみモード')
    expect(line).toContain('ロック中')
    expect(line).toContain('無音')
    expect(line).toContain('モバイル回線')
  })
})

describe('outcomeText', () => {
  it('完了の文', () => {
    expect(outcomeText({ verb: 'media', state: 'done', result: { sent: true, musicActive: true } })).toBe(
      'スマホに送りました（音楽は再生中）',
    )
    expect(outcomeText({ verb: 'media', state: 'done', result: { sent: true, musicActive: false } })).toBe(
      'スマホに送りました（音楽は止まっています）',
    )
    expect(outcomeText({ verb: 'search', state: 'done', result: { notified: true } })).toBe(
      'スマホに YouTube Music の検索を開く通知を出しました',
    )
  })
  it('断られた・期限切れ・結果不明・取消の文', () => {
    expect(outcomeText({ verb: 'media', state: 'refused', reason: 'device_stopped' })).toBe('スマホ側で止まっています')
    expect(outcomeText({ verb: 'search', state: 'refused', reason: 'unsupported' })).toBe(
      'スマホでは実行できませんでした',
    )
    expect(outcomeText({ verb: 'status', state: 'expired' })).toBe(
      'スマホに届きませんでした（つながっていないかもしれません）',
    )
    expect(outcomeText({ verb: 'status', state: 'unknown' })).toBe('スマホから返事がありませんでした（結果不明）')
    expect(outcomeText({ verb: 'status', state: 'cancelled' })).toBe('取り消しました')
  })
  it('まだ終わっていなければ undefined', () => {
    expect(outcomeText({ verb: 'status', state: 'running' })).toBeUndefined()
  })
})

describe('createErrorText・decisionErrorText', () => {
  it('置けなかった時の文', () => {
    expect(createErrorText(409, { error: 'no_device' })).toBe('スマホが登録されていません')
    expect(createErrorText(409, { error: 'stopped' })).toBe('家で止めています')
    expect(createErrorText(409, { error: 'feature_off' })).toBe('この機能は OFF です')
    expect(createErrorText(409, { error: 'busy' })).toBe('前の依頼がまだ終わっていません')
    expect(createErrorText(429, { error: 'too_many' })).toBe('1 時間の回数の上限です')
    expect(createErrorText(400, { error: 'invalid' })).toBe('内容が正しくありません')
    expect(createErrorText(500, null)).toBe('送れませんでした（HTTP 500）')
  })
  it('許可・取消の 409 not_waiting', () => {
    expect(decisionErrorText(409, { error: 'not_waiting' })).toBe('この依頼はもう確認待ちではありません')
    expect(decisionErrorText(502, null)).toBe('送れませんでした（HTTP 502）')
  })
})

// 欄の動き（例 U1・U2・U3・U5・U6）。HTML は home.html の欄と同じ印を使う。
describe('initPhoneRelay（欄）', async () => {
  const { Window } = await import('happy-dom')
  const { readFileSync } = await import('node:fs')
  const { initPhoneRelay } = await import('./phone-relay')
  const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
  const section = /<section id="phone-relay"[\s\S]*?<\/section>/.exec(html)?.[0] ?? ''
  const setup = (
    responses: (path: string, init?: RequestInit) => { status: number; data: Record<string, unknown> | null },
  ) => {
    const win = new Window()
    ;(globalThis as Record<string, unknown>).document = win.document
    win.document.body.innerHTML = section
    const root = win.document.getElementById('phone-relay') as unknown as HTMLElement
    const calls: { path: string; body?: unknown }[] = []
    const call = async (path: string, init?: RequestInit) => {
      calls.push({ path, ...(init?.body ? { body: JSON.parse(String(init.body)) } : {}) })
      return responses(path, init)
    }
    const relay = initPhoneRelay({ call, root, isOpen: () => false, sleep: async () => {}, confirmFn: () => true })
    return { root, calls, relay, q: (s: string) => root.querySelector(s) as HTMLElement }
  }
  it('home.html に欄がある', () => {
    expect(section).toContain('data-relay-list')
  })
  it('例 U1: 503 なら欄を出さない', async () => {
    const { root, relay } = setup(() => ({ status: 503, data: { error: 'phone_relay_disabled' } }))
    await relay.refresh()
    expect(root.hidden).toBe(true)
  })
  it('例 U2・U6: 合い言葉と端末側の停止を出す', async () => {
    const { root, relay, q } = setup(() => ({
      status: 200,
      data: view({
        registered: false,
        deviceStopped: true,
        pairing: { code: 'ABCD2345', expiresAt: '2026-12-18T19:00:00.000Z' },
      }),
    }))
    await relay.refresh()
    expect(root.hidden).toBe(false)
    expect(q('[data-relay-registered]').textContent).toBe('未登録')
    expect(q('[data-relay-pairing]').textContent).toContain('ABCD2345')
    expect(q('[data-relay-device-stopped]').hidden).toBe(false)
    expect(q('[data-relay-device-stopped]').textContent).toBe('スマホ側で止まっています。戻すのはスマホのアプリで')
  })
  it('例 U5: 確認待ちの行に許可・取消があり、許可を送る', async () => {
    const { relay, q, calls } = setup((path) =>
      path === 'phone-relay'
        ? {
            status: 200,
            data: view({
              requests: [
                { ...req('aaaaaaaa-9', 'awaiting', '2026-12-18T18:00:00.000Z'), verb: 'search', origin: 'kohako' },
              ],
            }),
          }
        : { status: 200, data: { status: 'ok' } },
    )
    await relay.refresh()
    const buttons = [...q('[data-relay-list]').querySelectorAll('button')]
    expect(buttons.map((b) => b.textContent)).toEqual(['許可', '取消'])
    buttons[0].click()
    await new Promise((r) => setTimeout(r, 0))
    expect(calls.some((c) => c.path === 'phone-relay/requests/aaaaaaaa-9/approve')).toBe(true)
  })
  it('例 U3: 「状態を見る」で依頼を置き、終わったら 1 行で出す', async () => {
    const { relay, q, calls } = setup((path) => {
      if (path === 'phone-relay') return { status: 200, data: view() }
      if (path === 'phone-relay/requests') return { status: 201, data: { id: 'bbbbbbbb-1', state: 'pending' } }
      return {
        status: 200,
        data: {
          id: 'bbbbbbbb-1',
          verb: 'status',
          state: 'done',
          result: {
            battery: 80,
            charging: true,
            powerSave: false,
            volume: { music: 7, max: 15 },
            ringer: 'normal',
            dnd: false,
            screenOn: false,
            locked: false,
            network: 'wifi',
            freeGb: 12.5,
          },
        },
      }
    })
    await relay.refresh()
    q('[data-relay-action="status"]').click()
    for (let i = 0; i < 10; i++) await new Promise((r) => setTimeout(r, 0))
    expect(calls.find((c) => c.path === 'phone-relay/requests')?.body).toEqual({ verb: 'status', args: {} })
    expect(q('[data-relay-message]').textContent).toBe('電池 80%（充電中）・音量 7/15・通常・Wi-Fi・空き 12.5 GB')
  })
  it('例 U4: 制御文字入りの曲名は送らない（改行は入力欄が除く）', async () => {
    const { relay, q, calls } = setup(() => ({ status: 200, data: view() }))
    await relay.refresh()
    ;(q('[data-relay-query]') as HTMLInputElement).value = '一行目\t二行目'
    q('[data-relay-action="search"]').click()
    await new Promise((r) => setTimeout(r, 0))
    expect(calls.some((c) => c.path === 'phone-relay/requests')).toBe(false)
    expect(q('[data-relay-message]').textContent).toBe('曲名は 1〜100 文字で、改行なしで入れてください')
  })
})

// TD-01: 仕様「登録の結果と見え方」の家の画面の表 H1〜H6。時刻の書き方は差し替えて固定する。
describe('registrationText', () => {
  const NOW = Date.parse('2026-12-19T00:10:00.000Z')
  const fmt = { time: (t: number) => `T${new Date(t).toISOString().slice(11, 19)}`, dateTime: (t: number) => `D${t}` }
  const v = (over: Record<string, unknown>) =>
    validateRelayView(view(over)) as NonNullable<ReturnType<typeof validateRelayView>>
  const REG = '2026-12-19T00:00:00.000Z'
  it('H1: 登録済みで 60 秒以内に端末が来ていればつながっている', () => {
    const r = registrationText(v({ registeredAt: REG, deviceSeenAt: '2026-12-19T00:09:30.000Z' }), NOW, fmt)
    expect(r.label).toBe(`登録済み（D${Date.parse(REG)}）`)
    expect(r.notes).toEqual(['スマホとつながっています'])
  })
  it('H2: 登録済みで最後に来たのが 60 秒より前', () => {
    const r = registrationText(v({ registeredAt: REG, deviceSeenAt: '2026-12-19T00:08:59.000Z' }), NOW, fmt)
    expect(r.notes).toEqual(['スマホから最後に届いたのは T00:08:59 です。アプリで「開始」を押すとつながります'])
  })
  it('H3: 登録済みで端末がまだ来ていない', () => {
    const r = registrationText(v({ registeredAt: REG }), NOW, fmt)
    expect(r.notes).toEqual(['登録後、まだスマホからの接続がありません。アプリで「開始」を押してください'])
  })
  it('H4: 未登録で合い言葉あり', () => {
    const r = registrationText(
      v({ registered: false, pairing: { code: 'ABCD2345', expiresAt: '2026-12-19T00:15:00.000Z' } }),
      NOW,
      fmt,
    )
    expect(r.label).toBe('未登録')
    expect(r.notes).toEqual([
      '合い言葉 ABCD2345（T00:15:00 まで）。スマホのアプリに入れて「この端末を登録」を押してください。届かない時はアプリの表示を見てください',
    ])
  })
  it('H5: 未登録で合い言葉なし', () => {
    const r = registrationText(v({ registered: false }), NOW, fmt)
    expect(r.notes).toEqual(['「スマホを登録」で合い言葉を出してください'])
  })
  it('H6: 最後の登録の試みを結果の文で足す', () => {
    const at = '2026-12-19T00:05:00.000Z'
    const cases: [string, string][] = [
      ['ok', '登録しました'],
      ['pairing_none', '有効な合い言葉がありませんでした。「スマホを登録」で出し直してください'],
      ['pairing_expired', '合い言葉の期限が切れていました。出し直してください'],
      ['pairing_mismatch', '合い言葉が違いました。入れ直してください'],
      ['unauthenticated', 'スマホの鍵を確かめられませんでした。スマホの時計（自動設定）を確かめて登録し直してください'],
      ['invalid', '内容が正しくありませんでした。アプリを更新してください'],
    ]
    for (const [result, text] of cases) {
      const r = registrationText(v({ registered: false, lastRegister: { at, result } }), NOW, fmt)
      expect(r.notes).toEqual(['「スマホを登録」で合い言葉を出してください', `T00:05:00 スマホからの登録: ${text}`])
    }
  })
  it('知らない結果・壊れた時刻は読み飛ばす', () => {
    const r = registrationText(
      v({ registered: false, lastRegister: { at: '2026-12-19T00:05:00.000Z', result: 'boom' }, deviceSeenAt: 'x' }),
      NOW,
      fmt,
    )
    expect(r.notes).toEqual(['「スマホを登録」で合い言葉を出してください'])
  })
})

describe('initPhoneRelay（登録の行・TD-01）', async () => {
  const { Window } = await import('happy-dom')
  const { readFileSync } = await import('node:fs')
  const { initPhoneRelay } = await import('./phone-relay')
  const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
  const section = /<section id="phone-relay"[\s\S]*?<\/section>/.exec(html)?.[0] ?? ''
  it('登録の行の下に、次の操作と最後の登録の試みを出す', async () => {
    const win = new Window()
    ;(globalThis as Record<string, unknown>).document = win.document
    win.document.body.innerHTML = section
    const root = win.document.getElementById('phone-relay') as unknown as HTMLElement
    const relay = initPhoneRelay({
      call: async () => ({
        status: 200,
        data: view({
          registered: false,
          lastRegister: { at: '2026-12-19T00:05:00.000Z', result: 'pairing_expired' },
        }),
      }),
      root,
      isOpen: () => false,
    })
    await relay.refresh()
    const note = root.querySelector('[data-relay-register-note]') as HTMLElement
    expect(note).not.toBeNull()
    expect(note.textContent).toContain('「スマホを登録」で合い言葉を出してください')
    expect(note.textContent).toContain('スマホからの登録: 合い言葉の期限が切れていました。出し直してください')
  })
})
