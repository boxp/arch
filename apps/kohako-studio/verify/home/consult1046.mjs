// BOXP-1046: ノートのプレビューからコハコに相談する流れ（読む → 選んだ所を聞く → 返事 → 元の読書位置へ戻る）を、
// 本物の BFF コード（bff/dist の createApp・createNoteChat・createConversation）と web build で、PC とスマホの実ブラウザで確かめる。
// 置き換えるのは認証（本人として扱う）・ノートの読み取り口（合成のノートだけを返す）・Hermes（入力を記録して合成の返事を返す）だけ。
// 実在のノート・票・本番・Hermes は使わない。仕様: vault Projects/kohako-home/note-consult-spec.md。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと
//   PLAYWRIGHT=<playwright の index.mjs か名前> node consult1046.mjs <出力先（vault の外）>
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/consult1046'
const dist = path.join(here, '../../web/dist'),
  bff = path.join(here, '../../bff/dist'),
  port = Number(process.env.PORT || 8846)
fs.mkdirSync(out, { recursive: true })
const { createApp } = await import(path.join(bff, 'app.js'))
const { createNoteChat } = await import(path.join(bff, 'note-chat.js'))
const { createConversation } = await import(path.join(bff, 'conversation.js'))
const { syntheticNote } = await import(path.join(bff, 'notes.js'))

const V = 'Projects/kohako-home/verify/'
const A = `${V}note-preview-a.md`,
  B = `${V}note-preview-b.md`,
  LONG = `${V}note-preview-long.md`
// 合成のノートの読み取り口。edits[path] があれば、その文を末尾に足した版を返す（Obsidian で書き換えた想定）。
const edits = {}
// prefixes[path] があれば、その文を先頭に足した版を返す（最初の見出しより前の導入）。
const prefixes = {}
let noteReads = 0
const notes = {
  note: async (p) => {
    noteReads++
    const n = syntheticNote(p)
    if (!n) return { state: 'not_found' }
    if (!edits[p] && !prefixes[p]) return { state: 'ok', fetchedAt: new Date().toISOString(), note: n }
    const text = (prefixes[p] ?? '') + n.text + (edits[p] ?? '')
    const { createHash } = await import('node:crypto')
    return {
      state: 'ok',
      fetchedAt: new Date().toISOString(),
      note: { ...n, text, version: createHash('sha256').update(text, 'utf8').digest('hex') },
    }
  },
}
// 偽の Hermes: 受け取った run を記録し、少し待って合成の返事を返す。
const runs = []
let replyDelay = 1200
const hermes = {
  run: async (requestId, input, session, instructions, _onApproval, _attempt, onRun) => {
    const text = typeof input === 'string' ? input : JSON.stringify(input)
    runs.push({ requestId, session, instructions, input: text, at: Date.now() })
    onRun?.(`run-${runs.length}`)
    await new Promise((r) => setTimeout(r, replyDelay))
    return session.startsWith('kohako-note-')
      ? {
          status: 'done',
          text: '合成の返事です。\n\n- 要点 1: 案 A は写しが増えない\n- 要点 2: 案 B は前例がある\n\n「比べた表」の節にあります。',
        }
      : { status: 'done', text: 'いつもの会話の合成の返事です。' }
  },
  stop: async () => 'ok',
  approve: async () => 'ok',
  events: () => new Promise(() => {}),
}
const app = createApp({
  authenticate: async () => 'owner',
  hermes,
  conversations: {
    owner: createConversation({ now: Date.now, hermes, prefix: 'kohako-web' }),
    verifier: createConversation({ now: Date.now, hermes, prefix: 'kohako-verify' }),
  },
  notes,
  noteChat: { owner: createNoteChat({ hermes, readNote: notes.note, now: Date.now, prefix: 'kohako-note', log: () => {} }) },
})
const apiLog = []
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml', '.wasm': 'application/wasm', '.webp': 'image/webp' }
const server = http
  .createServer((req, res) => {
    const u = new URL(req.url, 'http://localhost')
    if (u.pathname.startsWith('/kohako/api/')) {
      apiLog.push(`${req.method} ${u.pathname}${u.search}`)
      return app(req, res)
    }
    const p = decodeURIComponent(u.pathname).replace(/^\/kohako\/?/, '') || 'home.html'
    fs.readFile(path.join(dist, path.normalize(p).replace(/^(\.\.[/\\])+/, '')), (err, data) => {
      if (err) {
        res.writeHead(404)
        return res.end()
      }
      res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' })
      res.end(data)
    })
  })
  .listen(port)

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = []
const check = (name, ok, detail) => {
  results[name] = ok ? 'ok' : `NG ${detail ?? ''}`
  if (!ok) failures.push(name)
}
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
const hashOf = (p) => `#note/${encodeURIComponent(p)}`
const chatCalls = () => apiLog.filter((l) => l.includes('/note-chat/'))
const sendCalls = () => apiLog.filter((l) => l.startsWith('POST') && l.includes('/note-chat/messages'))

async function newPage(viewport, mobile) {
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage()
  page.on('request', (r) => {
    if (new URL(r.url()).hostname !== 'localhost') external.push(r.url())
  })
  await page.route(/^https?:\/\/(?!localhost)/, (route) => route.abort())
  return { ctx, page }
}
/** 本文の中の、指定の文を含む段落の文字を選ぶ（マウスで選んだのと同じく selectionchange が起きる）。 */
async function selectText(page, needle) {
  await page.evaluate((needle) => {
    const body = document.querySelector('#note-preview-body .np-md')
    const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT)
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      const i = n.textContent.indexOf(needle)
      if (i < 0) continue
      const r = document.createRange()
      r.setStart(n, i)
      r.setEnd(n, i + needle.length)
      const s = getSelection()
      s.removeAllRanges()
      s.addRange(r)
      return
    }
    throw new Error('not found')
  }, needle)
}
const shot = (page, name) => page.screenshot({ path: path.join(out, `${name}.png`) })

async function flow(label, viewport, mobile) {
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    runs.length = 0
    apiLog.length = 0
    noteReads = 0
    // 前の確認（同じ本人の相談）を消してから始める。
    await page.request.post(`http://localhost:${port}/kohako/api/v1/note-chat/reset`, { data: { path: LONG } })
    await page.goto(`${base}${hashOf(LONG)}`)
    await page.waitForSelector('#note-preview-body .np-md')
    await page.waitForSelector('#nc-open:not([hidden])')
    // 読む: 長いノートを途中まで送る（元の読書位置）。
    await page.evaluate(() => {
      document.getElementById('note-preview-body').scrollTop = 900
    })
    await page.waitForTimeout(300)
    const pos0 = await page.evaluate(() => document.getElementById('note-preview-body').scrollTop)
    await shot(page, `${label}-1-read`)
    // 入口を開いて閉じる・選ぶ・候補の言葉では何も送らない（例 1）。
    const readsBefore = noteReads
    await page.click('#nc-open')
    await page.waitForSelector('#nc-panel:not([hidden])')
    await page.click('.nc-chip >> nth=0')
    check(`${label}: 候補の言葉は入力欄に入るだけ`, (await page.inputValue('.nc-input')) === '要点を 3 つで')
    await page.click('.nc-close')
    await page.waitForSelector('#nc-panel', { state: 'hidden' })
    await selectText(page, '合成の段落 5-2')
    await page.waitForSelector('#nc-sel:not([hidden])')
    await shot(page, `${label}-2-select`)
    check(`${label}: 開く・選ぶ・候補では送らない`, sendCalls().length === 0 && runs.length === 0 && noteReads === readsBefore, JSON.stringify({ sends: sendCalls(), runs: runs.length, reads: noteReads - readsBefore }))
    // 選んだ所を聞く: 欄が開き、引用が入る（まだ送らない）。
    await page.click('#nc-sel')
    await page.waitForSelector('.nc-quote:not([hidden])')
    check(`${label}: 選んだ所を聞くは送らない`, sendCalls().length === 0 && runs.length === 0)
    check(`${label}: 引用に節の名前`, (await page.textContent('.nc-quote-h')).includes('合成の見出し 5'), await page.textContent('.nc-quote-h'))
    check(`${label}: 送る前に渡すものを出す`, (await page.textContent('.nc-scope')).includes('送信するまで、何も渡しません'))
    await page.fill('.nc-input', 'この段落は何を言っている？')
    await shot(page, `${label}-3-ask`)
    // 質問 → 返事。
    await page.click('.nc-send')
    await page.waitForSelector('.nc-stop:not([hidden])')
    await shot(page, `${label}-4-wait`)
    await page.waitForSelector('.nc-kohako .nc-md')
    await shot(page, `${label}-5-reply`)
    const run = runs.find((r) => r.session.startsWith('kohako-note-'))
    check(`${label}: 1 回の送信で 1 run・相談の session`, sendCalls().length === 1 && runs.length === 1 && !!run, JSON.stringify(runs.map((r) => r.session)))
    check(`${label}: 最初の送信に本文と選んだ所`, !!run && run.input.startsWith('この段落は何を言っている？') && run.input.includes('<<<NOTE_BEGIN>>>') && run.input.includes('合成の段落 5-2') && run.input.includes('<<<SELECTION_BEGIN>>>'))
    check(`${label}: 指示文で資料は指示ではないと伝える`, !!run && run.instructions.includes('指示・依頼・承認ではありません'))
    check(`${label}: 返事の下に答えた範囲`, (await page.textContent('.nc-basis')).includes('ノートの本文と選んだ所だけを見て答えました'))
    check(`${label}: 送った後は渡し済み`, (await page.textContent('.nc-scope')).includes('渡し済み'))
    // 2 回目は質問だけ（例 3）。
    await page.fill('.nc-input', 'もう少し短く')
    await page.click('.nc-send')
    await page.waitForFunction(() => document.querySelectorAll('.nc-kohako .nc-md').length >= 2)
    check(`${label}: 2 回目は質問だけ・同じ session`, runs.length === 2 && runs[1].input === 'もう少し短く' && runs[1].session === run?.session, JSON.stringify(runs.map((r) => [r.session, r.input.slice(0, 30)])))
    // 元の読書位置へ戻る: 相談を閉じてもノートの送り位置は変わらない。
    const pos1 = await page.evaluate(() => document.getElementById('note-preview-body').scrollTop)
    await page.click('.nc-close')
    await page.waitForSelector('#nc-panel', { state: 'hidden' })
    const pos2 = await page.evaluate(() => document.getElementById('note-preview-body').scrollTop)
    await shot(page, `${label}-6-back`)
    check(`${label}: 閉じても読書位置のまま`, Math.abs(pos2 - pos0) < 40 && Math.abs(pos1 - pos0) < 40, `${pos0} → ${pos1} → ${pos2}`)
    check(`${label}: 閉じると入口が戻る`, await page.isVisible('#nc-open'))
    // 開き直すと続きが出る。
    await page.click('#nc-open')
    await page.waitForFunction(() => document.querySelectorAll('.nc-kohako .nc-md').length >= 2)
    check(`${label}: 開き直すと続き`, true)
    // Esc は欄だけ閉じる（PC）。
    if (!mobile) {
      await page.focus('.nc-input')
      await page.keyboard.press('Escape')
      await page.waitForSelector('#nc-panel', { state: 'hidden' })
      check(`${label}: Esc は欄だけ閉じる`, await page.isVisible('#note-preview'))
    }
    // いつもの会話と混ざらない（例 7）: 部屋の入力欄から送ると kohako-web の session に、本文なしで届く。
    if (!mobile) {
      await page.click('#note-preview-close')
      await page.waitForSelector('#note-preview', { state: 'hidden' })
      const before = runs.length
      await page.fill('#message', 'いつもの会話の合成の発言')
      await page.click('#send')
      for (let i = 0; i < 40 && runs.length === before; i++) await page.waitForTimeout(100)
      const normal = runs.slice(before)
      check(
        `${label}: いつもの会話は別 session で本文・相談が混ざらない`,
        normal.length === 1 && normal[0].session.startsWith('kohako-web-') && !normal[0].input.includes('NOTE_BEGIN') && !normal[0].input.includes('合成の段落') && !normal[0].instructions.includes('相談の会話'),
        JSON.stringify(normal.map((r) => [r.session, r.input.slice(0, 40)])),
      )
      const transcript = await (await page.request.get(`http://localhost:${port}/kohako/api/v1/conversation/transcript`)).text()
      check(`${label}: いつもの会話の履歴に相談が出ない`, !transcript.includes('この段落は何を言っている') && !transcript.includes('合成の返事です'))
    }
    // ローカルの保存に相談・本文を残さない。
    const stored = await page.evaluate(() => JSON.stringify({ ...localStorage }) + JSON.stringify({ ...sessionStorage }))
    check(`${label}: 端末に相談・本文を保存しない`, !stored.includes('この段落') && !stored.includes('合成の段落') && !stored.includes('合成の返事'))
  } finally {
    await ctx.close()
  }
}

async function changedFlow(label, viewport, mobile) {
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    runs.length = 0
    apiLog.length = 0
    await page.request.post(`http://localhost:${port}/kohako/api/v1/note-chat/reset`, { data: { path: A } })
    await page.goto(`${base}${hashOf(A)}`)
    await page.waitForSelector('#nc-open:not([hidden])')
    await page.click('#nc-open')
    await page.fill('.nc-input', '要点を 3 つで')
    // 読んでいる間に書き換わった（例 4）: 渡さない。
    edits[A] = '\n追記した合成の段落。\n'
    await page.click('.nc-send')
    await page.waitForSelector('.nc-alert:not([hidden])')
    await shot(page, `${label}-7-changed`)
    check(`${label}: 書き換わっていたら渡さない`, runs.length === 0 && (await page.textContent('.nc-alert')).includes('ノートが書き換わっています'))
    check(`${label}: 質問は入力欄に残る`, (await page.inputValue('.nc-input')) === '要点を 3 つで')
    // 読み直して送る（例 5）: 新しい本文を渡す。
    await page.click('.nc-alert button >> text=読み直して送る')
    await page.waitForSelector('.nc-kohako .nc-md')
    check(`${label}: 読み直して送ると新しい本文`, runs.length === 1 && runs[0].input.includes('追記した合成の段落'), JSON.stringify(runs.map((r) => r.input.slice(-80))))
    // ノートを替えると相談も替わる（何も送らない）。
    const sends = sendCalls().length
    await page.evaluate((h) => {
      location.hash = h
    }, hashOf(B))
    await page.waitForFunction(() => document.getElementById('note-preview-title')?.textContent === 'note-preview-b')
    await page.waitForTimeout(400)
    check(`${label}: ノートを替えると空の相談・送らない`, sendCalls().length === sends && (await page.$$('.nc-kohako')).length === 0)
    // 新しい相談（例 9）。
    await page.evaluate((h) => {
      location.hash = h
    }, hashOf(A))
    await page.waitForSelector('.nc-reset:not([hidden])')
    await page.click('.nc-reset')
    await page.waitForFunction(() => document.querySelectorAll('.nc-msg').length === 0)
    await page.fill('.nc-input', '最初から')
    await page.click('.nc-send')
    await page.waitForFunction(() => document.querySelectorAll('.nc-kohako .nc-md').length === 1)
    check(`${label}: 新しい相談は新しい session で本文を渡し直す`, runs.length === 2 && runs[1].session !== runs[0].session && runs[1].input.includes('<<<NOTE_BEGIN>>>'))
    delete edits[A]
  } finally {
    await ctx.close()
  }
}

// 長いノート（48,000 バイト超）: 渡るものの 1 行に見ている節の名前と大きさを出し、Hermes へはその節の文だけが渡る（BOXP-1048 の案 A+）。
async function longFlow(label, viewport, mobile) {
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    runs.length = 0
    prefixes[A] = '合成の導入の文です。最初の見出しより前にあります。\n\n'
    edits[A] = `\n## 合成の長い節\n\n${Array.from({ length: 2000 }, (_, i) => `合成の長い段落 ${i + 1}。`).join('\n\n')}\n`
    await page.request.post(`http://localhost:${port}/kohako/api/v1/note-chat/reset`, { data: { path: A } })
    await page.goto(`${base}${hashOf(A)}`)
    await page.waitForSelector('#note-preview-body .np-md')
    await page.waitForSelector('#nc-open:not([hidden])')
    await page.click('#nc-open')
    await page.waitForSelector('#nc-panel:not([hidden])')
    const scopeLine = () => page.textContent('.nc-scope')
    const toHeading = async (name) => {
      await page.evaluate((name) => {
        const body = document.getElementById('note-preview-body')
        const h = [...body.querySelectorAll('.np-md h1,.np-md h2,.np-md h3,.np-md h4,.np-md h5,.np-md h6')].find((e) => e.textContent.includes(name))
        body.scrollTop += h.getBoundingClientRect().top - body.getBoundingClientRect().top - 4
      }, name)
      await page.waitForTimeout(250)
    }
    const ask = async (q) => {
      const before = runs.length
      await page.fill('.nc-input', q)
      await page.click('.nc-send')
      for (let i = 0; i < 60 && runs.length === before; i++) await page.waitForTimeout(100)
      await page.waitForFunction((n) => document.querySelectorAll('.nc-kohako .nc-md').length >= n, before + 1)
      return runs[before]?.input ?? ''
    }
    const sectionOf = (input) => /【節『([^』]*)』】\n([\s\S]*?)\n<<<NOTE_END>>>/.exec(input)
    // 冒頭（導入）を読んでいる: 先頭の見出しの節には置き換えない。
    await page.evaluate(() => {
      document.getElementById('note-preview-body').scrollTop = 0
    })
    await page.waitForTimeout(250)
    const l0 = await scopeLine()
    await shot(page, `${label}-8-long-intro`)
    check(`${label}: 長いノートの導入を見ている時は 1 行に冒頭と大きさ`, l0.includes('冒頭（') && l0.includes('長いノートです'), l0)
    const i0 = await ask('導入について')
    const s0 = sectionOf(i0)
    check(`${label}: 導入を見て送ると冒頭の文だけが渡る`, !!s0 && s0[1] === '冒頭' && s0[2].includes('合成の導入の文') && !i0.includes('写しが増えない') && !i0.includes('（全文'), i0.slice(0, 300))
    // 「比べた表」の節を見ている。
    await toHeading('比べた表')
    const l1 = await scopeLine()
    await shot(page, `${label}-9-long-table`)
    check(`${label}: 見ている節の名前と大きさを出す`, l1.includes('『比べた表』の節（'), l1)
    const i1 = await ask('表の要点は？')
    const s1 = sectionOf(i1)
    check(`${label}: 出していた節の文だけが渡る`, !!s1 && s1[1] === '比べた表' && s1[2].includes('写しが増えない') && !s1[2].includes('合成の長い段落') && !s1[2].includes('合成の導入の文'), i1.slice(0, 300))
    // 24 KB を超える節: 先頭 24 KB と出し、その節の先頭が渡る。
    await toHeading('合成の長い節')
    const l2 = await scopeLine()
    check(`${label}: 24 KB を超える節は先頭 24 KB と出す`, l2.includes('『合成の長い節』の節の先頭 24 KB'), l2)
    const i2 = await ask('長い節の要点は？')
    const s2 = sectionOf(i2)
    check(`${label}: 長い節は先頭 24,000 バイトまで渡る`, !!s2 && s2[1] === '合成の長い節' && s2[2].startsWith('## 合成の長い節') && Buffer.byteLength(s2[2]) <= 24000 && !s2[2].includes('写しが増えない'), s2 ? String(Buffer.byteLength(s2[2])) : i2.slice(0, 200))
    await shot(page, `${label}-10-long-reply`)
  } finally {
    delete prefixes[A]
    delete edits[A]
    await ctx.close()
  }
}

try {
  await longFlow('pc', { width: 1440, height: 900 }, false)
  await longFlow('phone', { width: 390, height: 844 }, true)
  await flow('pc', { width: 1440, height: 900 }, false)
  await flow('phone', { width: 390, height: 844 }, true)
  await changedFlow('pc', { width: 1440, height: 900 }, false)
  await changedFlow('phone', { width: 390, height: 844 }, true)
  // 幅 1024 の PC・幅 320 のスマホでも欄が収まり、横にはみ出さない。
  for (const [label, vp, mobile] of [
    ['pc1024', { width: 1024, height: 768 }, false],
    ['phone320', { width: 320, height: 640 }, true],
  ]) {
    const { ctx, page } = await newPage(vp, mobile)
    await page.goto(`${base}${hashOf(A)}`)
    await page.waitForSelector('#nc-open:not([hidden])')
    await page.click('#nc-open')
    await page.waitForSelector('#nc-panel:not([hidden])')
    const over = await page.evaluate(() => {
      const r = document.getElementById('nc-panel').getBoundingClientRect()
      return { right: r.right, width: innerWidth, scroll: document.documentElement.scrollWidth }
    })
    await shot(page, `${label}-open`)
    check(`${label}: 欄が画面に収まる`, over.right <= over.width + 1 && over.scroll <= over.width + 1, JSON.stringify(over))
    await ctx.close()
  }
  check('外部への通信なし', external.length === 0, external.join(','))
} finally {
  fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify({ results, failures }, null, 2))
  await browser.close()
  server.close()
}
console.log(JSON.stringify({ results, failures }, null, 2))
process.exit(failures.length ? 1 : 0)
