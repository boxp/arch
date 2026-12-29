// 声に要る 3 つのファイル。コハコ G は家の非公開の口、読みのモデルと辞書は家の画面と同じ置き場所。
import { catalog } from 'chibi-runtime'
import { VOICE_G_SHA256, VOICE_G_SIZE } from '../../../../apps/kohako-studio/web/src/home/voice-g.ts'

const yomi = catalog.models.find((m) => m.name === 'chibi-yomi')
const file = (type) => {
  const { file, size, sha256 } = yomi.files.find((f) => f.type === type)
  return { path: `../../chibi/chibi-yomi/${file}`, size, sha256 }
}
export const VOICE_FILES = [{ path: 'voice-g', size: VOICE_G_SIZE, sha256: VOICE_G_SHA256 }, file('int4'), file('words')]
export { nameReadings } from '../../../../apps/kohako-studio/web/src/home/chibi.ts'
