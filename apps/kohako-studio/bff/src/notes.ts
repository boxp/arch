import { createHash } from 'node:crypto'

// BOXP-1017 段 2: 家の中で通常ノートを読む（Projects/kohako-home/note-preview-spec.md）。
// BFF は vault の写しを持たず、本文を保存もログもしない。

const NOTE_PATH_MAX = 1500
const NOTE_MAX_BYTES = 2 * 1024 * 1024
// 読み取り口の JSON は本文の 2 MiB に引用の分が乗るので、受け取る上限はその倍にする。
const UPSTREAM_MAX_BYTES = 2 * NOTE_MAX_BYTES + 64 * 1024

export type Note = { path: string; title: string; text: string; version: string; originalBase64?: string }
export type NoteResult =
  | { state: 'ok'; fetchedAt: string; note: Note }
  | { state: 'disabled' | 'invalid' | 'not_found' | 'too_large' | 'unavailable' }

/** 読み取り口と同じパスの検査（仕様「パスの検査」1・2）。 */
export function notePathOk(path: string): boolean {
  if (typeof path !== 'string' || path.length < 1 || path.length > NOTE_PATH_MAX || path.startsWith('/')) return false
  // biome-ignore lint/suspicious/noControlCharactersInRegex: 制御文字を拒むための検査
  if (/[\\\u0000-\u001f\u007f]/.test(path)) return false
  const parts = path.split('/')
  if (parts.some((part) => part === '' || part.startsWith('.'))) return false
  return /\.md$/i.test(parts[parts.length - 1])
}

const titleOf = (path: string) => (path.split('/').pop() ?? path).replace(/\.md$/i, '')
const versionOf = (text: string) => createHash('sha256').update(text, 'utf8').digest('hex')
const noteOf = (path: string, text: string): Note => ({ path, title: titleOf(path), text, version: versionOf(text) })

export type Notes = { note(path: string): Promise<NoteResult> }
// 未設定（空・空白だけ）なら口を作らず undefined。家の状態 API（notes/status）が「使える」と誤って返さないため。
export function createNotes(opts: { base: string; fetch: typeof fetch; now: () => number }): Notes | undefined {
  const base = opts.base.trim().replace(/\/+$/, '')
  if (!base) return undefined
  return {
    async note(path: string): Promise<NoteResult> {
      if (!notePathOk(path)) return { state: 'invalid' }
      try {
        const response = await opts.fetch(`${base}/notes?path=${encodeURIComponent(path)}`, {
          headers: { accept: 'application/octet-stream' },
          signal: AbortSignal.timeout(4000),
          redirect: 'error',
        })
        if (response.status === 404) return { state: 'not_found' }
        if (response.status === 413) return { state: 'too_large' }
        if (!response.ok || !response.body) return { state: 'unavailable' }
        const raw = response.headers.get('content-type') === 'application/octet-stream'
        const reader = response.body.getReader(),
          chunks: Uint8Array[] = []
        let size = 0
        try {
          while (true) {
            const { done, value } = await reader.read()
            if (done) break
            size += value.length
            if (size > (raw ? NOTE_MAX_BYTES : UPSTREAM_MAX_BYTES)) {
              await reader.cancel()
              return { state: 'too_large' }
            }
            chunks.push(value)
          }
        } finally {
          reader.releaseLock()
        }
        // 旧読み取り口は Accept を無視して JSON を返す。
        const bytes = Buffer.concat(chunks)
        const data: unknown = raw ? { text: bytes.toString('utf8') } : JSON.parse(bytes.toString('utf8'))
        const text = data && typeof data === 'object' ? (data as { text?: unknown }).text : undefined
        if (typeof text !== 'string') return { state: 'unavailable' }
        if (Buffer.byteLength(text, 'utf8') > NOTE_MAX_BYTES) return { state: 'too_large' }
        const note = noteOf(path, text)
        // 置換文字は元から含まれていた場合と不正バイトの区別がつかないため原本を添える。
        if (raw && text.includes('\ufffd')) note.originalBase64 = bytes.toString('base64')
        return { state: 'ok', fetchedAt: new Date(opts.now()).toISOString(), note }
      } catch {
        return { state: 'unavailable' }
      }
    },
  }
}

/** 検証用の身元に返す合成のノート。実在のノートの名前・本文は使わない。 */
const SYNTHETIC: Record<string, string> = {
  'Projects/kohako-home/verify/note-preview-a.md': [
    '# 合成のノート A',
    '',
    'これは検証用の合成のノートです。票 BOXP-90001 と [[Projects/kohako-home/verify/note-preview-b|合成のノート B]] へのリンクがあります。',
    '',
    '## 比べた表',
    '',
    '| 案 | 良い点 | 悪い点 |',
    '|---|---|---|',
    '| A | 写しが増えない | 範囲が広がる |',
    '| B | 前例がある | 時刻がずれる |',
    '',
  ].join('\n'),
  'Projects/kohako-home/verify/note-preview-b.md': [
    '---',
    'tags: [verify]',
    'status: draft',
    '---',
    '',
    '# 合成のノート B',
    '',
    'プロパティ 2 件を持つ合成のノートです。戻ると [[Projects/kohako-home/verify/note-preview-a|合成のノート A]]。',
    '',
  ].join('\n'),
  'Projects/kohako-home/verify/note-preview-long.md': Array.from(
    { length: 12 },
    (_, i) =>
      `${i === 0 ? '#' : '##'} 合成の見出し ${i + 1}\n\n${Array.from({ length: 8 }, (_, j) => `合成の段落 ${i + 1}-${j + 1}。目次と送り位置を確かめるための長い本文です。`).join('\n\n')}\n`,
  ).join('\n'),
}

export function syntheticNote(path: string): Note | undefined {
  const text = Object.hasOwn(SYNTHETIC, path) ? SYNTHETIC[path] : undefined
  return text === undefined ? undefined : noteOf(path, text)
}
