// @vitest-environment happy-dom
import { afterEach, describe, expect, it, vi } from 'vitest'
import { sizedSvg } from './diagram'
import { mediaPath, parseFigure } from './figure'
import { renderMarkdown } from './markdown'
import { MediaError, type MediaLoader, mediaFailure, noteMedia } from './notemedia'
import { fingerprint, normalized, targets } from './review-position'

// BOXP-1441: 期待値は vault Projects/kohako-home/note-preview-spec.md「図・動画・音声と vault 外の素材」から写す。
const N = 'Projects/blog/a.md'
const flush = () => new Promise((resolve) => setTimeout(resolve, 0))
afterEach(() => {
  vi.unstubAllGlobals()
  document.body.replaceChildren()
})
function show(src: string, load: MediaLoader['load'] = async (path) => `blob:${path}`) {
  const loaded: string[] = []
  const media: MediaLoader = {
    load: (path) => {
      loaded.push(path)
      return load(path)
    },
    near: (_el, run) => run(),
  }
  const body = document.createElement('div')
  body.className = 'np-md'
  body.append(renderMarkdown(src, document, { preview: true, notePreview: true, base: N, media }))
  document.body.append(body)
  return { body, loaded }
}

describe('figure の読み方', () => {
  it('画像・動画・音声と説明文を読む', () => {
    expect(
      parseFigure(
        '<figure>\n  <img src="./media/a.png" alt="A &amp; &quot;B&quot; > C" />\n  <figcaption>図の説明（x）。</figcaption>\n</figure>',
      ),
    ).toEqual({
      media: [{ tag: 'img', src: './media/a.png', alt: 'A & "B" > C', muted: false, loop: false }],
      caption: '図の説明（x）。',
    })
    expect(
      parseFigure('<figure><video controls muted playsinline preload="metadata" src="v.webm"></video></figure>'),
    ).toEqual({ media: [{ tag: 'video', src: 'v.webm', alt: '', muted: true, loop: false }] })
    expect(parseFigure("<figure><audio src='v.wav'></audio><img src='a.png'></figure>")?.media).toHaveLength(2)
  })
  it.each([
    '<figure><img src="./media/a.png" onerror="x"></figure>',
    '<figure><img src="./media/a.png" style="x"></figure>',
    '<figure><img src="a.png" src="b.png"></figure>',
    '<figure><video autoplay src="v.webm"></video></figure>',
    '<figure><img src="a.png"><script>x</script></figure>',
    '<figure><img src="a.png"><figcaption><b>x</b></figcaption></figure>',
    '<figure class="x"><img src="a.png"></figure>',
    '<figure><iframe src="a.png"></iframe></figure>',
    '<figure></figure>',
    '<figure><img src="a.png"></figure> 続き',
    '<script>alert(1)</script>',
    '<iframe src="https://example.com"></iframe>',
  ])('決まりから外れたら文字のまま: %s', (src) => {
    const { body, loaded } = show(src)
    expect(body.textContent).toBe(src)
    expect(body.querySelector('figure,img,video,audio,script,iframe')).toBeNull()
    expect(loaded).toEqual([])
  })
  it('長い壊れた入力でも止まらない', () => {
    const start = performance.now()
    parseFigure(`<figure><img ${'a '.repeat(20000)}`)
    parseFigure(`<figure>${'<img src="a">'.repeat(5000)}<`)
    expect(performance.now() - start).toBeLessThan(1000)
  })
})

it.each([
  ['./media/a.png', 'img', 'Projects/blog/media/a.png'],
  ['media/%E5%9B%B3%201.PNG', 'img', 'Projects/blog/media/図 1.PNG'],
  ['../m/v.webm', 'video', 'Projects/m/v.webm'],
  ['v.wav', 'audio', 'Projects/blog/v.wav'],
  ['v.wav', 'video', undefined],
  ['a.svg', 'img', undefined],
  ['https://example.com/a.png', 'img', undefined],
  ['data:image/png;base64,AA.png', 'img', undefined],
  ['/home/boxp/a.png', 'img', undefined],
  ['../../../x.png', 'img', undefined],
  ['.ssh/x.png', 'img', undefined],
  ['a//x.png', 'img', undefined],
  ['a%5Cx.png', 'img', undefined],
  ['%zz.png', 'img', undefined],
  ['', 'img', undefined],
] as const)('参照 %s（%s）→ %s', (src, tag, expected) => expect(mediaPath(src, N, tag)).toBe(expected))

describe('表示', () => {
  it('画像は vault の候補を先に試し、だめなら同じ場所を素材置き場で探す', async () => {
    const { body, loaded } = show('<figure><img src="./media/a.png" alt="図"><figcaption>説明</figcaption></figure>')
    const image = body.querySelector('img') as HTMLImageElement
    expect(image.getAttribute('src')).toBe('/kohako/api/v1/vault-image?path=Projects%2Fblog%2Fmedia%2Fa.png&for=note')
    expect(loaded).toEqual([])
    image.dispatchEvent(new Event('error'))
    await flush()
    expect(loaded).toEqual(['Projects/blog/media/a.png'])
    expect(image.getAttribute('src')).toBe('blob:Projects/blog/media/a.png')
    expect(image.hidden).toBe(false)
    expect(body.querySelector('figcaption')?.textContent).toBe('説明')
  })
  it('Markdown の画像も素材置き場まで探す', async () => {
    const { body, loaded } = show('![図](media/a.png)')
    const image = body.querySelector('img') as HTMLImageElement
    image.dispatchEvent(new Event('error'))
    image.dispatchEvent(new Event('error'))
    await flush()
    expect(loaded).toEqual(['Projects/blog/media/a.png'])
  })
  // BOXP-1485: 期待値は同じノートの「資料の画像は 1 枚 30 MiB まで」。
  it('資料の画像だけ for=note を付け、出るまで仮の高さを取る', () => {
    const src = '![図](../../attachments/a.png)'
    const { body } = show(src)
    const image = body.querySelector('img') as HTMLImageElement
    expect(image.getAttribute('src')).toBe('/kohako/api/v1/vault-image?path=attachments%2Fa.png&for=note')
    expect(image.closest('a')?.getAttribute('href')).toBe(image.getAttribute('src'))
    expect(image.loading).toBe('lazy')
    expect(image.closest('.vault-image')?.classList.contains('np-image-wait')).toBe(true)
    image.dispatchEvent(new Event('load'))
    expect(image.closest('.vault-image')?.classList.contains('np-image-wait')).toBe(false)
    const wiki = show('![[x/b.png|200]]').body.querySelector('img') as HTMLImageElement
    expect(wiki.getAttribute('src')).toBe('/kohako/api/v1/vault-image?path=x%2Fb.png&for=note')
    expect(wiki.width).toBe(200)
    // 盤の票の欄（notePreview なし）と会話の kohako-vault: は今のまま。
    for (const [text, base] of [
      [src, N],
      ['![図](kohako-vault:attachments/a.png)', undefined],
    ] as const) {
      const div = document.createElement('div')
      div.append(renderMarkdown(text, document, { base }))
      expect(div.querySelector('img')?.getAttribute('src')).toBe('/kohako/api/v1/vault-image?path=attachments%2Fa.png')
      expect(div.querySelector('.np-image-wait')).toBeNull()
    }
  })
  it('どこにも無い画像は理由と説明文を出す', async () => {
    const { body } = show('<figure><img src="./media/none.png"><figcaption>説明</figcaption></figure>', async () => {
      throw mediaFailure(404)
    })
    body.querySelector('img')?.dispatchEvent(new Event('error'))
    await flush()
    expect(body.textContent).toContain('表示できません（none.png）: 画像が見つからないか、30 MiB を超えています。')
    expect(body.textContent).toContain('説明')
    expect(body.querySelector('button')).toBeNull()
  })
  it('動画は操作部品つき・自動再生なしで、失敗したらやり直せる', async () => {
    let down = true
    const { body, loaded } = show('<figure><video muted src="v.webm"></video></figure>', async (path) => {
      if (down) throw mediaFailure(0)
      return `blob:${path}`
    })
    await flush()
    const video = body.querySelector('video') as HTMLVideoElement
    expect([video.controls, video.autoplay, video.muted, video.hidden]).toEqual([true, false, true, true])
    expect(body.textContent).toContain('表示できません（v.webm）: 取得できませんでした。')
    down = false
    body.querySelector('button')?.click()
    await flush()
    expect(video.hidden).toBe(false)
    expect(video.getAttribute('src')).toBe('blob:Projects/blog/v.webm')
    expect(body.querySelector('.np-media-error')).toBeNull()
    expect(loaded).toHaveLength(2)
    video.dispatchEvent(new Event('error'))
    expect(body.textContent).toContain('この端末では再生できない形式です。')
  })
  it('外の参照は取りに行かず理由を出す', () => {
    for (const src of ['https://example.com/a.png', '/home/boxp/a.png', '../../../x.png', 'a.svg']) {
      const { body, loaded } = show(`<figure><img src="${src}"></figure>`)
      expect(body.textContent).toContain('家では開けない場所か形式です。')
      expect(body.querySelector('img')).toBeNull()
      expect(loaded).toEqual([])
    }
  })
  it('プレビュー以外（票の欄・会話）は今までどおり', () => {
    const src = '<figure><img src="./media/a.png"></figure>\n\n```mermaid\nflowchart LR\n```'
    for (const opts of [{}, { preview: true, base: N }]) {
      const box = document.createElement('div')
      box.append(renderMarkdown(src, document, opts))
      expect(box.querySelector('figure,img,.np-diagram')).toBeNull()
      expect(box.textContent).toContain('<figure>')
    }
  })
})

it('コメントの番号・元の文・指紋は、文字で出していた時と同じ', async () => {
  const src = [
    '# 題',
    '前の段落',
    '<figure>\n  <img src="./media/a.png" alt="図" />\n  <figcaption>BOXP-1 の _説明_ https://example.com/x 。</figcaption>\n</figure>',
    '```mermaid\nflowchart LR\n  A --> B\n```',
    '後の段落',
  ].join('\n\n')
  const box = document.createElement('div')
  box.append(show(src).body)
  const parts = targets(box, false)
  // 文字で出していた時の本文（タグの文字を含む）。文字と数字だけで比べる。
  const figure = 'figureimgsrcmediaapngalt図figcaptionBOXP1の説明httpsexamplecomxfigcaptionfigure'
  expect(parts.map((t) => t.index)).toEqual([0, 1, 2, 3, 4])
  expect(parts.map((t) => normalized(t.raw))).toEqual(['題', '前の段落', figure, 'flowchartLRAB', '後の段落'])
  expect(await fingerprint(parts[2].text)).toBe(await fingerprint(figure))
  expect(parts.map((t) => t.section)).toEqual(['題', '題', '題', '題', '題'])
})

describe('素材の取得', () => {
  it('パスは POST の本文だけに載せ、同じ物は 1 回だけ取り、閉じたら写しを捨てる', async () => {
    const calls: [string, RequestInit][] = []
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      calls.push([url, init])
      return new Response(new Blob(['x']))
    })
    const revoke = vi.spyOn(URL, 'revokeObjectURL')
    const page = new AbortController()
    const media = noteMedia(page.signal)
    const [a, b] = await Promise.all([media.load('Projects/秘密/a.png'), media.load('Projects/秘密/a.png')])
    expect(a).toBe(b)
    expect(calls).toHaveLength(1)
    expect(calls[0][0]).toBe('/kohako/api/v1/notes/media')
    expect(calls[0][1]).toMatchObject({ method: 'POST', body: '{"path":"Projects/秘密/a.png"}' })
    page.abort()
    expect(revoke).toHaveBeenCalledWith(a)
  })
  it('失敗は覚えず、次は取り直す', async () => {
    let status = 503
    vi.stubGlobal('fetch', async () => new Response('x', { status }))
    const media = noteMedia(new AbortController().signal)
    await expect(media.load('a.png')).rejects.toMatchObject({ retry: true })
    status = 200
    expect(await media.load('a.png')).toContain('blob:')
  })
  it.each([
    [404, '素材が見つかりません。vault にも家の素材置き場にもありません。', false],
    [413, '大きすぎます（画像 5 MiB・動画と音声 30 MiB まで）。', false],
    [400, '家では開けない場所か形式です。', false],
    [401, 'Cloudflare Access でログインし直してください。', true],
    [503, '取得できませんでした。', true],
    [0, '取得できませんでした。', true],
  ])('応答 %i', (status, message, retry) => {
    const error = mediaFailure(status)
    expect(error).toBeInstanceOf(MediaError)
    expect([error.message, error.retry]).toEqual([message, retry])
  })
})

it('図の SVG は画像として置ける大きさを持つ', () => {
  expect(sizedSvg('<svg id="a" width="100%" viewBox="0 0 9 4"><rect width="1"/></svg>', 9, 4)).toBe(
    '<svg width="9" height="4" id="a" viewBox="0 0 9 4"><rect width="1"/></svg>',
  )
})
