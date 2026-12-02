import { expect, it } from 'vitest'
import { ago, cardOf, dollImage, dollsKey, dollsView, ticketLink, type DollGroup } from './dolls'
// 期待値は現行仕様 Projects/kohako-home/model-dolls-home-spec.md の 2〜5 章から。
const doll = (key: string, n = 1, plainLabel: string | null = null): DollGroup => ({
  key,
  name: `${key}の人形`,
  version: 1,
  model: key === 'plain' ? null : `m-${key}`,
  plainLabel,
  tickets: Array.from({ length: n }, (_, i) => ({ id: `BOXP-${i + 1}`, assignee: `a-${key}`, model: `m-${key}` })),
})
const status = (dolls: DollGroup[], state = 'ok') => ({ tasks: { state, dolls } })
it('状態: 確認中・作業中・作業なし・古い情報・確認できない（3 章）', () => {
  expect(dollsView(null, false, 'pc')).toMatchObject({ state: 'loading', shown: [] })
  expect(dollsView(status([doll('opus')]), false, 'pc')).toMatchObject({ state: 'working', more: 0 })
  expect(dollsView(status([]), false, 'pc')).toMatchObject({ state: 'none', shown: [] })
  expect(dollsView(status([doll('opus')]), true, 'pc')).toMatchObject({ state: 'stale', shown: [{ key: 'opus' }] })
  expect(dollsView(status([]), true, 'pc')).toMatchObject({ state: 'stale', shown: [] })
  expect(dollsView(null, true, 'pc')).toMatchObject({ state: 'unavailable', shown: [] })
  expect(dollsView(status([], 'unavailable'), false, 'pc')).toMatchObject({ state: 'unavailable', shown: [] })
})
it('PC・横画面は 5 体、スマホ縦は 3 体まで、残りは +N（D5）', () => {
  const six = ['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna'].map((k) => doll(k))
  expect(dollsView(status(six), false, 'pc')).toMatchObject({ more: 1 })
  expect(dollsView(status(six), false, 'pc').shown.map((d) => d.key)).toEqual([
    'fable',
    'opus',
    'sonnet',
    'terra',
    'sol',
  ])
  expect(dollsView(status(six), false, 'landscape').shown).toHaveLength(5)
  expect(dollsView(status(six), false, 'portrait')).toMatchObject({ more: 3 })
  expect(dollsView(status(six.slice(0, 3)), false, 'portrait')).toMatchObject({ more: 0 })
  expect(dollsView(status(six.slice(0, 5)), false, 'pc')).toMatchObject({ more: 0 })
})
it('絵は家の中の決まった場所だけを指し、形の違う鍵は無地にする（D3）', () => {
  // D7・D8: 机で作業する版 2。版 1 は配備の切り替わり中のために残す。ファイル名の 8 桁は絵の中身の sha256 先頭 8 桁（BOXP-793 TD-01）。
  const plain = './kohako/dolls/plain-v2.0e5478a5.webp'
  expect(dollImage('opus', 2)).toBe('./kohako/dolls/opus-v2.4bc2d29b.webp')
  expect(dollImage('opus', 1)).toBe('./kohako/dolls/opus-v1.3b456974.webp')
  expect(dollImage('plain', 2)).toBe(plain)
  expect(dollImage('../x', 2)).toBe(plain)
  expect(dollImage('newfamily', 2)).toBe(plain)
  expect(dollImage('opus', 3)).toBe(plain)
  expect(dollImage('opus', 0)).toBe(plain)
})
it('絵のファイル名の 8 桁は置いてある絵の中身の sha256 先頭 8 桁と一致し、?h= は付けない（D8, BOXP-793 TD-01）', async () => {
  // 絵の中身か版が変わるとファイル名（URL のパス）が変わるので、保存済みの旧い絵が出ない。差し替えて名前と表を直し忘れるとここで落ちる。
  const { readFileSync } = await import('node:fs')
  const { createHash } = await import('node:crypto')
  for (const key of ['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna', 'astra', 'neon', 'plain'])
    for (const v of [1, 2]) {
      const url = dollImage(key, v)
      expect(url).toMatch(new RegExp(`^\\./kohako/dolls/${key}-v${v}\\.[0-9a-f]{8}\\.webp$`))
      const h = createHash('sha256')
        .update(readFileSync(new URL(`../../public${url.slice(1)}`, import.meta.url)))
        .digest('hex')
        .slice(0, 8)
      expect(url).toBe(`./kohako/dolls/${key}-v${v}.${h}.webp`)
    }
})
it('何分前の記録か（T4）', () => {
  const now = Date.parse('2026-11-28T11:00:00Z')
  expect(ago('2026-11-28T10:59:40Z', now)).toBe('1分以内')
  expect(ago('2026-11-28T10:30:00Z', now)).toBe('30分前')
  expect(ago('2026-11-28T08:00:00Z', now)).toBe('3時間前')
  expect(ago('2026-11-25T11:00:00Z', now)).toBe('3日前')
  expect(ago(null, now)).toBe('時刻不明')
  expect(ago('bad', now)).toBe('時刻不明')
})
it('カードの中身: 担当名と実行モデル（見込み）を分け、状況は有るものだけ（T4）', () => {
  const now = Date.parse('2026-11-28T11:00:00Z')
  const d = doll('opus')
  const c = cardOf(
    d,
    d.tickets[0],
    {
      state: 'ok',
      fetchedAt: '2026-11-28T10:59:00Z',
      item: {
        id: 'BOXP-1',
        title: '人形を置く',
        assignee: 'claude-opus',
        status: 'in-progress',
        ticketUpdatedAt: '2026-11-28T10:00:00Z',
        latestNoteAt: '2026-11-28T10:50:00Z',
        latestNoteSource: 'claude-opus',
        progress: '<b>実装中</b>',
        blocker: null,
        decision: '本人の判断待ち',
        readError: null,
      },
    },
    now,
  )
  expect(c).toEqual({
    name: 'opusの人形',
    state: '作業中',
    assignee: '担当 a-opus',
    model: '実行モデル（見込み） m-opus',
    ticket: 'BOXP-1 人形を置く',
    noteHead: '最新の記録 10分前・claude-opus',
    noteBody: '<b>実装中</b>',
    situation: ['判断: 本人の判断待ち'],
    fresh: '取得 1分前',
  })
  const p = doll('plain', 1, 'モデル未確認')
  const none = cardOf(
    p,
    p.tickets[0],
    {
      state: 'ok',
      fetchedAt: '2026-11-28T10:59:00Z',
      item: {
        id: 'BOXP-1',
        title: null,
        assignee: 'x',
        status: null,
        ticketUpdatedAt: null,
        latestNoteAt: null,
        latestNoteSource: null,
        progress: null,
        blocker: '止まり',
        decision: null,
        readError: null,
      },
    },
    now,
  )
  expect(none).toMatchObject({
    model: '実行モデル モデル未確認',
    ticket: 'BOXP-1',
    noteHead: '最新の記録はありません',
    noteBody: '',
    situation: ['止まり: 止まり'],
  })
  expect(cardOf(d, d.tickets[0], null, now)).toMatchObject({
    noteHead: '記録を取得中',
    noteBody: '',
    situation: [],
    fresh: '',
  })
  expect(cardOf(d, d.tickets[0], 'error', now)).toMatchObject({ noteHead: '記録を取得できません', fresh: '' })
})
it('並びの鍵: 件数が同じでも票が入れ替われば作り直す（古い票の ID で開かない）', () => {
  const a = dollsView(status([doll('opus', 2)]), false, 'pc')
  const swapped = doll('opus', 2)
  swapped.tickets = [{ ...swapped.tickets[0], id: 'BOXP-9' }, swapped.tickets[1]]
  expect(dollsKey(dollsView(status([swapped]), false, 'pc'))).not.toBe(dollsKey(a))
  expect(dollsKey(dollsView(status([doll('opus', 2)]), false, 'pc'))).toBe(dollsKey(a))
})

it('カードに非公式の添え書きを出さない (BOXP-766 TD-02)', () => {
  const d = doll('opus', 1)
  const c = cardOf(d, d.tickets[0], null, Date.parse('2026-11-28T11:00:00Z'))
  expect(JSON.stringify(c)).not.toContain('非公式')
})

it('家に置く絵は 9 体とも版 1・版 2 がそろっている（D7・D8）', async () => {
  const { existsSync, readdirSync } = await import('node:fs')
  for (const key of ['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna', 'astra', 'neon', 'plain'])
    for (const v of [1, 2])
      expect(existsSync(new URL(`../../public${dollImage(key, v).slice(1)}`, import.meta.url))).toBe(true)
  // 旧い名前（8 桁の無いもの）は置かない（D8）。
  const names = readdirSync(new URL('../../public/kohako/dolls/', import.meta.url))
  // BOXP-912 W3: 休憩姿の絵 9 枚（<鍵>-rest1.<8桁>.webp）を足して 27 枚。
  expect(names.filter((n) => !/^[a-z]+-(?:v[12]|rest1)\.[0-9a-f]{8}\.webp$/.test(n))).toEqual([])
  expect(names).toHaveLength(27)
})

it('配備前から開いている頁の旧い名前は、nginx で現行の絵に付け替えて 404 にしない（D8, BOXP-793 TD-01）', async () => {
  // 旧い頁は <鍵>-v<版>.webp（?h= 付きを含む）を読む。nginx の表が 18 枚の現行ファイル名と一致していること。
  const { readFileSync } = await import('node:fs')
  const conf = readFileSync(new URL('../../../nginx.conf', import.meta.url), 'utf8')
  const table = Object.fromEntries(
    [...conf.matchAll(/^\s*\/kohako\/kohako\/dolls\/([a-z]+-v[12])\.webp ([^;\s]+);$/gm)].map((m) => [m[1], m[2]]),
  )
  const expected: Record<string, string> = {}
  for (const key of ['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna', 'astra', 'neon', 'plain'])
    for (const v of [1, 2]) expected[`${key}-v${v}`] = dollImage(key, v).replace('./kohako/dolls/', '')
  expect(table).toEqual(expected)
  expect(conf).toContain(
    'location ~ ^/kohako/kohako/dolls/[a-z]+-v[0-9]+\\.webp$ { try_files /kohako/kohako/dolls/$kohako_doll_current =404; }',
  )
})

it('Obsidianで開く: 選んだ票の詳細が取れた時だけ、BOXP vault の票を開くリンク（T7, BOXP-766 TD-04）', () => {
  const ok = (id: string) => ({
    state: 'ok' as const,
    fetchedAt: '2026-11-28T00:00:00Z',
    item: { id } as unknown as import('./dolls').TicketDetail,
  })
  expect(ticketLink('BOXP-766', ok('BOXP-766'))).toEqual({
    id: 'BOXP-766',
    href: 'obsidian://open?vault=BOXP&file=Tickets%2FBOXP-766.md',
  })
  expect(ticketLink('BOXP-1', ok('BOXP-1'))?.href).toBe('obsidian://open?vault=BOXP&file=Tickets%2FBOXP-1.md')
  // 取得中・失敗・別の票の結果（切り替え直後）では出さない
  expect(ticketLink('BOXP-762', null)).toBeNull()
  expect(ticketLink('BOXP-762', 'error')).toBeNull()
  expect(ticketLink('BOXP-762', ok('BOXP-766'))).toBeNull()
  // 不正な番号では出さない
  for (const bad of ['BOXP-07', 'BOXP-0', 'BOXP-1234567', 'BOXP-1/../x', '../Boards', 'boxp-1', 'BOXP-1 ', ''])
    expect(ticketLink(bad, ok(bad))).toBeNull()
})

// BOXP-912: Waiting の票の休憩姿の人形（仕様 8 章 W1〜W8）。
const rest = (key: string, n = 1): DollGroup => ({ ...doll(key, n), pose: 'rest' })
const both = (dolls: DollGroup[], restingDolls: DollGroup[], complete = true) => ({
  tasks: { state: 'ok', dolls, restingDolls, waiting: { total: restingDolls.length, complete } },
})
it('休憩姿の人形は作業中の人形の後に並び、両方 0 の時だけ作業なし（W5・W8）', () => {
  expect(dollsView(both([], [rest('opus')]), false, 'pc')).toMatchObject({
    state: 'working',
    shown: [{ key: 'opus', pose: 'rest' }],
  })
  const v = dollsView(both([doll('opus')], [rest('opus', 2)]), false, 'pc')
  // 同じモデルが両方にいる時は 2 体を別々に置く（W4）
  expect(v.shown.map((d) => [d.key, d.pose ?? 'work', d.tickets.length])).toEqual([
    ['opus', 'work', 1],
    ['opus', 'rest', 2],
  ])
  expect(dollsView(both([], []), false, 'pc')).toMatchObject({ state: 'none', shown: [] })
  expect(dollsView(both([], [rest('opus')]), true, 'pc')).toMatchObject({ state: 'stale', shown: [{ pose: 'rest' }] })
  // 古い BFF（restingDolls が無い）では休憩姿を出さない
  expect(dollsView(status([doll('opus')]), false, 'pc').shown).toHaveLength(1)
})
it('一度に見せる数は作業中と休憩中を合わせて数え、超えた分は +N（W5）', () => {
  const working = ['fable', 'opus', 'sonnet', 'terra'].map((k) => doll(k))
  const resting = ['opus', 'fable', 'terra'].map((k) => rest(k))
  const pc = dollsView(both(working, resting), false, 'pc')
  expect(pc.shown.map((d) => `${d.key}:${d.pose ?? 'work'}`)).toEqual([
    'fable:work',
    'opus:work',
    'sonnet:work',
    'terra:work',
    'opus:rest',
  ])
  expect(pc.more).toBe(2)
  expect(dollsView(both([doll('opus')], resting), false, 'portrait')).toMatchObject({ more: 1 })
})
it('休憩姿の絵は <鍵>-rest1 で、絵の無い鍵・版は無地の休憩姿（W3）', () => {
  expect(dollImage('opus', 1, 'rest')).toMatch(/^\.\/kohako\/dolls\/opus-rest1\.[0-9a-f]{8}\.webp$/)
  const plainRest = dollImage('plain', 1, 'rest')
  expect(plainRest).toMatch(/^\.\/kohako\/dolls\/plain-rest1\.[0-9a-f]{8}\.webp$/)
  expect(dollImage('newfamily', 1, 'rest')).toBe(plainRest)
  expect(dollImage('../x', 1, 'rest')).toBe(plainRest)
  expect(dollImage('opus', 2, 'rest')).toBe(plainRest)
  // 作業中の絵は変えない
  expect(dollImage('opus', 2)).toBe('./kohako/dolls/opus-v2.4bc2d29b.webp')
})
it('休憩姿の絵は 9 体そろい、ファイル名の 8 桁は中身の sha256 先頭 8 桁（W3・D8）', async () => {
  const { readFileSync } = await import('node:fs')
  const { createHash } = await import('node:crypto')
  for (const key of ['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna', 'astra', 'neon', 'plain']) {
    const url = dollImage(key, 1, 'rest')
    expect(url).toMatch(new RegExp(`^\\./kohako/dolls/${key}-rest1\\.[0-9a-f]{8}\\.webp$`))
    const h = createHash('sha256')
      .update(readFileSync(new URL(`../../public${url.slice(1)}`, import.meta.url)))
      .digest('hex')
      .slice(0, 8)
    expect(url).toBe(`./kohako/dolls/${key}-rest1.${h}.webp`)
  }
})
it('カードに作業中か休憩中（自動再開待ち）かを書く（W6）', () => {
  const now = Date.parse('2026-12-02T00:00:00Z')
  const w = doll('opus'),
    r = rest('opus')
  expect(cardOf(w, w.tickets[0], null, now).state).toBe('作業中')
  expect(cardOf(r, r.tickets[0], null, now).state).toBe('休憩中・自動再開待ち（時刻か他の票の完了で runner が再開）')
  expect(cardOf(r, r.tickets[0], null, now).name).toBe('opusの人形')
})
it('並びの鍵は休憩姿かどうかも含める（W4）', () => {
  expect(dollsKey(dollsView(both([doll('opus')], []), false, 'pc'))).not.toBe(
    dollsKey(dollsView(both([], [rest('opus')]), false, 'pc')),
  )
})
