// BOXP-1364: 設定で選べる「動画の姿」。既定は今の姿（rig）。仕様 vault Projects/kohako-home/video-avatar-spec.md「第10版」〜「第12版」。
// 動画と口の座標は公開リポジトリに入れず、BFF の非公開の保存領域から本人だけが読む（avatar-set.ts）。
import { cueForSentence } from '../live2d/acting'
import { must } from '../must'

export type Avatar = 'rig' | 'video'
export const AVATAR_KEY = 'kohako-home-avatar'
export const STALL_MS = 4000,
  LOAD_MS = 60000
const FPS = 24,
  W = 736,
  H = 1384
export const parseAvatar = (raw: string | null): Avatar => (raw === 'video' ? 'video' : 'rig')
export const forcedRig = (search: string) => new URLSearchParams(search).get('avatar') === 'rig'

// ---- どちらの姿を出すか ----
export type FailReason = 'load' | 'alpha' | 'stall' | 'play'
export type AvatarState = { phase: 'rig' | 'loading' | 'video' | 'failed'; seq: number; reason?: FailReason }
export type AvatarEvent =
  | { type: 'choose'; avatar: Avatar }
  | { type: 'painted'; seq: number }
  | { type: 'failed'; seq: number; reason: FailReason }
export const initialAvatar: AvatarState = { phase: 'rig', seq: 0 }
/** seq はやり直しごとに増やし、前の回の遅い通知を捨てる。 */
export function nextAvatar(s: AvatarState, e: AvatarEvent): AvatarState {
  if (e.type === 'choose') {
    if (e.avatar === 'rig') return { phase: 'rig', seq: s.seq + 1 }
    return s.phase === 'loading' || s.phase === 'video' ? s : { phase: 'loading', seq: s.seq + 1 }
  }
  if (e.seq !== s.seq || (s.phase !== 'loading' && s.phase !== 'video')) return s
  return e.type === 'painted' ? { phase: 'video', seq: s.seq } : { phase: 'failed', seq: s.seq, reason: e.reason }
}
export const videoVisible = (s: AvatarState, x: { forced: boolean; reduced: boolean; arrival: string }) =>
  s.phase === 'video' && !x.forced && !x.reduced && x.arrival === 'home'

// ---- 動きの選び方 ----
/** 待機のしぐさ。CALM（目を閉じて息をする動き）は一巡に 1 つだけ。 */
export const LIVELY = ['peek', 'lean', 'tilt', 'look', 'chest', 'down'] as const,
  CALM = ['idle', 'breathe'] as const
const GESTURES = [...LIVELY, ...CALM] as const
export const MOTIONS = ['rest', 'talk', 'think', 'joy', 'bow', 'shy', ...GESTURES] as const
export type Motion = (typeof MOTIONS)[number]
/** 読む順。最初の待機が一巡する前に、しぐさを 1 本用意する。 */
const PRELOAD: readonly Motion[] = [
  'rest',
  'think',
  'peek',
  'talk',
  'tilt',
  'joy',
  'look',
  'lean',
  'bow',
  'shy',
  'chest',
  'down',
  'idle',
  'breathe',
]
export function motionFor(
  state: 'idle' | 'listening' | 'thinking' | 'speaking' | 'done' | 'approval' | 'failed' | 'offline' | 'stopped',
  sentence: string,
): Motion {
  if (state === 'thinking') return 'think'
  if (state !== 'speaking') return 'rest'
  const { emotion, gesture } = cueForSentence(sentence)
  if (gesture === 'joy') return 'joy'
  if (emotion === 'shy') return 'shy'
  if (emotion === 'troubled' || (emotion === 'smile' && gesture === 'nod')) return 'bow'
  return 'talk'
}
/** 始めたら最後まで流す、感情の動き。 */
const ONE_SHOTS: readonly Motion[] = ['joy', 'bow', 'shy']
const resting = (m: Motion) => m === 'rest' || (GESTURES as readonly Motion[]).includes(m)
/** 予約した感情の動きを、これより後には始めない。 */
export const ONCE_MS = 10000
export type Need = { base: Motion; once: Motion | null; cancel: boolean }
/** base は続ける動き、once は 1 回だけ流す感情の動き。cancel は待っている once を捨てる。 */
export function needFor(state: Parameters<typeof motionFor>[0], sentence: string): Need {
  const m = motionFor(state, sentence),
    once = ONE_SHOTS.includes(m) ? m : null
  return { base: once ? 'talk' : m, once, cancel: state !== 'speaking' && state !== 'done' && state !== 'idle' }
}
/** 次の立ち姿で移る先。今のままでよければ null。 */
export function targetMotion(p: {
  mode: Motion
  base: Motion
  once: { motion: Motion; at: number } | null
  now: number
  ready: { has(m: Motion): boolean }
}): Motion | null {
  if (p.once && p.now - p.once.at <= ONCE_MS && p.ready.has(p.once.motion)) return p.once.motion
  if (p.base === 'rest') return resting(p.mode) ? null : 'rest'
  if (p.ready.has(p.base)) return p.base === p.mode ? null : p.base
  return ONE_SHOTS.includes(p.mode) ? 'rest' : null
}
/**
 * 次に読む 1 本。読んでいる途中なら null。lite（通信量の節約）では会話の動きを先読みせず、
 * 待機の立ち姿 1 回（fresh）につき、しぐさを 1 本だけ足す。
 */
export function nextLoad(p: {
  lite: boolean
  fresh: boolean
  gestures: boolean
  mode: Motion
  wanted: Motion
  asked: { has(m: Motion): boolean }
  loaded: { has(m: Motion): boolean }
}): Motion | null {
  if (p.lite && !(p.fresh && p.mode === 'rest' && p.wanted === 'rest')) return null
  const order = PRELOAD.filter((m) => m === 'rest' || (resting(m) ? p.gestures : !p.lite))
  if (order.some((m) => p.asked.has(m) && !p.loaded.has(m))) return null
  // 姿を往復すると asked は空に戻るが、届いた動画は残っている。
  return order.find((m) => !p.asked.has(m) && !p.loaded.has(m)) ?? null
}
/** 実時間より速くはしない。slow は、原画より速く送っている区間（始め以上・終わり未満のコマ）。 */
export const rateAt = (k: number, slow: readonly [number, number][] | undefined) =>
  slow?.some(([a, b]) => k >= a && k < b) ? 2 / 3 : 1
/** 続ける動きのくり返し。区間の終わりのコマなら戻る先、そうでなければ null。飛び越えた後は姿勢が違うので戻らない。 */
export const loopBack = (k: number, loop: readonly [number, number] | undefined) =>
  loop && k >= loop[1] && k <= loop[1] + 2 ? loop[0] : null
/** 戻り道で次に移る組 [移るコマ, 移り先]。描画が落ちて数コマおきにしか描けない時は、次に描くまでに過ぎる分も見る。 */
export const nextHop = (next: readonly number[], k: number, gap: number): [number, number] | null => {
  const last = Math.min(k + Math.min(gap, 12), next.length)
  for (let j = k; j < last; j++) if (next[j] !== j + 1) return [j, next[j]]
  return null
}
/** 前の絵と短く重ねてよいか。顔が揃わない絵どうしを重ねると、口が顔から外れて見える。 */
export const aligned = (a: Mouth | null | undefined, b: Mouth | null | undefined) =>
  !!a &&
  !!b &&
  Math.hypot(a[0] - b[0], a[1] - b[1]) <= 2.5 &&
  Math.abs(a[2] - b[2]) <= (1.5 * Math.PI) / 180 &&
  Math.abs((a[5] ?? 1) - (b[5] ?? 1)) <= 0.03
const PEEKS: readonly (Motion | null)[] = ['peek', 'lean']
/** 続けて出さない組: 同じしぐさ、覗き込みどうし。 */
const clash = (a: Motion | null, b: Motion) => a === b || (PEEKS.includes(a) && PEEKS.includes(b))
/** しぐさの一巡。覗き込み 2 種は隣り合わず、CALM は真ん中（3〜5 番目）に 1 つ。前の巡の終わりとも同じ決まりを保つ。 */
export function idleRound(calm: Motion, last: Motion | null, random: () => number): Motion[] {
  for (;;) {
    const round: Motion[] = [...LIVELY]
    for (let i = round.length - 1; i > 0; i--) {
      const j = Math.floor(random() * (i + 1))
      ;[round[i], round[j]] = [round[j], round[i]]
    }
    round.splice(2 + Math.floor(random() * 3), 0, calm)
    if (!round.some((m, i) => clash(i ? round[i - 1] : last, m))) return round
  }
}
/** 静かな立ち姿としぐさを交互に。peek は次の候補を見るだけで、流し始めた時に used で消す。 */
export function createIdlePlan(random: () => number = Math.random) {
  let round: Motion[] = [],
    count = 0,
    last: Motion | null = null,
    /** 前に目を閉じる動きを出してから挟んだしぐさの数。 */
    since = 4
  // 届いていないしぐさを飛ばしても、並びの決まりを守る
  const fits = (m: Motion) => !clash(last, m) && (since >= 4 || !CALM.some((c) => c === m))
  const refill = () => {
    round = idleRound(CALM[count++ % CALM.length], last, random)
  }
  return {
    next(now: Motion, ready: { has(m: Motion): boolean }): Motion {
      if (now !== 'rest') return 'rest'
      const pick = () => round.find((m) => fits(m) && ready.has(m))
      if (!pick() && GESTURES.some((m) => fits(m) && ready.has(m))) refill()
      return pick() ?? 'rest'
    },
    used(m: Motion) {
      if (!round.includes(m)) return
      round = round.filter((x) => x !== m)
      last = m
      since = CALM.some((c) => c === m) ? 0 : since + 1
    },
  }
}

// ---- 素材 ----
/**
 * 口の位置: [x, y, 傾き, 肌の色, 縦の縮み, 顔の大きさ, 動画に描かれている閉じた口の x, y, 傾き]。
 * 後ろの 3 つは、動画の口が顔に対してずれているコマだけにある。null は口を描かないコマ。
 */
export type Mouth = [number, number, number, string, number?, number?, number?, number?, number?]
export type Track = {
  track: (Mouth | null)[]
  end: unknown[]
  next: number[]
  slow?: [number, number][]
  loop?: [number, number]
}
type Clip = { name: Motion; blob: Blob; track: Track }

// ---- 口 ----
/** 文から推定した母音の値（幅は 1 が中立）を、[開き, 横幅 -1〜1] へ直す。 */
export function visemeMouth(v: { open: number; width: number }): [number, number] {
  if (v.open < 0.03) return [0, 0]
  return [Math.min(1, v.open * 0.85), Math.max(-1, Math.min(1, (v.width - 1) * 5)) + 0]
}
/** 鳴っている声の波形 → [開き, 横幅]。音量設定の手前から取り、音の出方には触れない。 */
export function createVoiceTap() {
  let analyser: AnalyserNode | null = null,
    context: AudioContext | null = null,
    live: AudioNode | null = null,
    open = 0,
    wide = 0,
    last = 0
  let wave = new Float32Array(0),
    spectrum = new Float32Array(0)
  return {
    tap(node: AudioNode) {
      live = null
      if (context !== node.context) {
        context = node.context as AudioContext
        analyser = context.createAnalyser()
        analyser.fftSize = 1024
        analyser.smoothingTimeConstant = 0.35
        wave = new Float32Array(analyser.fftSize)
        spectrum = new Float32Array(analyser.frequencyBinCount)
      }
      node.connect(must(analyser))
      live = node
    },
    /** 読み上げていない時に呼ぶ。次の声の波形が来るまで推定値を使う。 */
    clear() {
      live = null
      open = wide = 0
    },
    read(now: number): [number, number] | null {
      if (!live || !analyser || context?.state !== 'running') return null
      analyser.getFloatTimeDomainData(wave)
      analyser.getFloatFrequencyData(spectrum)
      const hz = context.sampleRate / analyser.fftSize
      const band = (a: number, b: number) => {
        let sum = 0
        for (let i = Math.ceil(a / hz); i < b / hz; i++) sum += 10 ** (spectrum[i] / 10)
        return sum
      }
      const rms = Math.sqrt(wave.reduce((s, v) => s + v * v, 0) / wave.length),
        high = band(1800, 3600),
        low = band(250, 1200)
      const o = Math.min(1, Math.max(0, (rms - 0.008) / 0.33)) ** 0.75,
        ratio = high > 0 && low > 0 ? Math.log10(high / low) : -1.7,
        w = Math.max(-1, Math.min(1, (ratio + 1.5) / 0.9)),
        dt = Math.min(0.25, (now - last) / 1000)
      last = now
      open += (o - open) * (1 - Math.exp(-dt / (o > open ? 0.018 : 0.05)))
      wide += (w - wide) * (1 - Math.exp(-dt / 0.06))
      return [open < 0.03 ? 0 : open, wide]
    },
  }
}

/**
 * 動画だけが止まっている時間。画面の描画（rAF）ごとに数え、1 回は 0.25 秒まで。
 * 端末が混んで画面全体が止まった間は今の姿でも描けないので、動画の故障にしない。
 */
export function createStallClock() {
  let last: number | null = null,
    quiet = 0
  return {
    tick(now: number) {
      if (last !== null) quiet += Math.min(250, Math.max(0, now - last))
      last = now
    },
    painted() {
      quiet = 0
    },
    reset() {
      last = null
      quiet = 0
    },
    quiet: () => quiet,
  }
}

type FrameVideo = HTMLVideoElement & { frameCallback?: number }
type Loaded = Clip & { video?: FrameVideo }
/** 動画を描く部品。画面に出すかどうかは親が決める。 */
export function createVideoAvatar(deps: {
  canvas: HTMLCanvasElement
  fade: HTMLCanvasElement
  request(name: Motion): void
  mouth(now: number): [number, number]
  /** 待機のしぐさを流すか。OFF なら静かな立ち姿だけ。 */
  gestures(): boolean
  onPainted(): void
  onFailed(reason: FailReason): void
}) {
  const { canvas, fade } = deps
  for (const c of [canvas, fade]) Object.assign(c, { width: W, height: H })
  const ctx = must(canvas.getContext('2d')),
    old = must(fade.getContext('2d'))
  const tag = document.createElement('canvas')
  Object.assign(tag, { width: 160, height: 2 })
  const tagCtx = must(tag.getContext('2d', { willReadFrequently: true }))
  // 次のコマの下書き。番号を読めた時だけ base と入れ替える。
  let base = document.createElement('canvas'),
    spare = document.createElement('canvas')
  for (const c of [base, spare]) Object.assign(c, { width: W, height: H })
  // base: 口を描く前のコマ。頭出しや切替で次のコマが来ない間も、この上で口だけを動かす。
  const clips = new Map<Motion, Loaded>(),
    asked = new Set<Motion>()
  let running = false,
    mode: Motion = 'rest',
    active: FrameVideo | null = null,
    wanted: Motion = 'rest',
    once: { motion: Motion; at: number } | null = null,
    rush = false,
    hop = -1,
    seen = -1,
    pending = false,
    lastTrack: Mouth | null = null,
    held: Mouth | null = null,
    upcoming: Motion = 'rest',
    alphaChecked = false,
    /** 今の立ち姿で、まだ新しいしぐさを頼んでいない。 */
    fresh = true,
    composedAt = 0,
    tick = 0
  const idlePlan = createIdlePlan(),
    stall = createStallClock()
  const stats = { motion: 'rest' as Motion, frame: -1, open: 0, wide: 0, painted: 0, composed: 0, misread: 0 }

  function ask(name: Motion) {
    if (clips.has(name) || asked.has(name)) return
    asked.add(name)
    deps.request(name)
  }
  function video(name: Motion): FrameVideo {
    const c = must(clips.get(name))
    if (c.video) return c.video
    const v: FrameVideo = document.createElement('video')
    c.video = v
    Object.assign(v, { muted: true, playsInline: true, preload: 'auto', src: URL.createObjectURL(c.blob) })
    v.onended = () => {
      if (active === v) after()
    }
    v.onerror = () => {
      if (active === v) deps.onFailed('play')
    }
    return v
  }
  function release(c: Loaded) {
    const v = c.video
    if (!v) return
    v.onended = v.onerror = null
    v.pause()
    URL.revokeObjectURL(v.src)
    v.removeAttribute('src')
    v.load()
    c.video = undefined
  }
  /** 使わない動画の復号器は手放す。 */
  function trim(keep: Motion[]) {
    for (const [name, c] of clips) if (name !== 'rest' && !keep.includes(name)) release(c)
  }
  function plan() {
    if (wanted !== 'rest' && clips.has(wanted)) upcoming = wanted
    else upcoming = deps.gestures() ? idlePlan.next(mode, clips) : 'rest'
    if (clips.has(upcoming)) video(upcoming)
  }
  const target = () => targetMotion({ mode, base: wanted, once, now: performance.now(), ready: clips })
  /** 終端 = 立ち姿。 */
  function after() {
    const next = target() ?? (ONE_SHOTS.includes(mode) ? 'rest' : null)
    if (next !== null) return begin(next)
    if (resting(mode)) {
      if (upcoming !== mode) return begin(upcoming, true)
      plan()
    }
    if (!active) return
    active.currentTime = 0
    play(active)
  }
  function play(v: FrameVideo) {
    v.play().catch((e: unknown) => {
      if (active === v && running && !(e instanceof Error && e.name === 'AbortError')) deps.onFailed('play')
    })
  }
  function dropFade() {
    for (const a of fade.getAnimations()) a.cancel()
    held = null
  }
  /** 直前の画面を重ねて短く消す。口だけは抜いて二重にしない。 */
  function hold() {
    old.clearRect(0, 0, W, H)
    old.drawImage(canvas, 0, 0)
    if (lastTrack) {
      old.save()
      old.translate(lastTrack[0], lastTrack[1])
      old.rotate(lastTrack[2])
      old.scale(lastTrack[5] ?? 1, lastTrack[5] ?? 1)
      old.clearRect(-19, -9, 38, 25)
      old.restore()
    }
    dropFade()
    held = lastTrack
    pending = true
  }
  function begin(name: Motion, smooth = false) {
    const last = active,
      from = mode
    if (last) {
      if (!smooth) hold()
      last.pause()
      if (last.frameCallback !== undefined) last.cancelVideoFrameCallback(last.frameCallback)
    }
    mode = name
    if (name === 'rest') fresh = true
    if (once?.motion === name) once = null
    rush = false
    hop = -1
    seen = -1
    const v = video(name)
    active = v
    v.playbackRate = 1
    if (v.currentTime) v.currentTime = 0
    if (last && last !== v) last.currentTime = 0
    v.frameCallback = v.requestVideoFrameCallback(paint)
    play(v)
    idlePlan.used(name)
    plan()
    trim([name, from, upcoming])
  }
  /** 動画の下端に埋めたコマ番号。通知の時刻ではなく、描いた画素から読む。 */
  function frameNo(): number {
    tagCtx.clearRect(0, 0, 160, 2)
    tagCtx.drawImage(spare, 0, 1366, 160, 2, 0, 0, 160, 2)
    const d = tagCtx.getImageData(0, 0, 160, 1).data
    let k = 0,
      parity = 0
    for (let i = 0; i < 10; i++)
      if (d[(i * 16 + 8) * 4] > 127) {
        parity ^= 1
        if (i < 9) k |= 1 << i
      }
    return parity || d[8 * 4 + 3] < 200 ? -1 : k
  }
  /** 閉じた口: 動画の口元だけを、顔に合わせた中心と傾きへ移し、横に縮めて描く。 */
  function closedMouth([x, y, a, , v = 1, s = 1, px = x, py = y, pa = a]: Mouth) {
    ctx.save()
    ctx.translate(x, y)
    ctx.rotate(a)
    ctx.beginPath()
    ctx.ellipse(0, 0, 21 * s, 8 * v * s, 0, 0, 7)
    ctx.clip()
    ctx.scale(0.92, 1)
    ctx.rotate(-pa)
    ctx.drawImage(base, -px, -py)
    ctx.restore()
  }
  function openMouth([x, y, a, skin, v = 1, s = 1]: Mouth, o: number, w: number) {
    ctx.save()
    ctx.translate(x, y)
    ctx.rotate(a)
    ctx.scale(s, v * s)
    const g = ctx.createRadialGradient(0, 0, 0, 0, 0, 1)
    g.addColorStop(0, skin)
    g.addColorStop(0.72, skin)
    g.addColorStop(1, `${skin}00`)
    ctx.save()
    ctx.translate(0, 1)
    ctx.scale(21, 8)
    ctx.fillStyle = g
    ctx.fillRect(-1, -1, 2, 2)
    ctx.restore()
    const half = 9.8 + w * (w > 0 ? 1 : 2.1) - o * 1.2,
      top = -2.6 - o * 1.1,
      h = 2 + o ** (1.3 - Math.min(w, 0) * 0.25) * (4.8 - Math.abs(w) * (w > 0 ? 1.3 : 1.45)),
      sag = 1.3 - o * 0.5
    ctx.beginPath()
    ctx.moveTo(-half, top)
    ctx.quadraticCurveTo(0, top + 2 * sag, half, top)
    ctx.bezierCurveTo(half * 0.86, top + h * 1.18, half * 0.36, top + h * 1.3, 0, top + h * 1.3)
    ctx.bezierCurveTo(-half * 0.36, top + h * 1.3, -half * 0.86, top + h * 1.18, -half, top)
    ctx.closePath()
    const c = ctx.createLinearGradient(0, top, 0, top + h * 1.25)
    c.addColorStop(0, '#5d2434')
    c.addColorStop(0.34, '#b14559')
    c.addColorStop(0.62, '#f0758a')
    c.addColorStop(1, '#ee7488')
    ctx.fillStyle = c
    ctx.fill()
    ctx.lineJoin = 'round'
    ctx.strokeStyle = '#8a3f4c'
    ctx.lineWidth = 0.8
    ctx.stroke()
    ctx.beginPath()
    ctx.moveTo(-half - 0.6, top - 0.5)
    ctx.quadraticCurveTo(0, top + 2 * sag - 0.2, half + 0.6, top - 0.5)
    ctx.strokeStyle = '#3d1a28'
    ctx.lineWidth = 1.5
    ctx.lineCap = 'round'
    ctx.stroke()
    ctx.restore()
  }
  function compose(now: number) {
    const [o, w] = deps.mouth(now)
    ctx.clearRect(0, 0, W, H)
    ctx.drawImage(base, 0, 0)
    if (lastTrack) {
      if (o) openMouth(lastTrack, o, w)
      else closedMouth(lastTrack)
    }
    composedAt = performance.now()
    Object.assign(stats, { open: o, wide: w, composed: stats.composed + 1 })
  }
  /** 動画の次のコマが遅れている時だけ、口を描き直す。 */
  function keepMouth(now: number) {
    if (!running) return
    tick = requestAnimationFrame(keepMouth)
    stall.tick(now)
    if (stats.painted && performance.now() - composedAt > 60 && (stats.open || deps.mouth(now)[0])) compose(now)
  }
  /** 同じ動画の中の、姿勢がそろうコマへ移る。 */
  function jump(v: FrameVideo, k: number) {
    hop = k
    seen = -1
    hold()
    v.currentTime = (k + 0.5) / FPS
  }
  function paint(now: number) {
    const v = active,
      clip = clips.get(mode)
    if (!v || !clip || !running) return
    v.frameCallback = v.requestVideoFrameCallback(paint)
    const next = must(spare.getContext('2d'))
    next.clearRect(0, 0, W, H)
    next.drawImage(v, 0, 0, W, H)
    const k = frameNo(),
      t = clip.track.track[k]
    if (!alphaChecked) {
      if (next.getImageData(0, 0, 1, 1).data[3] > 5) return deps.onFailed('alpha')
      alphaChecked = true
    }
    // 番号を読めない絵に前の口を重ねない。直前の絵と口の組のまま待つ（続けば親が停止とみなす）。
    if (k < 0) {
      stats.misread++
      return
    }
    next.clearRect(0, 1352, W, 32)
    ;[base, spare] = [spare, base]
    lastTrack = t ?? null
    compose(now)
    const gap = seen < 0 ? 1 : Math.max(1, k - seen)
    seen = k
    const rate = rateAt(k, clip.track.slow)
    if (v.playbackRate !== rate) v.playbackRate = rate
    // 描画が遅れて顔が動いた後まで、前の顔を残さない。
    if (held && !aligned(t, held)) {
      dropFade()
      pending = false
    }
    if (pending) {
      pending = false
      fade.animate([{ opacity: 1 }, { opacity: 0 }], 120)
    }
    Object.assign(stats, { motion: mode, frame: k, painted: stats.painted + 1 })
    stall.painted()
    deps.onPainted()
    if (target() === null) {
      const back = loopBack(k, clip.track.loop)
      if (back === null) hop = -1
      else if (hop !== back) jump(v, back)
      return
    }
    const whole = ONE_SHOTS.includes(mode) && !rush
    if (clip.track.end[k] && (!whole || k > clip.track.track.length / 2)) return after()
    if (whole) return
    const way = nextHop(clip.track.next, k, gap)
    if (way && hop !== way[1] && aligned(clip.track.track[way[0]], clip.track.track[way[1]])) jump(v, way[1])
  }
  return {
    start() {
      if (running) return
      running = true
      stall.reset()
      stats.painted = 0
      tick = requestAnimationFrame(keepMouth)
      ask('rest')
      if (clips.has('rest')) begin('rest', true)
    },
    stop() {
      running = false
      cancelAnimationFrame(tick)
      for (const c of clips.values()) release(c)
      active = null
      once = null
      lastTrack = null
      dropFade()
      pending = false
      mode = 'rest'
      alphaChecked = false
      asked.clear()
      ctx.clearRect(0, 0, W, H)
      old.clearRect(0, 0, W, H)
    },
    receive(clip: Clip) {
      if (!asked.has(clip.name)) return
      clips.set(clip.name, clip)
      if (!running) return
      if (!active) {
        if (clip.name === 'rest') begin('rest', true)
      } else if (clip.name === wanted) video(clip.name)
      else if (wanted === 'rest' && upcoming === 'rest' && resting(clip.name)) plan()
    },
    refused(name: Motion) {
      asked.delete(name)
      fresh = true
      if (name === 'rest' && running && !active) deps.onFailed('load')
    },
    /** 切替は次の立ち姿で行う。速さは変えない。 */
    choose(need: Need) {
      wanted = need.base
      if (need.cancel) {
        once = null
        rush = true
      }
      if (!running) return
      ask(wanted)
      if (need.once) {
        ask(need.once)
        if (mode !== need.once) once = { motion: need.once, at: performance.now() }
      }
      const next = target()
      if (active && next !== null) video(next)
    },
    /** 待機が動き出した後に、残りを 1 本ずつ頼む。 */
    preload(lite: boolean) {
      if (!active) return
      const next = nextLoad({ lite, fresh, gestures: deps.gestures(), mode, wanted, asked, loaded: clips })
      if (!next) return
      fresh = false
      ask(next)
    },
    pause(on: boolean) {
      if (!running) return
      if (on) active?.pause()
      else {
        stall.reset()
        if (active) play(active)
      }
    },
    /** 画面は描けているのに、動画が進んでいない時間（ms）。 */
    quiet: stall.quiet,
    get waiting() {
      return running && !active
    },
    report: () => ({
      ...stats,
      mode,
      wanted,
      goal: active ? target() : null,
      once: once?.motion ?? null,
      rate: active?.playbackRate ?? 1,
      upcoming,
      clips: [...clips.keys()],
      videos: [...clips.values()].filter((c) => c.video).length,
    }),
  }
}
