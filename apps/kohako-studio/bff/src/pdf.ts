import { createHash } from 'node:crypto'
import { PDF_MAX_BYTES } from './attachment-limits.js'

/** PDF 専用の vault 相対パス。読み取り口でも実体を検査する必要がある。 */
export function pdfPathOk(path: string): boolean {
  if (typeof path !== 'string' || path.length < 1 || path.length > 1500 || path.startsWith('/')) return false
  // biome-ignore lint/suspicious/noControlCharactersInRegex: 制御文字を拒否する
  if (/[\\\x00-\x1f\x7f]/.test(path)) return false
  const parts = path.split('/')
  return !parts.some((part) => !part || part.startsWith('.')) && /\.pdf$/i.test(parts[parts.length - 1])
}

export type PdfResult =
  | { state: 'ok'; bytes: Buffer; version: string }
  | { state: 'invalid' | 'not_found' | 'too_large' | 'unavailable' }

export function createPdfReader(opts: { base: string; fetch: typeof fetch }): (path: string) => Promise<PdfResult> {
  const base = opts.base.trim().replace(/\/+$/, '')
  return async (path) => {
    if (!pdfPathOk(path)) return { state: 'invalid' }
    if (!base) return { state: 'unavailable' }
    try {
      const response = await opts.fetch(`${base}/files?path=${encodeURIComponent(path)}`, {
        signal: AbortSignal.timeout(4000),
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
          if (size > PDF_MAX_BYTES) {
            await reader.cancel()
            return { state: 'too_large' }
          }
          chunks.push(value)
        }
      } finally {
        reader.releaseLock()
      }
      const bytes = Buffer.concat(chunks)
      return { state: 'ok', bytes, version: createHash('sha256').update(bytes).digest('hex') }
    } catch {
      return { state: 'unavailable' }
    }
  }
}

// 検証用は固定の図形だけ。実データの読み取り口には接続しない。
export function syntheticPdf(path: string): PdfResult {
  if (path !== 'Projects/kohako-home/verify/sample.pdf') return { state: 'not_found' }
  const drawing = '0.2 0.5 0.7 rg 20 20 260 160 re f\n'
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Resources << >> /Contents 4 0 R >>',
    `<< /Length ${drawing.length} >>\nstream\n${drawing}endstream`,
  ]
  let data = '%PDF-1.4\n'
  const offsets = objects.map((obj, i) => {
    const offset = data.length
    data += `${i + 1} 0 obj\n${obj}\nendobj\n`
    return `${String(offset).padStart(10, '0')} 00000 n \n`
  })
  const bytes = Buffer.from(
    data +
      `xref\n0 5\n0000000000 65535 f \n${offsets.join('')}trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n${data.length}\n%%EOF\n`,
  )
  return { state: 'ok', bytes, version: createHash('sha256').update(bytes).digest('hex') }
}
