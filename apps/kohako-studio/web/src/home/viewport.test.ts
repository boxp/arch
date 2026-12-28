import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

// BOXP-1330: 家とオフライン案内の倍率、および会話・返信欄の入力サイズ。
describe('家のスマホ表示', () => {
  it.each(['home.html', 'public/kohako/offline-v1.html'])('%s は端末幅と倍率 1 を指定する', (file) => {
    const html = readFileSync(file, 'utf8')
    const content = html.match(/<meta name="viewport" content="([^"]+)"/)?.[1] ?? ''
    const settings = Object.fromEntries(content.split(',').map((part) => part.trim().split('=')))
    expect(settings.width).toBe('device-width')
    expect(settings['initial-scale']).toBe('1')
    expect(settings['minimum-scale']).toBe('1')
    expect(settings['maximum-scale']).toBe('1')
  })

  it('タッチ端末で盤の編集を含む文字入力欄を 16px 以上にする', () => {
    const css = readFileSync('src/home/style.css', 'utf8').replace(/\s+/g, '')
    expect(css).toContain(
      '@media(pointer:coarse){textarea,input[type=text],input[type=search],input:not([type]){font-size:max(16px,1em)!important',
    )
  })

  it('既存の PWA にも新しいオフライン案内を配る', () => {
    const worker = readFileSync('public/kohako/sw.js', 'utf8')
    expect(worker).toMatch(/const CACHE = 'kohako-offline-v(?![12]')\d+'/)
  })
})
