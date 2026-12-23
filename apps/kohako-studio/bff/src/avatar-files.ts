/**
 * BOXP-1364 TD-13: 動画の姿の素材（動画と口の座標）。公開リポジトリ・公開イメージに置けないので、
 * コハコ G の声と同じく BFF の非公開の保存領域に置き、Git にある SHA-256 と一致する内容だけを受け取る。
 * 決まり: Obsidian Projects/kohako-home/video-avatar-spec.md「第12版」。
 */
import { mkdir } from 'node:fs/promises'
import { join } from 'node:path'
import { AVATAR_FILES } from './avatar-list.js'
import { type VoiceLab, verifiedFile } from './voice-lab.js'

export type AvatarFiles = ReadonlyMap<string, VoiceLab>
export async function createAvatarFiles(
  dataDir: string | undefined,
  files: Readonly<Record<string, number>> = AVATAR_FILES,
): Promise<AvatarFiles | undefined> {
  if (!dataDir) return undefined
  const dir = join(dataDir, 'avatar')
  await mkdir(dir, { recursive: true, mode: 0o700 })
  return new Map(
    Object.entries(files).map(([sha256, size]) => [
      sha256,
      verifiedFile(dir, sha256, sha256, {
        contentType: 'application/octet-stream',
        maxBytes: size,
        // 名前が内容の SHA-256 なので、中身は変わらない。本人の端末にだけ残す。
        cacheControl: 'private, max-age=31536000, immutable, no-transform',
      }),
    ]),
  )
}
