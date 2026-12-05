import { afterEach, describe, expect, it } from 'vitest'
import {
  ago,
  groupIncidents,
  incidentHash,
  type IncidentRow,
  incidentTime,
  matchesIncident,
  rowLines,
  incidentEnabled,
  fenceStep,
  rowOpenPushes,
  switchCount,
} from './incident'
import { backLabel } from './linknav'
import { incidentTarget, noteLinkElement, parseInline, setIncidentHome, setNoteHome } from './markdown'

// 期待値は現行仕様 vault Projects/kohako-home/incident-board-spec.md の表と例から。

const row = (x: Partial<IncidentRow>): IncidentRow => ({
  id: 'INC-9003',
  title: '見本の遅延',
  lane: 'Mitigating',
  group: 'active',
  severity: 'sev2',
  service: 'sample-api',
  status: 'mitigating',
  ticketStatus: 'mitigating',
  started: null,
  detected: null,
  impactResolved: null,
  resolved: null,
  actionsOpen: null,
  actionsNextDue: null,
  readError: null,
  ...x,
})

describe('URL の # の後', () => {
  it('#incident は一覧、#incident/INC-N は詳細、番号の形でなければ一覧、ほかは閉じる', () => {
    expect(incidentHash('#incident')).toEqual({ open: true })
    expect(incidentHash('#incident/INC-9003')).toEqual({ open: true, id: 'INC-9003' })
    expect(incidentHash('#incident/BOXP-1')).toEqual({ open: true })
    expect(incidentHash('#incidents')).toEqual({ open: false })
    expect(incidentHash('#board')).toEqual({ open: false })
    expect(incidentHash('')).toEqual({ open: false })
  })
})

describe('時刻', () => {
  it('…Z の ISO は日本時間 MM/DD HH:mm、日付だけは MM/DD、ほかの形はそのまま、空は null', () => {
    expect(incidentTime('2026-12-03T23:12:00Z')).toBe('12/04 08:12')
    expect(incidentTime('2026-12-10')).toBe('12/10')
    expect(incidentTime('2026-07-05 01:30')).toBe('2026-07-05 01:30')
    expect(incidentTime(null)).toBeNull()
    expect(incidentTime('')).toBeNull()
  })
  it('経過: 1 時間未満 N 分前、24 時間未満 N 時間 M 分前、それ以上 N 日前', () => {
    expect(ago(34 * 60000)).toBe('34 分前')
    expect(ago(94 * 60000)).toBe('1 時間 34 分前')
    expect(ago(2 * 86400000 + 5000)).toBe('2 日前')
  })
})

describe('一覧の行', () => {
  const now = Date.parse('2026-12-04T00:46:00Z')
  it('対応中: 開始と経過（started が無ければ検知）', () => {
    expect(rowLines(row({ started: '2026-12-03T23:12:00Z' }), now)).toEqual(['開始 12/04 08:12（1 時間 34 分前）'])
    expect(rowLines(row({ detected: '2026-12-03T23:46:00Z' }), now)).toEqual(['検知 12/04 08:46（1 時間 0 分前）'])
    // 古い票の形は経過を付けずにそのまま
    expect(rowLines(row({ started: '2026-07-05 01:30' }), now)).toEqual(['開始 2026-07-05 01:30'])
  })
  it('Follow-up: 影響の解消と再発防止（0 件・無しは出さない）', () => {
    const f = row({ group: 'followup', lane: 'Follow-up', impactResolved: '2026-11-30T01:00:00Z' })
    expect(rowLines({ ...f, actionsOpen: 1, actionsNextDue: '2026-12-10' }, now)).toEqual([
      '影響の解消を確認 11/30 10:00',
      '再発防止 残り 1 件 · 次の期限 12/10',
    ])
    expect(rowLines({ ...f, actionsOpen: 2 }, now)).toEqual(['影響の解消を確認 11/30 10:00', '再発防止 残り 2 件'])
    expect(rowLines({ ...f, actionsOpen: 0, actionsNextDue: '2026-12-10' }, now)).toEqual([
      '影響の解消を確認 11/30 10:00',
    ])
  })
  it('Follow-up: 対応中と同じ開始（検知）と経過に加えて、影響の解消と再発防止', () => {
    const f = row({
      group: 'followup',
      lane: 'Follow-up',
      started: '2026-12-03T23:12:00Z',
      impactResolved: '2026-11-30T01:00:00Z',
      actionsOpen: 1,
    })
    expect(rowLines(f, now)).toEqual([
      '開始 12/04 08:12（1 時間 34 分前）',
      '影響の解消を確認 11/30 10:00',
      '再発防止 残り 1 件',
    ])
    expect(rowLines({ ...f, started: null, detected: '2026-12-03T23:46:00Z' }, now)[0]).toBe(
      '検知 12/04 08:46（1 時間 0 分前）',
    )
  })
  it('切替を出すのは、一覧が正常に返った時か、設定済みで一時的に読めない時（incidents_unavailable）だけ', () => {
    expect(incidentEnabled(200, { state: 'ok', items: [] })).toBe(true)
    expect(incidentEnabled(503, { error: 'incidents_unavailable' })).toBe(true)
    expect(incidentEnabled(503, { error: 'incidents_disabled' })).toBe(false)
    expect(incidentEnabled(403, { error: 'forbidden' })).toBe(false)
    expect(incidentEnabled(404, { error: 'not_found' })).toBe(false)
    expect(incidentEnabled(401, null)).toBe(false)
    expect(incidentEnabled(200, { error: 'x' })).toBe(false)
    expect(incidentEnabled(0, null)).toBe(false)
  })
  it('コードブロック: ``` と ~~~、閉じは同じ文字で同じ長さ以上', () => {
    const inside = (lines: string[]) => {
      let f: string | null = null
      return lines.map((l) => {
        const was = f
        f = fenceStep(f, l)
        return was !== null || f !== null
      })
    }
    expect(inside(['a', '~~~', '## x', '```', '~~~', 'b'])).toEqual([false, true, true, true, true, false])
    expect(inside(['````', '```', 'x', '````', 'y'])).toEqual([true, true, true, true, false])
  })
  it('Resolved: 解決', () => {
    expect(rowLines(row({ group: 'resolved', resolved: '2026-11-28T03:00:00Z' }), now)).toEqual(['解決 11/28 12:00'])
    expect(rowLines(row({ group: 'resolved' }), now)).toEqual([])
  })
})

describe('まとまり・件数・検索', () => {
  const items = [
    row({ id: 'INC-9003' }),
    row({ id: 'INC-9002', group: 'followup', service: 'sample-web', title: '見本の停止' }),
    row({ id: 'INC-9001', group: 'resolved' }),
    row({ id: 'INC-9004', group: 'resolved' }),
    row({ id: 'INC-9005', group: 'resolved' }),
  ]
  it('対応中 → Follow-up → Resolved、中は渡された順', () => {
    expect(groupIncidents(items).map((g) => [g.group, g.label, g.items.map((x) => x.id)])).toEqual([
      ['active', '対応中', ['INC-9003']],
      ['followup', 'Follow-up', ['INC-9002']],
      ['resolved', 'Resolved', ['INC-9001', 'INC-9004', 'INC-9005']],
    ])
  })
  it('切替の数字: 対応中の件数、0 は灰色、未取得は出さない', () => {
    expect(switchCount(1)).toEqual({ text: '1', zero: false })
    expect(switchCount(0)).toEqual({ text: '0', zero: true })
    expect(switchCount(null)).toEqual({ text: '', zero: false })
  })
  it('検索は題名・番号・サービスの部分一致（大文字小文字を区別しない）', () => {
    expect(matchesIncident(items[1], '停止')).toBe(true)
    expect(matchesIncident(items[1], 'inc-9002')).toBe(true)
    expect(matchesIncident(items[1], 'SAMPLE-WEB')).toBe(true)
    expect(matchesIncident(items[1], 'sample-api')).toBe(false)
    expect(matchesIncident(items[1], '')).toBe(true)
  })
})

describe('戻り方', () => {
  it('障害の詳細から押したリンクの ‹ は INC-N へ戻る、スマホの一覧から開いた時は 一覧へ戻る', () => {
    expect(backLabel({ kind: 'incident', id: 'INC-9003' })).toBe('INC-9003 へ戻る')
    expect(backLabel({ kind: 'incidents' })).toBe('一覧へ戻る')
  })
  it('一覧の行から開く時に積むのはスマホ（幅 720px 以下）だけ', () => {
    expect(rowOpenPushes(390)).toBe(true)
    expect(rowOpenPushes(720)).toBe(true)
    expect(rowOpenPushes(721)).toBe(false)
    expect(rowOpenPushes(1440)).toBe(false)
  })
})

describe('リンクの行き先', () => {
  afterEach(() => {
    setIncidentHome(false)
    setNoteHome(false)
  })
  it('障害の票と盤のパスは #incident、ほかの Incidents は対象外', () => {
    expect(incidentTarget('Incidents/Tickets/INC-12')).toBe('#incident/INC-12')
    expect(incidentTarget('Incidents/Tickets/INC-12.md')).toBe('#incident/INC-12')
    expect(incidentTarget('Incidents/Incident Board.md')).toBe('#incident')
    expect(incidentTarget('Incidents/Incident Board')).toBe('#incident')
    expect(incidentTarget('Incidents/Runbooks/x.md')).toBeUndefined()
    expect(incidentTarget('Incidents/Synthetic/SYN-1.md')).toBeUndefined()
  })
  it('本文の INC-N は Incidents/Tickets/INC-N.md へのリンク。前後が英数字ならリンクにしない', () => {
    const a = parseInline('INC-12 を起票しました')
    expect(a[0]).toMatchObject({ type: 'note', path: 'Incidents/Tickets/INC-12.md' })
    expect(parseInline('SINC-1 と INC-1x')).toEqual([{ type: 'text', text: 'SINC-1 と INC-1x' }])
    expect(parseInline('[[INC-3]]')[0]).toMatchObject({ type: 'note', path: 'Incidents/Tickets/INC-3.md' })
  })
  it('本文に直接書いた拡張子なしの票パスと、空白を含む障害の盤のパスもリンク', () => {
    expect(parseInline('Incidents/Tickets/INC-12 を見る')[0]).toMatchObject({
      type: 'note',
      path: 'Incidents/Tickets/INC-12.md',
    })
    expect(parseInline('Incidents/Incident Board.md を見る')[0]).toMatchObject({
      type: 'note',
      path: 'Incidents/Incident Board.md',
    })
    expect(parseInline('Incidents/Tickets/INC-12.md')[0]).toMatchObject({ path: 'Incidents/Tickets/INC-12.md' })
    expect(parseInline('xIncidents/Tickets/INC-1')[0]).toMatchObject({ type: 'text' })
    // 入れ子のパスは票の短縮形にせず、パス全体を通常のノートとして開く
    expect(parseInline('Incidents/Tickets/INC-12/child.md を見る')[0]).toMatchObject({
      type: 'note',
      path: 'Incidents/Tickets/INC-12/child.md',
    })
    // 拡張子なしの盤・文末の半角ピリオド
    expect(parseInline('Incidents/Incident Board を見る')[0]).toMatchObject({
      type: 'note',
      path: 'Incidents/Incident Board.md',
    })
    expect(parseInline('Incidents/Tickets/INC-12. 次へ')[0]).toMatchObject({
      type: 'note',
      path: 'Incidents/Tickets/INC-12.md',
    })
  })
  it('Incident Board が使える時は #incident/INC-N、使えずノートが使える時はノートのプレビュー', () => {
    type E = { className: string; href: string; children: E[]; [k: string]: unknown }
    const make = (): E => ({
      className: '',
      href: '',
      title: '',
      textContent: '',
      children: [],
      append(...c: E[]) {
        this.children.push(...c)
      },
      replaceChildren(...c: E[]) {
        this.children = c
      },
    })
    const doc = { createElement: make } as unknown as Document
    const homeHref = (w: unknown) => (w as E).children.find((c) => c.className.includes('home-link'))?.href
    setNoteHome(true)
    setIncidentHome(true)
    expect(homeHref(noteLinkElement(doc, 'Incidents/Tickets/INC-12.md', 'INC-12'))).toBe('#incident/INC-12')
    setIncidentHome(false)
    expect(homeHref(noteLinkElement(doc, 'Incidents/Tickets/INC-12.md', 'INC-12'))).toBe(
      '#note/Incidents%2FTickets%2FINC-12.md',
    )
  })
})
