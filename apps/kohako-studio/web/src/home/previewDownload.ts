/** 表示に使った原本を、描画用の加工や再取得をせず保存する。 */
export type PreviewFile = { name: string; blob: Blob }

export function previewFile(path: string, blob: Blob): PreviewFile {
  return { name: path.slice(path.lastIndexOf('/') + 1), blob }
}

export function downloadPreview(
  file: PreviewFile,
  env: {
    create: (blob: Blob) => string
    revoke: (url: string) => void
    anchor: () => { href: string; download: string; click: () => void }
    later: (fn: () => void) => void
  } = {
    create: (blob: Blob) => URL.createObjectURL(blob),
    revoke: (url: string) => URL.revokeObjectURL(url),
    anchor: () => document.createElement('a'),
    later: (fn: () => void) => window.setTimeout(fn, 1000),
  },
) {
  const url = env.create(file.blob)
  try {
    const a = env.anchor()
    a.href = url
    a.download = file.name
    a.click()
  } finally {
    env.later(() => env.revoke(url))
  }
}

export function markdownFile(path: string, text: string, originalBase64?: string): PreviewFile | undefined {
  if (!text.includes('\ufffd')) return previewFile(path, new Blob([text], { type: 'text/markdown;charset=utf-8' }))
  // 旧版の応答で原本を確かめられない場合は、置換済みの文を原本として渡さない。
  if (!originalBase64) return
  try {
    const bytes = Uint8Array.from(atob(originalBase64), (c) => c.charCodeAt(0))
    if (new TextDecoder('utf-8', { ignoreBOM: true }).decode(bytes) !== text) return
    return previewFile(path, new Blob([bytes], { type: 'application/octet-stream' }))
  } catch {
    return
  }
}
