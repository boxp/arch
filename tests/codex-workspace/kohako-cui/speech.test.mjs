// 期待値は vault Projects/is01/kohako-cui-spec.md「声（コハコ G の chibi-tts）」から。
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { test } from 'node:test'
import { fetchModels } from '../../../docker/codex-workspace/kohako-cui/src/engine.mjs'
import { candidates, findPlayer, start, wav } from '../../../docker/codex-workspace/kohako-cui/src/player.mjs'
import { createSpeech } from '../../../docker/codex-workspace/kohako-cui/src/speech.mjs'
import { chunks, spokenText } from '../../../docker/codex-workspace/kohako-cui/src/spoken.mjs'

const settle = async (n = 30) => { for (let i = 0; i < n; i++) await new Promise((r) => setImmediate(r)) }

/** 鳴った文を heard に残す模擬の装置と合成。hold の間は鳴り終わらない。 */
function setup(over = {}) {
  const t = { heard: [], playing: 0, most: 0, loads: 0, closes: 0, hold: false, ends: [], engines: [] }
  const player = {
    start() {
      let over_ = false, finish
      t.playing++
      t.most = Math.max(t.most, t.playing)
      const done = new Promise((r) => { finish = r }).then((ok) => { t.playing--; over_ = true; return ok })
      t.ends.push(finish)
      return {
        done,
        write: async (pcm) => { if (over_) return false; t.heard.push(pcm.toString()); return true },
        end: () => { if (!t.hold) finish(true) },
        stop: () => { over_ = true; finish(false) },
      }
    },
  }
  const loadEngine = async () => {
    t.loads++
    let gone
    const closed = new Promise((r) => { gone = r })
    const e = { speak: async (text) => ({ pcm: Buffer.from(text), rate: 24000 }), close: () => { t.closes++; gone() }, crash: () => gone(), closed }
    t.engines.push(e)
    return e
  }
  t.speech = createSpeech({ findPlayer: async () => player, loadEngine, ...over(t) })
  return t
}
const make = (over = {}) => setup(() => over)

test('初めは OFF。ON にするまで何も取らず、届いた返事も後から読まない', async () => {
  const t = make()
  t.speech.reply('a', '前の返事。')
  assert.equal(t.speech.phase, 'off')
  assert.equal(t.loads, 0)
  t.speech.toggle()
  assert.equal(t.speech.phase, 'preparing')
  await settle()
  assert.equal(t.speech.phase, 'ready')
  t.speech.reply('a', '前の返事。')
  await settle()
  assert.deepEqual(t.heard, [])
})

test('同じ番号の返事は 1 度だけ読む（切断・入り直し・履歴の読み直し）', async () => {
  const t = make()
  t.speech.toggle()
  await settle()
  t.speech.reply('a', 'はい。')
  await settle()
  t.speech.reply('a', 'はい。')
  await settle()
  assert.deepEqual(t.heard, ['はい。'])
  assert.equal(t.speech.phase, 'ready')
})

test('音の装置が無ければ声を取りに行かず、理由を出す', async () => {
  const t = make({ findPlayer: async () => null })
  t.speech.toggle()
  await settle()
  assert.equal(t.speech.phase, 'failed')
  assert.match(t.speech.message, /この端末では音を出せません/)
  assert.equal(t.loads, 0)
})

test('準備中に届いた返事は、最後の 1 件だけ読む', async () => {
  const t = make()
  t.speech.toggle()
  t.speech.reply('a', '1 つ目。')
  t.speech.reply('b', '2 つ目。')
  await settle()
  assert.deepEqual(t.heard, ['2 つ目。'])
})

// 仕様 5「新しい返事が来たら前の読み上げは止める」と、図の「読み上げ中 → ON: 読み終わる」。
test('読み上げ中に、読む所の無い返事が来たら、前の音を止めて ON に戻る', async () => {
  const t = make()
  t.speech.toggle()
  await settle()
  t.hold = true
  t.speech.reply('a', '長い話。')
  await settle()
  assert.equal(t.speech.phase, 'speaking')
  t.speech.reply('b', '---')
  await settle()
  assert.equal(t.playing, 0)
  assert.equal(t.speech.phase, 'ready')
  t.hold = false
  t.speech.reply('c', '次の話。')
  await settle()
  assert.deepEqual(t.heard, ['長い話。', '次の話。'])
  assert.equal(t.speech.phase, 'ready')
})

test('Esc は今の読み上げだけを止める。次の返事は読む。重ねて鳴らさない', async () => {
  const t = make()
  t.hold = true
  t.speech.toggle()
  await settle()
  assert.equal(t.speech.stop(), false)
  t.speech.reply('a', '長い話。')
  await settle()
  assert.equal(t.speech.phase, 'speaking')
  assert.equal(t.speech.stop(), true)
  assert.equal(t.speech.phase, 'ready')
  t.speech.reply('b', '次の話。')
  await settle()
  t.speech.reply('c', 'さらに次。')
  await settle()
  assert.deepEqual(t.heard, ['長い話。', '次の話。', 'さらに次。'])
  assert.equal(t.most, 1)
})

test('OFF にするとすぐ止まり、合成のプロセスも消える。準備中でも切れる', async () => {
  const t = make()
  t.hold = true
  t.speech.toggle()
  await settle()
  t.speech.reply('a', '話。')
  await settle()
  t.speech.toggle()
  await settle()
  assert.equal(t.speech.phase, 'off')
  assert.equal(t.playing, 0)
  assert.equal(t.closes, 1)
  t.speech.toggle()
  t.speech.toggle()
  await settle()
  assert.equal(t.speech.phase, 'off')
  assert.equal(t.closes, t.loads)
})

test('合成のプロセスが落ちたら理由を出し、^T でやり直せる', async () => {
  const t = make()
  t.speech.toggle()
  await settle()
  t.engines[0].crash()
  await settle()
  assert.equal(t.speech.phase, 'failed')
  assert.match(t.speech.message, /声が止まりました。\^T でやり直せます/)
  t.speech.toggle()
  await settle()
  t.speech.reply('b', '戻りました。')
  await settle()
  assert.deepEqual(t.heard, ['戻りました。'])
})

test('再生が途中で駄目になった・合成が終わらない時も、理由を出して黙る', async () => {
  const t = make()
  t.hold = true
  t.speech.toggle()
  await settle()
  t.speech.reply('a', '話。')
  await settle()
  t.ends[0](false)
  await settle()
  assert.match(t.speech.message, /音の再生が止まりました/)

  const slow = make({ synthMs: 5, loadEngine: async () => ({ speak: () => new Promise(() => {}), close() {}, closed: new Promise(() => {}) }) })
  slow.speech.toggle()
  await settle()
  slow.speech.reply('a', '話。')
  await new Promise((r) => setTimeout(r, 20))
  assert.equal(slow.speech.phase, 'failed')
  assert.match(slow.speech.message, /終わらない/)
})

test('声を取れない・ログイン切れ・照合が合わないを分け、合わない物は渡さない', async () => {
  const bytes = Buffer.from('voice'), file = { path: 'voice-g', size: 5, sha256: createHash('sha256').update(bytes).digest('hex') }
  assert.deepEqual(await fetchModels(async () => ({ status: 200, bytes }), [file]), [bytes])
  const code = async (res, f = file) => fetchModels(async () => res, [f]).then(() => null, (e) => e.code)
  assert.equal(await code({ status: 401 }), 'login')
  assert.equal(await code({ status: 404, bytes: Buffer.alloc(0) }), 'fetch')
  assert.equal(await code({ status: 0 }), 'fetch')
  assert.equal(await code({ status: 200, bytes: Buffer.from('voicE') }), 'fetch')
  assert.equal(await code({ status: 200, bytes: Buffer.from('voice!') }), 'fetch')
  const t = make({ loadEngine: () => fetchModels(async () => ({ status: 401 }), [file]) })
  t.speech.toggle()
  await settle()
  assert.match(t.speech.message, /ログイン切れ/)
})

test('操作と返事と故障を乱数で混ぜても、同じ番号を 2 度読まず、重ならず、OFF と停止の後は鳴らない', async () => {
  let seed = 1440
  const rand = (n) => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return (seed >> 8) % n }
  for (let round = 0; round < 300; round++) {
    const t = make()
    t.hold = true
    let id = 0
    for (let step = 0; step < 25; step++) {
      const what = rand(8)
      if (what <= 2) t.speech.reply(`r${what === 2 && id ? rand(id) : id++}`, `返事${what === 2 ? 'x' : id - 1}。`)
      else if (what === 3) t.speech.toggle()
      else if (what === 4) t.speech.stop()
      else if (what === 5) t.ends.at(-1)?.(rand(2) === 1)
      else if (what === 6) t.engines.at(-1)?.crash()
      const quiet = what === 3 || what === 4 ? ['off', 'ready'].includes(t.speech.phase) : false
      const before = t.heard.length
      await settle(rand(6))
      if (quiet) assert.equal(t.heard.length, before, '止めた後に鳴った')
      assert.ok(t.most <= 1, '重なった')
    }
    await settle()
    const real = t.heard.filter((h) => !h.includes('x'))
    assert.equal(new Set(real).size, real.length, '同じ返事を 2 度読んだ')
    if (t.speech.phase !== 'off') t.speech.toggle()
    if (t.speech.phase !== 'off') t.speech.close()
    await settle()
    assert.equal(t.playing, 0)
  }
})

test('読む文: URL は内容名、リンクはラベル、ノートは名前、記号は読まない', () => {
  const cases = {
    '詳しくは https://github.com/boxp/arch/pull/1 を見てください': '詳しくは GitHub のリンク を見てください',
    'https://youtu.be/abc と https://www.youtube.com/watch?v=x': 'YouTube のリンク と YouTube のリンク',
    'https://example.com/a?b=c。': 'リンク。',
    'https://github.com.evil.example/a': 'リンク',
    '[設計メモ](https://example.com/x)': '設計メモ',
    '[https://example.com](https://example.com)': 'リンク',
    '[[Projects/is01/plan|計画]]と[[Tickets/BOXP-1]]': '計画とBOXP-1',
    '## 結論\n**大丈夫**です。\n\n- 一つ目\n- [x] 二つ目': '結論\n大丈夫です。\n一つ目\n二つ目',
    '| 名前 | 値 |\n|---|---|\n| a | 1 |': '名前、値\na、1',
    '```sh\nls\n```\n終わり': 'ls\n終わり',
  }
  for (const [source, want] of Object.entries(cases)) assert.equal(spokenText(source), want)
})

test('区切り: どれも 60 字以内で、つなげると元の文。初めの区切りは短い', () => {
  const text = `はい。${'長い説明が続き、'.repeat(20)}終わりです。次は𠮷野家です。\n箇条書き\n以上`
  const list = chunks(text)
  assert.equal(list[0], 'はい。')
  assert.equal(list.join(''), text.replace(/\n/g, ''))
  for (const c of list) assert.ok([...c].length <= 60, c)
  assert.deepEqual(chunks(''), [])
})

test('音を出す命令の順: Linux は装置の口から、WSL は Windows の口を先に、mac はファイルを要る物を使わない', () => {
  const names = (...a) => candidates(...a).map((p) => p.command)
  assert.deepEqual(names('linux', false), ['paplay', 'aplay', 'play', 'ffplay'])
  assert.deepEqual(names('linux', true), ['powershell.exe', '/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe', 'paplay', 'aplay', 'play'])
  assert.deepEqual(names('win32'), ['powershell.exe'])
  assert.deepEqual(names('darwin'), ['play', 'ffplay'])
})

const shell = (script, extra = {}) => ({ command: '/bin/sh', args: () => ['-c', script], data: (pcm) => pcm, ...extra })
test('無い命令・装置を開けない命令は飛ばし、鳴らせた物を使う。全部駄目なら null', async () => {
  const missing = { command: '/nonexistent/play', args: () => [], data: (p) => p }
  assert.equal((await findPlayer(24000, [missing, shell('exit 1'), shell('cat >/dev/null', { name: 'ok' })])).name, '/bin/sh')
  assert.equal(await findPlayer(24000, [missing, shell('exit 1')]), null)
})

test('再生: 詰まっている間は次を合成しない。止めれば残らず、途中で落ちたら書けない', async () => {
  const slow = start(shell('sleep 30'), 24000)
  let wrote = false
  void slow.write(Buffer.alloc(1_000_000)).then(() => { wrote = true })
  await new Promise((r) => setTimeout(r, 50))
  assert.equal(wrote, false)
  slow.stop()
  assert.equal(await slow.done, false)
  const dead = start(shell('exit 0'), 24000)
  await dead.done
  assert.equal(await dead.write(Buffer.alloc(10)), false)
})

test('WAV の見出し: 16 bit モノラルで長さが合う', () => {
  const b = wav(Buffer.alloc(480), 24000)
  assert.equal(b.length, 524)
  assert.equal(b.toString('latin1', 0, 4) + b.toString('latin1', 8, 16), 'RIFFWAVEfmt ')
  assert.deepEqual([b.readUInt32LE(4), b.readUInt16LE(22), b.readUInt32LE(24), b.readUInt32LE(28), b.readUInt16LE(34), b.readUInt32LE(40)], [516, 1, 24000, 48000, 16, 480])
})
