// BOXP-1441: ノートの図・動画・音声のうち、vault に置かない素材を専用の置き場から読む。
// 現行仕様: vault Projects/kohako-home/note-preview-spec.md「素材置き場（vault の外）」。パスも中身もログに書かない。

const MiB = 1024 * 1024
const at = (b: Buffer, start: number, text: string) => b.toString('latin1', start, start + text.length) === text
const jpeg = (b: Buffer) => b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff
const mp4 = (b: Buffer) => at(b, 4, 'ftyp')

/** 拡張子ごとの MIME・上限・先頭の印。ここに無い形式は扱わない。 */
const TYPES: Record<string, { mime: string; max: number; magic: (b: Buffer) => boolean }> = {
  png: { mime: 'image/png', max: 5 * MiB, magic: (b) => at(b, 0, '\x89PNG\r\n\x1a\n') },
  jpg: { mime: 'image/jpeg', max: 5 * MiB, magic: jpeg },
  jpeg: { mime: 'image/jpeg', max: 5 * MiB, magic: jpeg },
  gif: { mime: 'image/gif', max: 5 * MiB, magic: (b) => at(b, 0, 'GIF87a') || at(b, 0, 'GIF89a') },
  webp: { mime: 'image/webp', max: 5 * MiB, magic: (b) => at(b, 0, 'RIFF') && at(b, 8, 'WEBP') },
  webm: { mime: 'video/webm', max: 30 * MiB, magic: (b) => at(b, 0, '\x1a\x45\xdf\xa3') },
  mp4: { mime: 'video/mp4', max: 30 * MiB, magic: mp4 },
  wav: { mime: 'audio/wav', max: 30 * MiB, magic: (b) => at(b, 0, 'RIFF') && at(b, 8, 'WAVE') },
  mp3: { mime: 'audio/mpeg', max: 30 * MiB, magic: (b) => at(b, 0, 'ID3') || (b[0] === 0xff && b[1] >= 0xe0) },
  ogg: { mime: 'audio/ogg', max: 30 * MiB, magic: (b) => at(b, 0, 'OggS') },
  m4a: { mime: 'audio/mp4', max: 30 * MiB, magic: mp4 },
}

/** 読み取り口と同じパスの検査。形式が対象なら拡張子を返す。 */
export function mediaType(path: string): string | undefined {
  if (typeof path !== 'string' || path.length < 1 || path.length > 1500 || path.startsWith('/')) return undefined
  // biome-ignore lint/suspicious/noControlCharactersInRegex: 制御文字を拒否する
  if (/[\\\x00-\x1f\x7f]/.test(path)) return undefined
  if (path.split('/').some((part) => !part || part.startsWith('.'))) return undefined
  const extension = /\.([a-z0-9]+)$/i.exec(path)?.[1].toLowerCase()
  return extension && Object.hasOwn(TYPES, extension) ? extension : undefined
}

export type MediaResult =
  { state: 'ok'; bytes: Buffer; mime: string } | { state: 'invalid' | 'not_found' | 'too_large' | 'unavailable' }

export function createMediaReader(opts: { base: string; fetch: typeof fetch }): (path: string) => Promise<MediaResult> {
  const base = opts.base.trim().replace(/\/+$/, '')
  return async (path) => {
    const extension = mediaType(path)
    if (!extension) return { state: 'invalid' }
    if (!base) return { state: 'unavailable' }
    const type = TYPES[extension]
    try {
      const response = await opts.fetch(`${base}/media?path=${encodeURIComponent(path)}`, {
        signal: AbortSignal.timeout(15000),
        redirect: 'error',
      })
      if (response.status === 404) return { state: 'not_found' }
      if (response.status === 413) return { state: 'too_large' }
      if (!response.ok || !response.body) return { state: 'unavailable' }
      const chunks: Uint8Array[] = []
      let size = 0
      for await (const chunk of response.body) {
        size += chunk.length
        if (size > type.max) return { state: 'too_large' }
        chunks.push(chunk)
      }
      const bytes = Buffer.concat(chunks)
      return type.magic(bytes) ? { state: 'ok', bytes, mime: type.mime } : { state: 'not_found' }
    } catch {
      return { state: 'unavailable' }
    }
  }
}

const SAMPLE = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/a9sAAAAASUVORK5CYII=',
  'base64',
)
/** 検証用は固定の画像だけ。読み取り口には接続しない。 */
export function syntheticMedia(path: string): MediaResult {
  if (!mediaType(path)) return { state: 'invalid' }
  return path === 'Projects/kohako-home/verify/media/sample.png'
    ? { state: 'ok', bytes: SAMPLE, mime: 'image/png' }
    : { state: 'not_found' }
}
