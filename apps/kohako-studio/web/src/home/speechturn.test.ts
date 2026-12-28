// 期待値は vault の Projects/kohako-home/read-aloud-skip-spec.md の例から取る。
import { describe, expect, it } from 'vitest'
import { MessageQueue } from './queue'
import { createSpeechTurn } from './speechturn'
import { createVoicePlayer } from './voice'

const tick = () => new Promise((r) => setTimeout(r, 0))
/** 区切りがまとめられない長さの 3 区切り。 */
const reply = (name: string) => [0, 1, 2].map((i) => `${name}${i}${'あ'.repeat(130)}。`)

/** 実物の再生器と送信待ちを、家の画面と同じ形（読み終えたら先頭を 1 件送り、その返答を読む）でつなぐ。 */
function home(mix: boolean) {
  const queue = new MessageQueue(),
    sent: string[] = [],
    heard: string[] = [],
    synth: { text: string; resolve(): void }[] = []
  let state = 'idle',
    chunks: string[] = [],
    endSound: (() => void) | null = null,
    lateEnd: (() => void) | null = null
  const audio = {
    src: '',
    duration: 1,
    onplaying: null as null | (() => void),
    onended: null as null | (() => void),
    onerror: null,
    play: async () => {
      endSound = lateEnd = audio.onended
      audio.onplaying?.()
    },
    pause: () => {
      endSound = null
    },
    load: () => {},
    removeAttribute: () => {},
  }
  const context = {
    state: 'running',
    destination: {},
    decodeAudioData: async () => ({ duration: 1 }),
    createGain: () => ({ gain: { value: 1 }, connect() {}, disconnect() {} }),
    createBufferSource: () => {
      const node = {
        onended: null as null | (() => void),
        connect() {},
        disconnect() {},
        start() {
          endSound = lateEnd = node.onended
        },
        stop() {
          endSound = null
        },
      }
      return node
    },
  }
  const player = createVoicePlayer({
    fetcher: fetch,
    audio: audio as unknown as HTMLAudioElement,
    createUrl: () => 'blob:x',
    revokeUrl: () => {},
    // 打ち切りを無視して遅れて返る合成（いちばん悪い場合）。
    synthesize: (text) => new Promise((resolve) => synth.push({ text, resolve: () => resolve(new Blob(['x'])) })),
    mixer: { enabled: () => mix, context: async () => context as unknown as AudioContext, gain: () => 1 },
  })
  const turn = createSpeechTurn({
    speaking: () => state === 'speaking',
    silence: () => player.cancel(),
    clear: () => {
      chunks = []
    },
    queue,
    done: () => {
      state = 'done'
      const next = queue.take()
      if (!next) return
      sent.push(next.text)
      queue.settle(next.id)
      read(next.text)
    },
  })
  function read(name: string) {
    chunks = reply(name)
    state = 'speaking'
    player.speak(chunks, {
      onSentence: (_i, text) => heard.push(text.slice(0, 2)),
      onEnd: turn.finish,
      onError: (code) => {
        throw Error(code)
      },
    })
  }
  const synthesized = async () => {
    for (const s of synth.splice(0)) s.resolve()
    await tick()
  }
  const soundEnds = async () => {
    const end = endSound
    endSound = null
    end?.()
    await tick()
  }
  const finishAll = async () => {
    for (let i = 0; i < 20; i++) {
      await synthesized()
      await soundEnds()
    }
  }
  return {
    queue,
    sent,
    heard,
    turn,
    read,
    synthesized,
    soundEnds,
    finishAll,
    lateEnd: () => lateEnd,
    state: () => state,
    chunks: () => chunks,
  }
}

describe.each([
  ['HTMLAudio', false],
  ['Web Audio', true],
])('読み上げをスキップ（%s）', (_name, mix) => {
  const rest = ['い0', 'い1', 'い2', 'ろ0', 'ろ1', 'ろ2']
  async function start() {
    const h = home(mix)
    h.queue.add('い', 0)
    h.queue.add('ろ', 0)
    h.read('あ')
    return h
  }
  it('合成中: 遅れて届いた音を鳴らさず、送信待ちを順に 1 回ずつ読む', async () => {
    const h = await start()
    h.turn.skip()
    expect(h.sent).toEqual(['い'])
    await h.finishAll()
    expect(h.heard).toEqual(rest)
    expect(h.sent).toEqual(['い', 'ろ'])
    expect(h.state()).toBe('done')
  })
  it('再生中: 残りの区切りを全部飛ばす', async () => {
    const h = await start()
    await h.synthesized()
    expect(h.heard).toEqual(['あ0'])
    h.turn.skip()
    expect(h.sent).toEqual(['い'])
    await h.finishAll()
    expect(h.heard).toEqual(['あ0', ...rest])
    expect(h.sent).toEqual(['い', 'ろ'])
  })
  it('終了直前: 終わりの通知と重なっても次へ進むのは 1 回だけ', async () => {
    const h = await start()
    for (let i = 0; i < 2; i++) {
      await h.synthesized()
      await h.soundEnds()
    }
    await h.synthesized()
    expect(h.heard).toEqual(['あ0', 'あ1', 'あ2'])
    const late = h.lateEnd()
    // 音は終わったが、読み終えた処理がまだ動いていない間に押す。
    late?.()
    h.turn.skip()
    late?.()
    expect(h.sent).toEqual(['い'])
    await h.finishAll()
    expect(h.heard).toEqual(['あ0', 'あ1', 'あ2', ...rest])
    expect(h.sent).toEqual(['い', 'ろ'])
  })
  it('送信待ちが無ければ読み終えた状態になり、連打は何もしない', async () => {
    const h = home(mix)
    h.read('あ')
    h.turn.skip()
    h.turn.skip()
    await h.finishAll()
    expect([h.state(), h.heard, h.chunks()]).toEqual(['done', [], []])
  })
})

it('読み上げの途中で保留にした送信待ちは解き、ほかの理由の保留は残す', () => {
  for (const [held, after] of [
    ['speech', null],
    ['failed', 'failed'],
  ] as const) {
    const queue = new MessageQueue()
    queue.add('い', 0)
    queue.hold(held)
    let speaking = true
    createSpeechTurn({
      speaking: () => speaking,
      silence: () => {},
      clear: () => {},
      queue,
      done: () => {
        speaking = false
      },
    }).skip()
    expect([queue.held, speaking]).toEqual([after, false])
  }
})

it('素早い連打は 1 回の操作とみなし、すぐ読み始めた次の発言を飛ばさない', () => {
  let time = 1000,
    done = 0
  const { skip } = createSpeechTurn({
    // 次の発言（通知など）がその場で読まれ始める、いちばん悪い場合。
    speaking: () => true,
    silence: () => {},
    clear: () => {},
    queue: new MessageQueue(),
    done: () => done++,
    now: () => time,
  })
  const press = (after: number) => {
    time += after
    skip()
    return done
  }
  expect(press(0)).toBe(1)
  // 続けて押している間は、初めの 1 回から時間がたっても同じ操作。
  expect([press(180), press(400), press(400)]).toEqual([1, 1, 1])
  // 間を空けて押せば、次の発言をスキップできる。
  expect(press(600)).toBe(2)
})
