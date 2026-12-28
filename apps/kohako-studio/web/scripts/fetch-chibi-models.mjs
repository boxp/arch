// BOXP-1320 / BOXP-1388: chibi-tts の合成と chibi-asr の認識を端末で行うためのモデルを、画像のビルドで同じ家のサイト（/kohako/chibi/）へ同梱する。
// chibi-runtime の catalog が固定する Hugging Face の revision から取り、サイズと SHA-256 が合わなければ失敗する。
// 使い方: node scripts/fetch-chibi-models.mjs <出力先 (dist/chibi)>
import { createHash } from 'node:crypto'
import { mkdir, writeFile } from 'node:fs/promises'
import { dirname, join } from 'node:path'
import { catalog } from 'chibi-runtime'
import { catalog as asrCatalog } from 'chibi-runtime-asr'

const out = process.argv[2]
if (!out) throw new Error('usage: fetch-chibi-models.mjs <out-dir>')
// 家の画面が読むのは chibi-tts int4 と、その読みを出す chibi-yomi int4 と英単語辞書、認識用の chibi-asr int8 だけ。
// 認識は読み上げと別の版の chibi-runtime（別名 chibi-runtime-asr）で動くので、その版の catalog から取る。
const wanted = [
  [catalog, 'chibi-tts', ['int4']],
  [catalog, 'chibi-yomi', ['int4', 'words']],
  [asrCatalog, 'chibi-asr', ['int8']],
]
for (const [from, name, types] of wanted) {
  const entry = from.models.find((m) => m.name === name)
  if (!entry?.revision) throw new Error(`${name} has no pinned revision in chibi-runtime's catalog`)
  for (const type of types) {
    const file = entry.files.find((f) => f.type === type)
    if (!file) throw new Error(`${name} has no ${type} file in the catalog`)
    const url = `https://huggingface.co/${entry.repository}/resolve/${entry.revision}/${file.file}`
    const response = await fetch(url)
    if (!response.ok) throw new Error(`${url}: ${response.status}`)
    const bytes = new Uint8Array(await response.arrayBuffer())
    const sha256 = createHash('sha256').update(bytes).digest('hex')
    if (bytes.length !== file.size || sha256 !== file.sha256)
      throw new Error(`${url}: ${bytes.length} bytes sha256 ${sha256}, want ${file.size} bytes sha256 ${file.sha256}`)
    const path = join(out, name, file.file)
    await mkdir(dirname(path), { recursive: true })
    await writeFile(path, bytes)
    console.log(`${path} ${file.size} ${sha256}`)
  }
}
