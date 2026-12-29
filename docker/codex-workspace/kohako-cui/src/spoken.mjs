// 返事の本文（Markdown）から読み上げる文を作り、短く区切る。URL は内容名で読む。画面の文は変えない。
// 決まりは家と同じ（apps/kohako-studio/web/src/home/noticeSpeech.ts・voice.ts、vault Projects/kohako-home/notice-read-aloud-spec.md）。
export const CHUNK_MAX = 60
const URL_RE = /\bhttps?:\/\/[^\s<>"'`「」『』（）()、。|]+/g
const NOTE_RE = /\bobsidian:\/\/open\/?\?[^\s)]+/gi

export function urlName(url) {
  let host = ''
  try {
    host = new URL(url).hostname.toLowerCase()
  } catch {}
  return /(^|\.)github\.com$/.test(host) ? 'GitHub のリンク' : /(^|\.)(youtube\.com|youtu\.be)$/.test(host) ? 'YouTube のリンク' : 'リンク'
}
const noteName = (path) => path.split('#')[0].split('/').at(-1).replace(/\.md$/, '')
function noteUrlName(url) {
  try {
    return noteName(new URL(url).searchParams.get('file') || 'ノート')
  } catch {
    return 'ノート'
  }
}

export function spokenText(source) {
  return String(source)
    .replace(/^ {0,3}(```|~~~).*$/gm, '')
    .replace(/^\s*\|?[\s:|-]*-{3,}[\s:|-]*$/gm, '')
    .replace(/^\s{0,3}(#{1,6}\s+|>\s?)/gm, '')
    .replace(/^(\s*)[-*+]\s+(\[[ xX]\]\s+)?/gm, '$1')
    .replace(/!?\[\[([^\]|]+)(?:\|([^\]]*))?\]\]/g, (_, path, name) => name || noteName(path))
    .replace(/!?\[([^\]]*)\]\(([^)\s]*)(?:\s[^)]*)?\)/g, (_, label) => (/^\s*(https?|mailto):/i.test(label) ? 'リンク' : label))
    .replace(NOTE_RE, noteUrlName)
    .replace(URL_RE, urlName)
    .replace(/\*\*|__|~~|`/g, '')
    .replace(/^[^\S\n]*\||\|[^\S\n]*$/gm, '')
    .replace(/[^\S\n]*\|[^\S\n]*/g, '、')
    .split('\n').map((l) => l.trim()).filter(Boolean).join('\n')
}

/** 句点・改行で区切り、短い文は CHUNK_MAX までまとめ、長い文は読点か字数で割る。 */
export function chunks(text) {
  const parts = []
  for (const sentence of text.match(/[^。！？!?\n]*[。！？!?]+[」』）]*|[^。！？!?\n]+/g) ?? []) {
    let rest = [...sentence.trim()]
    while (rest.length > CHUNK_MAX) {
      const cut = rest.lastIndexOf('、', CHUNK_MAX - 1) + 1 || CHUNK_MAX
      parts.push(rest.slice(0, cut).join(''))
      rest = rest.slice(cut)
    }
    if (rest.length) parts.push(rest.join(''))
  }
  const out = []
  for (const part of parts) {
    // 初めの 1 つは短いままにして、鳴り始めを早くする。
    if (out.length > 1 && [...out.at(-1) + part].length <= CHUNK_MAX && /[。！？!?」』）]$/.test(out.at(-1))) out[out.length - 1] += part
    else out.push(part)
  }
  return out
}
