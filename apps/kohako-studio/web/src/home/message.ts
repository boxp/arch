// textarea の maxlength は貼り付け時点で末尾を捨てるので使わない。
export const MESSAGE_LIMIT = 100_000
export function tooLong(value: string): boolean {
  if (value.length <= MESSAGE_LIMIT) return false
  if (value.length > 2 * MESSAGE_LIMIT) return true
  let count = 0
  for (const _char of value) if (++count > MESSAGE_LIMIT) return true
  return false
}
export function watchLength(input: HTMLTextAreaElement) {
  const note = document.createElement('p')
  note.className = 'attachment-note'
  note.setAttribute('role', 'alert')
  note.textContent = `本文が上限の${MESSAGE_LIMIT.toLocaleString('ja-JP')}文字を超えています。分けて送信してください。入力内容は残っています。`
  const check = () => {
    note.hidden = !tooLong(input.value)
    return note.hidden
  }
  input.addEventListener('input', check)
  check()
  return { note, check }
}
