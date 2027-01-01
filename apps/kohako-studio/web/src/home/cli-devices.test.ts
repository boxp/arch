// BOXP-1557: 設定の「登録した端末」の欄。期待値は vault Projects/is01/kohako-cui-trusted-device.md の決まり 16〜17 と例から取る。
import { readFileSync } from 'node:fs'
import { Window } from 'happy-dom'
import { describe, expect, it } from 'vitest'
import { initCliDevices } from './cli-devices'

const IS01 = {
  id: '0123456789abcdef',
  name: 'IS01',
  createdAt: '2026-12-26T03:00:00.000Z',
  usedAt: '2026-12-31T03:00:00.000Z',
  expiresAt: '2027-03-26T03:00:00.000Z',
}
const PC = {
  id: 'fedcba9876543210',
  name: 'PC',
  createdAt: '2026-12-27T03:00:00.000Z',
  expiresAt: '2027-03-27T03:00:00.000Z',
}
const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
const section = /<section id="cli-devices"[\s\S]*?<\/section>/.exec(html)?.[0] ?? ''

type Answer = { status: number; data: Record<string, unknown> | null }
function setup(answers: { list: () => Answer | Promise<Answer>; revoke?: () => Answer; confirmed?: boolean }) {
  const win = new Window()
  win.document.body.innerHTML = section
  Object.assign(globalThis, { document: win.document })
  const root = win.document.getElementById('cli-devices') as unknown as HTMLElement
  const calls: string[] = [],
    asked: string[] = []
  const devices = initCliDevices({
    root,
    call: async (path, init) => {
      calls.push(`${init?.method ?? 'GET'} ${path}`)
      return path === 'cli-devices' ? answers.list() : (answers.revoke?.() ?? { status: 200, data: { status: 'ok' } })
    },
    confirmFn: (m) => {
      asked.push(m)
      return answers.confirmed ?? true
    },
  })
  const rows = () => [...root.querySelectorAll('li')].map((li) => li.textContent ?? '')
  const press = async (i: number) => {
    root.querySelectorAll('button')[i]?.click()
    for (let n = 0; n < 5; n++) await new Promise((r) => setTimeout(r, 0))
  }
  return {
    root,
    devices,
    calls,
    asked,
    rows,
    press,
    message: () => root.querySelector('[role=status]')?.textContent ?? '',
  }
}
const ok = (...items: unknown[]) => ({ status: 200, data: { items } })

describe('設定の「登録した端末」', () => {
  it('名前・登録した日・最後に使った日・期限と［失効］が、1 台ずつ出る', async () => {
    const t = setup({ list: () => ok(IS01, PC) })
    expect(t.root.hidden).toBe(true)
    await t.devices.refresh()
    expect(t.root.hidden).toBe(false)
    expect(t.rows()).toEqual([
      'IS01登録 2026/12/26・最後に使った日 2026/12/31・期限 2027/3/26失効',
      'PC登録 2026/12/27・まだ使っていません・期限 2027/3/27失効',
    ])
  })

  it('失効は 1 台だけ。確かめてから送り、「失効しました」と出して一覧を読み直す', async () => {
    let left: unknown[] = [IS01, PC]
    const t = setup({
      list: () => ok(...left),
      revoke: () => {
        left = [PC]
        return { status: 200, data: { status: 'ok' } }
      },
    })
    await t.devices.refresh()
    await t.press(0)
    expect(t.asked).toHaveLength(1)
    expect(t.asked[0]).toContain('IS01')
    expect(t.calls).toEqual(['GET cli-devices', `POST cli-devices/${IS01.id}/revoke`, 'GET cli-devices'])
    expect(t.message()).toBe('「IS01」を失効しました。')
    expect(t.rows()).toHaveLength(1)
    expect(t.rows()[0]).toContain('PC')
  })

  it('確かめで「いいえ」なら何も送らない', async () => {
    const t = setup({ list: () => ok(IS01), confirmed: false })
    await t.devices.refresh()
    await t.press(0)
    expect(t.calls).toEqual(['GET cli-devices'])
  })

  it('失効を保存できない・届かない時は、成功と言わずに一覧へ残す', async () => {
    for (const answer of [
      { status: 503, data: { error: 'persist_failed' } },
      { status: 0, data: null },
    ]) {
      const t = setup({ list: () => ok(IS01), revoke: () => answer })
      await t.devices.refresh()
      await t.press(0)
      expect(t.message()).toBe('「IS01」を失効できませんでした。もう一度押してください。')
      expect(t.rows()).toHaveLength(1)
    }
  })

  it('ほかの画面で先に失効していた時は、そう出す', async () => {
    let left: unknown[] = [IS01]
    const t = setup({
      list: () => ok(...left),
      revoke: () => {
        left = []
        return { status: 404, data: { error: 'unknown_device' } }
      },
    })
    await t.devices.refresh()
    await t.press(0)
    expect(t.message()).toBe('「IS01」は、もう登録されていません。')
    expect(t.rows()).toEqual([])
  })

  it('失効の答えだけが途切れた時は、読み直した一覧にもう無ければ、押し直すようには言わない', async () => {
    let left: unknown[] = [IS01, PC]
    const t = setup({
      list: () => ok(...left),
      revoke: () => {
        left = [PC]
        return { status: 0, data: null }
      },
    })
    await t.devices.refresh()
    await t.press(0)
    expect(t.message()).toBe('「IS01」は、もう登録されていません。')
    expect(t.rows()).toHaveLength(1)
  })

  it('一覧を開いた後に家がこの機能を止めた時も、失効できなかったと見せる（登録は残っている）', async () => {
    for (const closed of [
      { status: 404, data: { error: 'not_found' } },
      { status: 503, data: { error: 'cli_devices_disabled' } },
    ]) {
      let open = true
      const t = setup({
        list: () => (open ? ok(IS01) : closed),
        revoke: () => {
          open = false
          return closed
        },
      })
      await t.devices.refresh()
      await t.press(0)
      expect(t.root.hidden).toBe(false)
      expect(t.message()).toBe('「IS01」を失効できませんでした。一覧を読めませんでした。設定を開き直してください。')
    }
  })

  it('失効はできたが一覧を読み直せない時は、両方を出す（ほかの端末が無くなったように見せない）', async () => {
    let read = ok(IS01, PC) as Answer
    const t = setup({
      list: () => read,
      revoke: () => {
        read = { status: 0, data: null }
        return { status: 200, data: { status: 'ok' } }
      },
    })
    await t.devices.refresh()
    await t.press(0)
    expect(t.message()).toBe('「IS01」を失効しました。一覧を読めませんでした。設定を開き直してください。')
  })

  it('設定を開き直した時の遅い答えが失効の後に届いても、失効した端末を一覧へ戻さない', async () => {
    let arrive = (_: Answer) => {}
    const slow = new Promise<Answer>((r) => {
      arrive = r
    })
    const lists = [ok(IS01, PC), slow, ok(PC)]
    const t = setup({ list: () => lists.shift() ?? ok() })
    await t.devices.refresh()
    const again = t.devices.refresh()
    await t.press(0)
    arrive(ok(IS01, PC))
    await again
    expect(t.rows()).toHaveLength(1)
    expect(t.rows()[0]).toContain('PC')
    expect(t.message()).toBe('「IS01」を失効しました。')
  })

  it('失効の後の読み直しより新しい読み直しが失敗したら、失効できたことと両方を出す', async () => {
    let arrive = (_: Answer) => {}
    const slow = new Promise<Answer>((r) => {
      arrive = r
    })
    const lists = [ok(IS01, PC), slow, { status: 503, data: null }]
    const t = setup({ list: () => lists.shift() ?? ok() })
    await t.devices.refresh()
    await t.press(0)
    await t.devices.refresh()
    arrive(ok(PC))
    for (let n = 0; n < 5; n++) await new Promise((r) => setTimeout(r, 0))
    expect(t.rows()).toEqual([])
    expect(t.message()).toBe('「IS01」を失効しました。一覧を読めませんでした。設定を開き直してください。')
  })

  it('1 台も無い時は、登録の仕方を出す', async () => {
    const t = setup({ list: () => ok() })
    await t.devices.refresh()
    expect(t.root.hidden).toBe(false)
    expect(t.message()).toContain('^G')
  })

  it('まだ用意の無い家では、欄を出さない', async () => {
    for (const list of [
      () => ({ status: 503, data: { error: 'cli_devices_disabled' } }),
      () => ({ status: 404, data: { error: 'not_found' } }),
    ]) {
      const t = setup({ list })
      await t.devices.refresh()
      expect(t.root.hidden).toBe(true)
    }
  })

  it('一覧を読めない時は、隠さずに読めなかったと出す（失効が要る時に気づけるように）', async () => {
    for (const list of [
      () => ({ status: 0, data: null }),
      () => ({ status: 502, data: null }),
      () => ok({ ...IS01, id: '../x' }),
      () => ok({ ...IS01, expiresAt: 'いつか' }),
      () => ({ status: 200, data: {} }),
    ]) {
      const t = setup({ list })
      await t.devices.refresh()
      expect(t.root.hidden).toBe(false)
      expect(t.message()).toBe('一覧を読めませんでした。設定を開き直してください。')
      expect(t.rows()).toEqual([])
    }
  })
})
