import { describe, expect, it } from 'vitest'
import {
  formatPercent,
  miniLabelOf,
  formatPool,
  formatTasks,
  gaugeOf,
  taskBadgeOf,
  relativeTime,
  summaryLine,
  upstreamUnavailable,
  type Pool,
  type Status,
} from './status'
const pool: Pool = {
  id: 'claude_shared',
  label: 'Claude',
  windows: [
    {
      name: 'shared_5h',
      label: '5時間',
      state: 'not_provided',
      usedPercent: null,
      resetsAt: null,
      observedAt: null,
      status: null,
    },
  ],
}
it('shows unavailable numbers as a dash rather than zero', () => {
  expect(formatPool(pool)).toContain('—')
  expect(formatPool(pool)).not.toContain('0%')
})
it('shows task totals, breakdown and incomplete lower bound', () => {
  const tasks = {
    state: 'ok',
    inProgress: {
      total: 3,
      complete: false,
      byAgent: [
        { agent: 'a', count: 2 },
        { agent: 'b', count: 1 },
      ],
      conflicts: ['BOXP-1'],
    },
  }
  expect(tasks.inProgress.byAgent.reduce((n, x) => n + x.count, 0)).toBe(tasks.inProgress.total)
  expect(formatTasks(tasks)).toContain('3件以上（全件は不明）')
  expect(formatTasks(tasks)).toContain('件数に不整合あり')
})
it('formats relative reset and summary', () => {
  expect(relativeTime('2026-11-13T00:00:00Z', Date.parse('2026-11-11T00:00:00Z'))).toBe('あと2日')
  expect(
    summaryLine({
      schema: '',
      generatedAt: '',
      quota: { state: 'ok', pools: [pool] },
      tasks: { state: 'unavailable', inProgress: { total: 0, complete: false, byAgent: [], conflicts: [] } },
    } as Status),
  ).toContain('Claude 不明')
})
it('marks a stale top window in the summary and never shows 0 for unavailable tasks', () => {
  const stale: Pool = {
    id: 'claude_shared',
    label: 'Claude共有（Opus/Fable）',
    windows: [
      {
        name: 'shared_7d',
        label: '7日',
        state: 'stale',
        usedPercent: 67,
        resetsAt: null,
        observedAt: null,
        status: 'allowed',
      },
    ],
  }
  const s = summaryLine({
    schema: '',
    generatedAt: '',
    quota: { state: 'ok', pools: [stale] },
    tasks: { state: 'unavailable', inProgress: { total: null, complete: false, byAgent: [], conflicts: [] } },
  } as Status)
  expect(s).toContain('Claude 67%（古い）')
  expect(s).toContain('Antigravity 不明')
  expect(s).toContain('進行中 不明')
  expect(s).not.toMatch(/進行中 0件/)
})
it('treats a 200 response with an unavailable upstream as a reason to back off', () => {
  const tasks = (state: string) => ({ state, inProgress: { total: null, complete: false, byAgent: [], conflicts: [] } })
  const s = (q: string, b: string) =>
    ({ schema: 'kohako-home-status/v1', generatedAt: '', quota: { state: q, pools: [] }, tasks: tasks(b) }) as Status
  expect(upstreamUnavailable(s('unavailable', 'ok'))).toBe(true)
  expect(upstreamUnavailable(s('ok', 'unavailable'))).toBe(true)
  expect(upstreamUnavailable(s('ok', 'ok'))).toBe(false)
  expect(upstreamUnavailable(s('stale', 'ok'))).toBe(false)
})

it('models gauges without inventing zero and picks the highest observed window', () => {
  expect(gaugeOf(pool).percent).toBeNull()
  const w = pool.windows[0]
  const g = gaugeOf({
    ...pool,
    windows: [
      { ...w, state: 'ok', usedPercent: 25 },
      { ...w, label: '7日', state: 'stale', usedPercent: 69 },
      { ...w, state: 'unavailable', usedPercent: 90 },
    ],
  })
  expect(g).toMatchObject({ percent: 69, label: '7日', stateText: '古い', cls: 'stale' })
})
it('models incomplete and unavailable task totals', () => {
  const tasks = { state: 'ok', inProgress: { total: 2, complete: false, byAgent: [], conflicts: ['x'] } }
  expect(taskBadgeOf(tasks)).toMatchObject({ total: 2, suffix: '以上', stateText: '件数に不整合あり' })
  expect(taskBadgeOf({ ...tasks, state: 'unavailable' }).total).toBeNull()
})
it('formats used percent without float noise and never invents zero for missing values (BOXP-551)', () => {
  expect(formatPercent(0.07 * 100)).toBe('7%')
  expect(formatPercent(7.000000000000001)).toBe('7%')
  expect(formatPercent(12.5)).toBe('12.5%')
  expect(formatPercent(33.333333333333336)).toBe('33.3%')
  expect(formatPercent(0)).toBe('0%')
  expect(formatPercent(100)).toBe('100%')
  expect(formatPercent(null)).toBe('—')
  expect(formatPercent(undefined)).toBe('—')
  expect(formatPercent(Number.NaN)).toBe('—')
  const fable: Pool = {
    id: 'claude_fable',
    label: 'Fable専用上限',
    windows: [
      {
        name: 'fable_7d',
        label: '7日',
        state: 'ok',
        usedPercent: 0.07 * 100,
        resetsAt: null,
        observedAt: null,
        status: 'allowed',
      },
    ],
  }
  expect(formatPool(fable)).toBe('Fable専用上限 7日 7%・残り 93%（正常）')
  expect(gaugeOf(fable).percent).toBe(0.07 * 100)
  const expired: Pool = { ...fable, windows: [{ ...fable.windows[0], state: 'expired', usedPercent: null }] }
  expect(formatPool(expired)).toBe('Fable専用上限 7日 —（リセット後未観測）')
  expect(gaugeOf(expired).percent).toBeNull()
})

it('shows the highest Antigravity group in the summary instead of only the Gemini group', () => {
  const w = (name: string, usedPercent: number | null, state: string) => ({
    name,
    label: name,
    state,
    usedPercent,
    resetsAt: null,
    observedAt: null,
    status: null,
  })
  const s = summaryLine({
    schema: '',
    generatedAt: '',
    quota: {
      state: 'ok',
      pools: [
        { id: 'antigravity_gemini', label: 'Gemini', windows: [w('gemini_5h', 10, 'ok'), w('gemini_7d', 20, 'ok')] },
        { id: 'antigravity_claude_gpt', label: 'Claude/GPT', windows: [w('claude_gpt_5h', 100, 'exhausted')] },
        { id: 'antigravity_argon', label: 'Argon', windows: [w('argon_7d', null, 'not_provided')] },
      ],
    },
    tasks: { state: 'unavailable', inProgress: { total: null, complete: false, byAgent: [], conflicts: [] } },
  } as Status)
  expect(s).toContain('Antigravity 100%')
  expect(s).not.toContain('Antigravity 20%')
})

describe('miniLabelOf (BOXP-504 TD-02)', () => {
  const pool = (id: string, label: string) => ({ id, label, windows: [] })
  it('Antigravity 群は見出しにまとめ、帯には群名だけを出す', () => {
    expect(miniLabelOf(pool('antigravity_gemini', 'Antigravity Gemini群'))).toEqual({
      group: 'Antigravity',
      name: 'Gemini群',
    })
    expect(miniLabelOf(pool('antigravity_claude_gpt', 'Antigravity Claude/GPT群'))).toEqual({
      group: 'Antigravity',
      name: 'Claude/GPT群',
    })
    expect(miniLabelOf(pool('antigravity_argon', 'Antigravity Argon'))).toEqual({ group: 'Antigravity', name: 'Argon' })
  })
  it('Fable 専用枠とその他の枠', () => {
    expect(miniLabelOf(pool('claude_fable', 'Fable専用上限'))).toEqual({ group: '', name: 'Fable専用' })
    expect(miniLabelOf(pool('other', '別の枠'))).toEqual({ group: '', name: '別の枠' })
  })
})

describe('Grok の共有の週間枠と残り（BOXP-1415）', () => {
  const grok = (usedPercent: number | null, state: string): Pool => ({
    id: 'grok_shared',
    label: 'Grok共有（Build/動画/チャット）',
    windows: [{ name: 'grok_7d', label: '7日', state, usedPercent, resetsAt: null, observedAt: null, status: null }],
  })
  const summary = (pool: Pool) =>
    summaryLine({
      schema: '',
      generatedAt: '',
      quota: { state: 'ok', pools: [pool] },
      tasks: { state: 'unavailable', inProgress: { total: null, complete: false, byAgent: [], conflicts: [] } },
    } as Status)
  it('要約と小さな帯に出し、不明は 0% にしない', () => {
    expect(summary(grok(79, 'ok'))).toContain('Grok 79%')
    expect(summary(grok(null, 'unobserved'))).toContain('Grok 不明')
    expect(miniLabelOf(grok(79, 'ok'))).toEqual({ group: '', name: 'Grok共有' })
  })
  it('詳細に残りを出し、分からない窓とリセット後の窓には出さない', () => {
    expect(formatPool(grok(79, 'ok'))).toContain('7日 79%・残り 21%（正常）')
    expect(formatPool(grok(100, 'exhausted'))).toContain('7日 100%・残り 0%（上限到達）')
    expect(formatPool(grok(null, 'unobserved'))).toContain('7日 —（不明）')
    expect(formatPool(grok(79, 'expired'))).not.toContain('残り')
  })
})
