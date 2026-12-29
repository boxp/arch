/**
 * BOXP-1441: vault に置かない素材を家の BFF から取り、このページの中だけで使う（端末に保存しない）。
 * 現行仕様: vault Projects/kohako-home/note-preview-spec.md「図・動画・音声と vault 外の素材」。
 */
export class MediaError extends Error {
  retry: boolean
  missing: boolean
  constructor(message: string, retry = false, missing = false) {
    super(message)
    this.retry = retry
    this.missing = missing
  }
}
export type MediaLoader = {
  load(path: string): Promise<string>
  /** 画面に近づいたら 1 回だけ呼ぶ。 */
  near(el: Element, run: () => void): void
}
export const UNPLAYABLE = 'この端末では再生できない形式です。'
export const UNSHOWABLE = 'この端末では表示できない形式です。'
/** BOXP-1485: <img> では vault の画像の 404 と 413 を見分けられないので、両方の可能性を出す。 */
export const IMAGE_MISSING = '画像が見つからないか、30 MiB を超えています。'
export const UNREACHABLE = '家では開けない場所か形式です。'

export function mediaFailure(status: number): MediaError {
  if (status === 404)
    return new MediaError('素材が見つかりません。vault にも家の素材置き場にもありません。', false, true)
  if (status === 413) return new MediaError('大きすぎます（画像 5 MiB・動画と音声 30 MiB まで）。')
  if (status === 400) return new MediaError(UNREACHABLE)
  if (status === 401 || status === 403) return new MediaError('Cloudflare Access でログインし直してください。', true)
  return new MediaError('取得できませんでした。', true)
}

/** signal が切れたら取得をやめ、作った写しを捨てる。 */
export function noteMedia(signal: AbortSignal): MediaLoader {
  const cache = new Map<string, Promise<string>>()
  const fetchOne = async (path: string) => {
    const response = await fetch('/kohako/api/v1/notes/media', {
      method: 'POST',
      cache: 'no-store',
      redirect: 'manual',
      credentials: 'same-origin',
      headers: { 'content-type': 'application/json', 'X-Kohako-Request': '1' },
      body: JSON.stringify({ path }),
      signal,
    }).catch(() => null)
    if (!response?.ok) throw mediaFailure(response?.type === 'opaqueredirect' ? 401 : (response?.status ?? 0))
    const blob = await response.blob().catch(() => null)
    if (!blob || signal.aborted) throw mediaFailure(0)
    const url = URL.createObjectURL(blob)
    signal.addEventListener('abort', () => URL.revokeObjectURL(url), { once: true })
    return url
  }
  return {
    load(path) {
      const existing = cache.get(path)
      if (existing) return existing
      const loading = fetchOne(path)
      cache.set(path, loading)
      loading.catch(() => cache.delete(path))
      return loading
    },
    near(el, run) {
      if (typeof IntersectionObserver === 'undefined') return run()
      const observer = new IntersectionObserver(
        (entries) => {
          if (!entries.some((entry) => entry.isIntersecting)) return
          observer.disconnect()
          run()
        },
        { rootMargin: '600px 0px' },
      )
      observer.observe(el)
      signal.addEventListener('abort', () => observer.disconnect(), { once: true })
    },
  }
}

/** 出せない理由（と、やり直せる時だけ「もう一度」）。 */
export function mediaNotice(doc: Document, name: string, error: MediaError, retry?: () => void): HTMLElement {
  const box = doc.createElement('span')
  box.className = 'np-media-error'
  box.setAttribute('role', 'note')
  box.append(`表示できません（${name}）: ${error.message}`)
  if (error.retry && retry) {
    const button = doc.createElement('button')
    button.type = 'button'
    button.className = 'secondary'
    button.textContent = 'もう一度'
    button.addEventListener('click', () => {
      box.remove()
      retry()
    })
    box.append(' ', button)
  }
  return box
}
