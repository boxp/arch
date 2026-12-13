// BOXP-1179 段3b: 次世代モデルの大きな腕の姿勢替え（K7 方式）の状態機械。腕 1 本ぶん。
// 仕様は vault の nextgen-acting-spec.md の R7・R8 と「状態（腕の入替、K7 方式）」、
// Lean モデルは contract/arm-swap-model/ArmSwapModel.lean（step の .req = armRequest、.tick = armTick）。
// 描く姿勢（shown）が替わるのは不透明度 0 の瞬間だけ。途中の姿勢は描かない。

/** 半周期（下がる・上がるそれぞれ）。入替全体で 0.25 秒。 */
export const ARM_HALF = 0.125
const EPS = 1e-9

export type ArmSwap<P> = {
  /** idle 止まっている・down 薄くしている（0 で target へ飛ぶ）・up 濃くしている。 */
  phase: 'idle' | 'down' | 'up'
  /** 描く姿勢。 */
  shown: P
  /** 飛ばす先（入替が無ければ shown）。 */
  target: P
  /** 腕の層の不透明度 0〜1。 */
  opacity: number
}

export const armIdle = <P>(p: P): ArmSwap<P> => ({ phase: 'idle', shown: p, target: p, opacity: 1 })

/** 大きな姿勢替えの要求。 */
export function armRequest<P>(s: ArmSwap<P>, r: P, same: (a: P, b: P) => boolean): ArmSwap<P> {
  switch (s.phase) {
    case 'idle':
      return same(r, s.shown) ? s : { phase: 'down', shown: s.shown, target: r, opacity: 1 }
    case 'down':
      // 飛ばす先だけを替える（描いている姿勢・不透明度はそのまま）。
      return { ...s, target: r }
    case 'up':
      if (same(r, s.shown)) return s
      // 不透明度 0（飛ばした直後）ならその場で替えて上がり直す。それ以外は今の不透明度から下げる。
      return s.opacity <= EPS
        ? { phase: 'up', shown: r, target: r, opacity: 0 }
        : { phase: 'down', shown: s.shown, target: r, opacity: s.opacity }
  }
}

/** 時間を進める。境目を越えた余りは次の区間へ持ち越さない（モデルと同じ）。 */
export function armTick<P>(s: ArmSwap<P>, dt: number): ArmSwap<P> {
  const d = Math.max(0, dt) / ARM_HALF
  switch (s.phase) {
    case 'idle':
      return s
    case 'down': {
      const o = s.opacity - d
      return o <= EPS ? { phase: 'up', shown: s.target, target: s.target, opacity: 0 } : { ...s, opacity: o }
    }
    case 'up': {
      const o = s.opacity + d
      return o >= 1 - EPS ? armIdle(s.shown) : { ...s, opacity: o }
    }
  }
}
