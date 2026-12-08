import { describe, expect, it, vi } from 'vitest'
import { APPROVAL_COMMAND_MAX, type Approval, createHermes } from './hermes.js'

// BOXP-1144 段 3（vault note-consult-spec.md）: 門（pre_tool_call の approve）の確認文は Hermes の pending_controls の
// description に入る（command は「<write_file> (plugin approval rule)」）。相談の欄に全文を出すため、改行を残した全文を detail で渡す。
const DESC = 'ノートを作ります: Projects/x/new.md\n\n# 要点\n- 一つ目'
function hermesWith(description: string) {
  const bodies = [
    {
      status: 'waiting_for_approval',
      pending_controls: [
        {
          kind: 'approval',
          prompt_id: 'p1',
          execution_generation: 2,
          command: '<write_file> (plugin approval rule)',
          description,
          choices: ['once', 'deny', 'session'],
        },
      ],
    },
    { status: 'completed', output: 'ok' },
  ]
  const fetcher = vi.fn<typeof fetch>(async () => new Response(JSON.stringify(bodies.shift() ?? {})))
  return createHermes({ url: 'http://hermes', key: 'key', fetch: fetcher, sleep: async () => {} })
}
describe('承認の求めの description の全文（detail）', () => {
  it('改行を残した全文を detail に入れ、description は今までどおり 160 字の 1 行', async () => {
    const seen: (Approval | null)[] = []
    await hermesWith(DESC).watch('run1', (_id, a) => seen.push(a))
    expect(seen[0]).toMatchObject({
      requestId: 'p1',
      generation: 2,
      command: '<write_file> (plugin approval rule)',
      detail: DESC,
      detailTruncated: false,
      description: DESC.replace(/\n/g, ' '),
      choices: ['once', 'deny'],
    })
    expect(seen.at(-1)).toBeNull()
  })
  it('長すぎる description は切って印を付ける（相談は印があれば出さずに断る）', async () => {
    const seen: (Approval | null)[] = []
    await hermesWith('あ'.repeat(APPROVAL_COMMAND_MAX + 1)).watch('run1', (_id, a) => seen.push(a))
    expect(seen[0]?.detail).toHaveLength(APPROVAL_COMMAND_MAX)
    expect(seen[0]?.detailTruncated).toBe(true)
  })
})
