// 返事の読み上げ。会話とは独立で、ここで何が起きても送信と表示に影響しない。
// 決まりは vault Projects/is01/kohako-cui-spec.md「声（コハコ G の chibi-tts）」。
import { chunks, spokenText } from './spoken.mjs'

export const SYNTH_MS = 90_000

const REASONS = {
  'no-sound': 'この端末では音を出せません（音の装置か再生コマンドがありません）。会話はそのまま使えます。',
  login: 'ログイン切れのため、声を取れませんでした。入り直してから ^T でやり直せます。',
  fetch: '声を取れませんでした。^T でやり直せます。',
  engine: '声が止まりました。^T でやり直せます。',
  timeout: '声の合成が終わらないので止めました。^T でやり直せます。',
  play: '音の再生が止まりました。^T でやり直せます。',
}

/**
 * findPlayer(): {start(rate)} か null。loadEngine(): {speak(text) → {pcm, rate}, close(), closed: Promise}。
 * 失敗の code が REASONS にあれば、その理由を出す。
 */
export function createSpeech({ findPlayer, loadEngine, onChange = () => {}, synthMs = SYNTH_MS }) {
  let phase = 'off', reason = null, engine = null, player = null, sound = null, waiting = null
  // session は ON/OFF ごと、turn は読み上げごと。古い約束の続きが後から鳴らさないために比べる。
  let session = 0, turn = 0
  const spoken = new Set()
  const set = (next, why = null) => {
    phase = next
    reason = why
    onChange()
  }

  function silence() {
    turn++
    sound?.stop()
    sound = null
  }
  function close(next, why) {
    session++
    silence()
    waiting = null
    engine?.close()
    engine = null
    set(next, why)
  }

  async function open() {
    const mine = ++session
    set('preparing')
    let made = null
    try {
      player ??= await findPlayer()
      if (mine !== session) return
      if (!player) return close('failed', 'no-sound')
      made = await loadEngine()
      if (mine !== session) return made.close()
      engine = made
      void made.closed.then(() => {
        if (engine === made) close('failed', 'engine')
      })
      set('ready')
      if (waiting) void read(waiting)
    } catch (e) {
      if (mine === session) close('failed', REASONS[e?.code] ? e.code : 'engine')
    }
  }

  async function read(text) {
    waiting = null
    silence()
    const mine = turn, list = chunks(spokenText(text))
    if (!list.length) return set('ready')
    set('speaking')
    let timer
    try {
      for (const chunk of list) {
        const late = new Promise((_, no) => {
          timer = setTimeout(() => no(Object.assign(new Error('timeout'), { code: 'timeout' })), synthMs)
        })
        const { pcm, rate } = await Promise.race([engine.speak(chunk), late])
        clearTimeout(timer)
        if (mine !== turn) return
        sound ??= player.start(rate)
        const accepted = await sound.write(pcm)
        if (mine !== turn) return
        if (!accepted) throw Object.assign(new Error('play'), { code: 'play' })
      }
      sound.end()
      const ok = await sound.done
      if (mine !== turn) return
      if (!ok) throw Object.assign(new Error('play'), { code: 'play' })
      sound = null
      set('ready')
    } catch (e) {
      clearTimeout(timer)
      if (mine !== turn) return
      // 装置が外れたかもしれないので、次は確かめるところから。
      if (e?.code === 'play') player = null
      close('failed', REASONS[e?.code] ? e.code : 'engine')
    }
  }

  return {
    /** off / preparing / ready / speaking / failed */
    get phase() {
      return phase
    },
    get message() {
      return reason ? REASONS[reason] : ''
    },
    toggle() {
      if (phase === 'off' || phase === 'failed') void open()
      else close('off')
    },
    /** この CUI で送った発言の返事が届いた。同じ番号は 1 度だけ。OFF の間の返事は、後で ON にしても読まない。 */
    reply(id, text) {
      if (spoken.has(id)) return
      spoken.add(id)
      if (phase === 'preparing') waiting = text
      else if (phase === 'ready' || phase === 'speaking') void read(text)
    },
    /** 今の読み上げだけを止める。止めたら true。 */
    stop() {
      if (phase === 'preparing' && waiting) {
        waiting = null
        return true
      }
      if (phase !== 'speaking') return false
      silence()
      set('ready')
      return true
    },
    /** 終了の時に、音と合成のプロセスを残さない。 */
    close: () => close('off'),
  }
}
