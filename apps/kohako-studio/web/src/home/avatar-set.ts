// BOXP-1364: 動画の姿の素材を、BFF の非公開の保存領域（本人だけ）から読む。名前は内容の SHA-256。
import { MOTIONS, type Motion, type Track } from './videoavatar'

/** 一式の目録。BFF の avatar-list.ts にある SHA-256 のうちの 1 つ。 */
export const AVATAR_SET = '9cc55f52c1821de3935a0472942c92c6df39ea0c7d9e79498e401e6e6648e44c'
type File = [sha256: string, bytes: number]
type Entry = { std: File; light: File; track: Track }
/** 小さい表示・通信量の節約では軽量版。 */
export const wantsLight = (x: { width: number; height: number; ratio: number; saveData: boolean }) =>
  x.saveData || x.width <= 600 || x.height * x.ratio <= 1100

/** 応答が止まった読込は、この時間で諦めて読み直す。待ち続けると残りの動きも読めない。 */
export const READ_MS = 60000
export function createAvatarSource(deps: { fetcher: typeof fetch; light(): boolean; timeoutMs?: number }) {
  let set: Promise<Map<Motion, Entry>> | null = null
  const read = async (name: string) => {
    const r = await deps.fetcher(`/kohako/api/v1/avatar/${name}`, {
      credentials: 'same-origin',
      redirect: 'error',
      signal: AbortSignal.timeout(deps.timeoutMs ?? READ_MS),
    })
    if (!r.ok) throw new Error(`avatar_${r.status}`)
    return r
  }
  async function readSet() {
    const all = (await (await read(AVATAR_SET)).json()) as Record<string, Entry>
    return new Map(MOTIONS.filter((m) => Object.hasOwn(all, m)).map((m) => [m, all[m]]))
  }
  return async (name: Motion) => {
    set ??= readSet().catch((e: unknown) => {
      set = null
      throw e
    })
    const entry = (await set).get(name)
    if (!entry) throw new Error('avatar_unknown')
    const [sha256, bytes] = deps.light() ? entry.light : entry.std,
      data = await (await read(sha256)).arrayBuffer()
    if (data.byteLength !== bytes) throw new Error('avatar_size')
    return { name, blob: new Blob([data], { type: 'video/webm' }), track: entry.track }
  }
}
