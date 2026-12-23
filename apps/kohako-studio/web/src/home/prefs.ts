export const defaults = {
  voice: 'kohaku',
  asr: 'haas',
  volume: 100,
  mix: true,
  touch: true,
  follow: true,
  lines: true,
  intensity: 'normal',
  pinned: false,
  reducedMotion: false,
  bgMotion: true,
  chestSway: true,
  idleActs: true,
  location: false,
  noteTarget: 'home',
} as const
export type Prefs = {
  /**
   * 既定はコハク。BOXP-1029: 試用声 drama3 は撤去済みで、保存値 drama3 はコハクへ戻す。
   * BOXP-1320: chibi-mio / chibi-yamato は本人が選んだ端末だけで、端末内で合成する試用声。
   */
  voice: VoiceChoice
  /** BOXP-1388: 🎤 の認識先。既定は自宅サーバーの Haas。local は本人が選んだ端末だけで、録音を端末の外へ出さない。 */
  asr: 'haas' | 'local'
  volume: number
  mix: boolean
  touch: boolean
  follow: boolean
  lines: boolean
  intensity: 'normal' | 'subtle'
  pinned: boolean
  reducedMotion: boolean
  bgMotion: boolean
  chestSway: boolean
  idleActs: boolean
  /** BOXP-648: 送信時に現在地をコハコへ添える（既定 OFF・本人が ON にした端末だけ）。 */
  location: boolean
  /**
   * BOXP-1017 段 2: 票とノートの名前を押した時の開き方（端末ごと・既定は家の中）。前の鍵 noteOpen（BOXP-879、
   * 既定 obsidian が全端末に保存済みで本人の選択と区別できない）は読まず、新しい鍵で持つ。
   */
  noteTarget: 'home' | 'obsidian'
}
/** 読み上げ音量（0〜100 の整数 %）。範囲外・数値以外は既定に戻す。 */
export function parseVolume(raw: unknown): number {
  const n = typeof raw === 'string' && raw.trim() !== '' ? Number(raw) : raw
  return typeof n === 'number' && Number.isFinite(n) ? Math.min(100, Math.max(0, Math.round(n))) : defaults.volume
}
export const VOICE_CHOICES = ['kohaku', 'browser', 'chibi-mio', 'chibi-yamato', 'chibi-g'] as const
export type VoiceChoice = (typeof VOICE_CHOICES)[number]
/** 設定の保存値・選択肢の値 → 声。知らない値はコハク。 */
export function parseVoice(raw: unknown): VoiceChoice {
  return VOICE_CHOICES.find((v) => v === raw) ?? defaults.voice
}
/**
 * BOXP-1388: 同じ端末の別のタブが保存した 🎤 の認識先。changed() は、前に見た時から保存値が変わった時だけその値を返す。
 * 保存値が無い・壊れている・このタブの保存が失敗して古い値が残っている時は null（このタブで選んだ認識先を保つ）。
 */
export function createAsrWatch(read: () => string | null) {
  const stored = (): Prefs['asr'] | null => {
    try {
      const asr = (JSON.parse(read() ?? 'null') as { asr?: unknown } | null)?.asr
      return asr === 'local' || asr === 'haas' ? asr : null
    } catch {
      return null
    }
  }
  let seen = stored()
  return {
    /** このタブが保存した後に呼ぶ。 */
    saved: () => {
      seen = stored()
    },
    changed: () => {
      const now = stored()
      if (now === seen) return null
      seen = now
      return now
    },
  }
}
export function parsePrefs(raw: string | null): Prefs {
  try {
    const p: unknown = JSON.parse(raw ?? '{}')
    if (!p || typeof p !== 'object' || Array.isArray(p)) return { ...defaults }
    const v = p as Record<string, unknown>
    return {
      voice: parseVoice(v.voice),
      asr: v.asr === 'local' ? 'local' : defaults.asr,
      volume: parseVolume(v.volume),
      mix: typeof v.mix === 'boolean' ? v.mix : defaults.mix,
      touch: typeof v.touch === 'boolean' ? v.touch : defaults.touch,
      follow: typeof v.follow === 'boolean' ? v.follow : defaults.follow,
      lines: typeof v.lines === 'boolean' ? v.lines : defaults.lines,
      intensity: v.intensity === 'subtle' || v.intensity === 'normal' ? v.intensity : defaults.intensity,
      pinned: typeof v.pinned === 'boolean' ? v.pinned : defaults.pinned,
      reducedMotion: typeof v.reducedMotion === 'boolean' ? v.reducedMotion : defaults.reducedMotion,
      bgMotion: typeof v.bgMotion === 'boolean' ? v.bgMotion : defaults.bgMotion,
      chestSway: typeof v.chestSway === 'boolean' ? v.chestSway : defaults.chestSway,
      idleActs: typeof v.idleActs === 'boolean' ? v.idleActs : defaults.idleActs,
      location: typeof v.location === 'boolean' ? v.location : defaults.location,
      noteTarget: v.noteTarget === 'obsidian' ? 'obsidian' : defaults.noteTarget,
    }
  } catch {
    return { ...defaults }
  }
}
