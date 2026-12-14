export type FileEntry = {
  name: string
  kind: 'folder' | 'markdown' | 'pdf' | 'image'
  mtimeMs?: number
}
export type FilesResult = { state: 'ok'; entries: FileEntry[] } | { state: 'not_found' | 'too_large' | 'unavailable' }

export function folderPathOk(path: string): boolean {
  if (typeof path !== 'string' || path.length > 1500 || path.startsWith('/')) return false
  // biome-ignore lint/suspicious/noControlCharactersInRegex: パスの制御文字を拒む
  if (/[\\\x00-\x1f\x7f]/.test(path)) return false
  return path === '' || !path.split('/').some((part) => !part || part.startsWith('.'))
}

export function createFilesReader(opts: { base: string; fetch: typeof fetch }): (path: string) => Promise<FilesResult> {
  const base = opts.base.trim().replace(/\/+$/, '')
  return async (path) => {
    if (!folderPathOk(path)) return { state: 'not_found' }
    if (!base) return { state: 'unavailable' }
    try {
      const response = await opts.fetch(`${base}/folders?path=${encodeURIComponent(path)}`, {
        signal: AbortSignal.timeout(10000),
        redirect: 'error',
      })
      if (response.status === 404) return { state: 'not_found' }
      if (response.status === 413) return { state: 'too_large' }
      if (!response.ok || !response.body) return { state: 'unavailable' }
      const reader = response.body.getReader()
      const chunks: Uint8Array[] = []
      let size = 0
      try {
        while (true) {
          const { done, value } = await reader.read()
          if (done) break
          size += value.length
          if (size > 4 * 1024 * 1024) {
            await reader.cancel()
            return { state: 'unavailable' }
          }
          chunks.push(value)
        }
      } finally {
        reader.releaseLock()
      }
      const data: unknown = JSON.parse(Buffer.concat(chunks).toString('utf8'))
      const entries = (data as { entries?: unknown })?.entries
      if (!Array.isArray(entries) || entries.length > 2000) return { state: 'unavailable' }
      const clean: FileEntry[] = []
      for (const entry of entries) {
        if (
          !entry ||
          typeof entry.name !== 'string' ||
          entry.name.length === 0 ||
          !folderPathOk(path ? [path, entry.name].join('/') : entry.name) ||
          entry.name.includes('/') ||
          !['folder', 'markdown', 'pdf', 'image'].includes(entry.kind)
        )
          return { state: 'unavailable' }
        const mtimeMs =
          entry.kind !== 'folder' && Number.isSafeInteger(entry.mtimeMs) && entry.mtimeMs >= 0
            ? (entry.mtimeMs as number)
            : undefined
        clean.push({ name: entry.name, kind: entry.kind, ...(mtimeMs !== undefined ? { mtimeMs } : {}) })
      }
      return { state: 'ok', entries: clean }
    } catch {
      return { state: 'unavailable' }
    }
  }
}

export function syntheticFiles(path: string): FilesResult {
  const tree: Record<string, FileEntry[]> = {
    '': [{ name: 'Projects', kind: 'folder' }],
    Projects: [{ name: 'kohako-home', kind: 'folder' }],
    'Projects/kohako-home': [{ name: 'verify', kind: 'folder' }],
    'Projects/kohako-home/verify': [
      { name: 'note-preview-a.md', kind: 'markdown', mtimeMs: 1700000000000 },
      { name: 'note-preview-b.md', kind: 'markdown', mtimeMs: 1700000001000 },
      { name: 'note-preview-long.md', kind: 'markdown', mtimeMs: 1700000002000 },
      { name: 'sample.pdf', kind: 'pdf', mtimeMs: 1700000003000 },
      { name: 'sample.png', kind: 'image', mtimeMs: 1700000004000 },
    ],
  }
  return Object.hasOwn(tree, path) ? { state: 'ok', entries: tree[path] } : { state: 'not_found' }
}
