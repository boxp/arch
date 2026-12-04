import { describe, expect, it } from 'vitest'
import { doneKey, type KV, noteKey, noteStore } from './noteStore'

// 仕様: vault Projects/kohako-home/kanban-board-spec.md 段 2a「端末への保存」（案 D）。票番号はすべて合成。

class Mem implements KV {
  m = new Map<string, string>()
  failSet = false
  get length() {
    return this.m.size
  }
  key(i: number) {
    return Array.from(this.m.keys())[i] ?? null
  }
  getItem(k: string) {
    return this.m.get(k) ?? null
  }
  setItem(k: string, v: string) {
    if (this.failSet) throw new Error('QuotaExceededError')
    this.m.set(k, v)
  }
  removeItem(k: string) {
    this.m.delete(k)
  }
}

const A = 'BOXP-7001'
const B = 'BOXP-7002'

describe('端末への保存: 書く規則（自分の鍵だけ）', () => {
  it('入力は自分の鍵 kohako-home-note:{票}:{ページID} に 1 件で書く', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'p1', () => 1)
    expect(p.save(A, '見たよ')).toBe(true)
    expect(JSON.parse(kv.getItem(noteKey(A, 'p1')) ?? '')).toEqual({ ticket: A, text: '見たよ', at: 1, v: 1 })
  })
  it('送信の直前は操作ID も入れる', () => {
    const kv = new Mem()
    noteStore(kv, 'p1').save(A, '見たよ', 'home-x-12345678')
    expect(JSON.parse(kv.getItem(noteKey(A, 'p1')) ?? '').opId).toBe('home-x-12345678')
  })
  it('欄が空になったら自分の鍵を消す', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'p1')
    p.save(A, 'あ')
    p.save(A, '')
    expect(kv.length).toBe(0)
  })
  it('2 つのタブ P・Q で票 A に別々の文 → 鍵は 2 つ。P で applied → P の鍵だけ消え Q は残る', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P'),
      q = noteStore(kv, 'Q')
    p.save(A, 'ぴー')
    q.save(A, 'きゅー')
    expect(kv.length).toBe(2)
    p.save(A, '')
    expect(kv.getItem(noteKey(A, 'P'))).toBeNull()
    expect(p.others(A).map((r) => r.text)).toEqual(['きゅー'])
  })
})

describe('端末への保存: 読む規則', () => {
  it('その票の、自分以外のページの記録だけを並べる（自動で消さない）', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, '見たよ')
    noteStore(kv, 'old').save(B, '別の票')
    const p = noteStore(kv, 'new')
    p.save(A, '自分の')
    expect(p.others(A).map((r) => r.text)).toEqual(['見たよ'])
    expect(kv.length).toBe(3)
  })
  it('壊れた値は並べず、消しもしない', () => {
    const kv = new Mem()
    kv.m.set(noteKey(A, 'x1'), '{壊れた')
    kv.m.set(noteKey(A, 'x2'), JSON.stringify({ ticket: A, text: '', at: 1 }))
    kv.m.set(noteKey(A, 'x3'), JSON.stringify({ ticket: A, text: 'あ'.repeat(4001), at: 1 }))
    kv.m.set(noteKey(A, 'x4'), JSON.stringify({ ticket: A, text: 'ok', opId: 'bad id!', at: 1 }))
    kv.m.set(noteKey(A, 'x5'), JSON.stringify({ ticket: B, text: '票が違う', at: 1 }))
    kv.m.set('kohako-home-note:not-a-ticket:x6', JSON.stringify({ ticket: 'x', text: 'a', at: 1 }))
    kv.m.set(noteKey(A, 'x7'), JSON.stringify({ ticket: A, text: '正しい', opId: 'home-abc-12345678', at: 2, v: 1 }))
    kv.m.set(noteKey(A, 'x8'), JSON.stringify({ ticket: A, text: '版が無い', at: 1 }))
    const p = noteStore(kv, 'me')
    expect(p.others(A).map((r) => r.text)).toEqual(['正しい'])
    expect(kv.length).toBe(8)
  })
})

describe('端末への保存: 欄に入れる・捨てる', () => {
  it('タブ破棄の後: 残っている文を欄に入れる → 欄はその文、自分の鍵に書き、古い鍵は消さず済みの印で並ばなくなる', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, '見たよ')
    const p = noteStore(kv, 'new')
    const [r] = p.others(A)
    expect(p.adopt(A, must(r), '')).toEqual({ ok: true, text: '見たよ' })
    expect(kv.getItem(noteKey(A, 'old'))).not.toBeNull()
    expect(kv.getItem(doneKey(A, 'old'))).toBe('1')
    expect(p.others(A)).toEqual([])
    // 別のページからは、入れた側（new）の 1 件だけが見える（old は印で隠れる）。
    expect(
      noteStore(kv, 'third')
        .others(A)
        .map((x) => x.page),
    ).toEqual(['new'])
    expect(JSON.parse(kv.getItem(noteKey(A, 'new')) ?? '').text).toBe('見たよ')
  })
  it('503 の後に再読み込み → 欄が空なら操作ID も引き継ぐ', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, '見たよ', 'home-x-12345678')
    const p = noteStore(kv, 'new')
    expect(p.adopt(A, must(p.others(A)[0]), '')).toEqual({ ok: true, text: '見たよ', opId: 'home-x-12345678' })
  })
  it('欄に文があれば改行でつなぎ、操作ID は引き継がない', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, '見たよ', 'home-x-12345678')
    const p = noteStore(kv, 'new')
    expect(p.adopt(A, must(p.others(A)[0]), '次も')).toEqual({ ok: true, text: '次も\n見たよ' })
  })
  it('つないで 4000 字を超える時は入れず、その 1 件は残る', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, 'い'.repeat(20))
    const p = noteStore(kv, 'new')
    expect(p.adopt(A, must(p.others(A)[0]), 'あ'.repeat(3990)).ok).toBe(false)
    expect(p.others(A)).toHaveLength(1)
  })
  it('自分の鍵へ書けなかった時は相手の鍵を消さない（先に書いてから消す）', () => {
    const kv = new Mem()
    noteStore(kv, 'old').save(A, '見たよ')
    const p = noteStore(kv, 'new')
    kv.failSet = true
    expect(p.adopt(A, must(p.others(A)[0]), '').ok).toBe(false)
    expect(kv.getItem(noteKey(A, 'old'))).not.toBeNull()
  })
  it('捨てる → その 1 件の鍵だけ消す', () => {
    const kv = new Mem()
    noteStore(kv, 'o1').save(A, 'いち')
    noteStore(kv, 'o2').save(A, 'に')
    const p = noteStore(kv, 'new')
    p.discard(must(p.others(A).find((r) => r.text === 'いち')))
    expect(p.others(A).map((r) => r.text)).toEqual(['に'])
  })
})

describe('端末への保存: 押した時に今の値を確かめる', () => {
  it('Q が P の文を並べた後に P が書き足す → Q の「欄に入れる」は入れず、P の鍵は新しい文のまま', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P')
    p.save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    const shown = must(q.others(A)[0])
    p.save(A, '見たよ 次も')
    const res = q.adopt(A, shown, '')
    expect(res.ok).toBe(false)
    expect(res.ok === false && res.stale).toBe(true)
    expect(kv.getItem(noteKey(A, 'Q'))).toBeNull()
    expect(q.others(A).map((r) => r.text)).toEqual(['見たよ 次も'])
  })
  it('同じく「捨てる」も消さない', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P')
    p.save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    const shown = must(q.others(A)[0])
    p.save(A, '見たよ 次も')
    expect(q.discard(shown)).toBe(false)
    expect(q.others(A).map((r) => r.text)).toEqual(['見たよ 次も'])
  })
  it('並べた時から変わっていなければ入れる・捨てる', () => {
    const kv = new Mem()
    noteStore(kv, 'P').save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    expect(q.discard(must(q.others(A)[0]))).toBe(true)
    expect(q.others(A)).toEqual([])
  })
})

describe('端末への保存: 済みの印（他のページの鍵は消さない）', () => {
  // Q が P の鍵を読んだ直後に P が書き足す入れ違いを、getItem の後に P の書き込みを挟んで再現する。
  function racing(after: (kv: Mem) => void) {
    const kv = new Mem()
    const p = noteStore(kv, 'P')
    p.save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    const shown = must(q.others(A)[0])
    let armed = true
    const get = kv.getItem.bind(kv)
    kv.getItem = (k: string) => {
      const v = get(k)
      if (armed && k === noteKey(A, 'P')) {
        armed = false
        p.save(A, '見たよ 次も')
      }
      return v
    }
    after(kv)
    return { kv, q, shown }
  }
  it('欄に入れる途中で P が書き足しても、P の新しい文は鍵に残り並ぶ', () => {
    const { kv, q, shown } = racing(() => {})
    q.adopt(A, shown, '')
    expect(JSON.parse(kv.getItem(noteKey(A, 'P')) ?? '').text).toBe('見たよ 次も')
    expect(q.others(A).map((r) => r.text)).toEqual(['見たよ 次も'])
  })
  it('捨てる途中で P が書き足しても、P の新しい文は鍵に残り並ぶ', () => {
    const { kv, q, shown } = racing(() => {})
    q.discard(shown)
    expect(JSON.parse(kv.getItem(noteKey(A, 'P')) ?? '').text).toBe('見たよ 次も')
    expect(q.others(A).map((r) => r.text)).toEqual(['見たよ 次も'])
  })
  it('捨てた後に P が書き足すと版が上がり、また並ぶ', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P')
    p.save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    expect(q.discard(must(q.others(A)[0]))).toBe(true)
    expect(q.others(A)).toEqual([])
    p.save(A, '見たよ 次も')
    expect(q.others(A).map((r) => r.text)).toEqual(['見たよ 次も'])
  })
  it('欄が空になったページは自分の鍵と自分宛ての印を消す', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P')
    p.save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    q.discard(must(q.others(A)[0]))
    p.save(A, '')
    expect(kv.length).toBe(0)
  })
  it('印の書き込みに失敗した「捨てる」は false（記録は並んだまま）', () => {
    const kv = new Mem()
    noteStore(kv, 'P').save(A, '見たよ')
    const q = noteStore(kv, 'Q')
    const r = must(q.others(A)[0])
    kv.failSet = true
    expect(q.discard(r)).toBe(false)
    expect(q.others(A)).toHaveLength(1)
  })
})

describe('端末への保存: 保存できたかは票ごと', () => {
  it('容量切れで票 A が失敗 → 票 B の鍵を消せても ok に戻らない。A が書けた時だけ戻る', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'p')
    p.save(B, 'び')
    kv.failSet = true
    expect(p.save(A, 'あ'.repeat(100))).toBe(false)
    expect(p.save(B, '')).toBe(true)
    expect(p.ok()).toBe(false)
    kv.failSet = false
    expect(p.save(A, 'あ')).toBe(true)
    expect(p.ok()).toBe(true)
  })
})

describe('端末への保存: 保存できない時', () => {
  it('setItem の例外は false を返し、ok が false になる（注意を出す）', () => {
    const kv = new Mem()
    kv.failSet = true
    const p = noteStore(kv, 'p')
    expect(p.save(A, 'あ')).toBe(false)
    expect(p.ok()).toBe(false)
  })
  it('localStorage が無ければ保存できない', () => {
    const p = noteStore(null, 'p')
    expect(p.save(A, 'あ')).toBe(false)
    expect(p.ok()).toBe(false)
    expect(p.others(A)).toEqual([])
  })
  it('保存できている時は ok', () => {
    const p = noteStore(new Mem(), 'p')
    p.save(A, 'あ')
    expect(p.ok()).toBe(true)
  })
})

function must<T>(v: T | undefined): T {
  if (v === undefined) throw new Error('missing')
  return v
}

describe('端末への保存: 2 ページ × 操作の全順序（深さ 6）で文を失わない', () => {
  type Op = 'input' | 'fail' | 'applied' | 'kill' | 'adopt' | 'discard'
  const OPS: Op[] = ['input', 'fail', 'applied', 'kill', 'adopt', 'discard']
  const tokensOf = (s: string) => s.split('\n').filter(Boolean)
  type State = {
    kv: Mem
    pages: { id: string; field: string }[]
    n: number
    pg: number
    typed: string[]
    gone: Set<string>
  }

  const clone = (s: State): State => {
    const kv = new Mem()
    kv.m = new Map(s.kv.m)
    return { kv, pages: s.pages.map((p) => ({ ...p })), n: s.n, pg: s.pg, typed: [...s.typed], gone: new Set(s.gone) }
  }
  // 1 手進める。ページの振る舞いは board.ts の配線と同じ規則（入力・送信の前後で save）。
  function step(s: State, i: number, op: Op) {
    const p = must(s.pages[i])
    const store = noteStore(guard(s.kv, p.id), p.id)
    if (op === 'input') {
      const t = `t${s.n++}`
      s.typed.push(t)
      p.field = p.field ? `${p.field}\n${t}` : t
      store.save(A, p.field)
    } else if (op === 'fail') {
      if (p.field) store.save(A, p.field, `home-op-${p.id}-0000`)
    } else if (op === 'applied') {
      if (p.field) {
        store.save(A, p.field, `home-op-${p.id}-0000`)
        for (const t of tokensOf(p.field)) s.gone.add(t)
        p.field = ''
        store.save(A, '')
      }
    } else if (op === 'kill') {
      s.pages[i] = { id: `pg${s.pg++}`, field: '' }
    } else if (op === 'adopt') {
      const r = store.others(A)[0]
      if (r) {
        const res = store.adopt(A, r, p.field)
        if (res.ok) p.field = res.text
      }
    } else {
      const r = store.others(A)[0]
      if (r) {
        for (const t of tokensOf(r.text)) s.gone.add(t)
        store.discard(r)
      }
    }
  }
  function lostToken(s: State): string | undefined {
    const have = new Set<string>()
    for (const q of s.pages) for (const t of tokensOf(q.field)) have.add(t)
    for (const [k, v] of s.kv.m) {
      if (!k.startsWith('kohako-home-note:')) continue
      const o = JSON.parse(v)
      const page = k.slice(k.lastIndexOf(':') + 1)
      const done = Number(s.kv.m.get(doneKey(A, page)) ?? 0)
      if (done >= o.v) continue
      for (const t of tokensOf(o.text)) have.add(t)
    }
    return s.typed.find((t) => !s.gone.has(t) && !have.has(t))
  }

  // どのページも、他のページの文の鍵を書かない・消さない（読んでから消す入れ違いの根を持たない）。
  const foreign: string[] = []
  function guard(kv: Mem, page: string): KV {
    const mine = (k: string) => !k.startsWith('kohako-home-note:') || k.endsWith(`:${page}`)
    return {
      get length() {
        return kv.length
      },
      key: (i) => kv.key(i),
      getItem: (k) => kv.getItem(k),
      setItem: (k, v) => {
        if (!mine(k)) foreign.push(`${page} set ${k}`)
        kv.setItem(k, v)
      },
      removeItem: (k) => {
        if (!mine(k)) foreign.push(`${page} remove ${k}`)
        kv.removeItem(k)
      },
    }
  }

  it('すべての順序で、送っても捨ててもいない文が残り、並んで見える', () => {
    const steps: [number, Op][] = []
    for (const i of [0, 1]) for (const o of OPS) steps.push([i, o])
    let leaves = 0
    const lost: string[] = []
    const walk = (s: State, path: string[]) => {
      if (path.length === 6) {
        leaves++
        return
      }
      for (const [i, o] of steps) {
        const next = clone(s)
        step(next, i, o)
        const p = [...path, `${i}:${o}`]
        const t = lostToken(next)
        if (t) {
          if (lost.length < 3) lost.push(`${p.join(' ')} → ${t}`)
          continue
        }
        walk(next, p)
      }
    }
    walk(
      {
        kv: new Mem(),
        pages: [
          { id: 'pg0', field: '' },
          { id: 'pg1', field: '' },
        ],
        n: 0,
        pg: 2,
        typed: [],
        gone: new Set(),
      },
      [],
    )
    expect(lost).toEqual([])
    expect(foreign.slice(0, 3)).toEqual([])
    expect(leaves).toBe(12 ** 6)
  }, 60000)
})
