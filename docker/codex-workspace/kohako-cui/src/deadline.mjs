// 時間が来たら必ず切る。Node 18 の fetch はメモリ回収の後に signal が届かなくなり、無線が黙って途切れると
// 何分も待ち続けるため、signal だけに頼らず自分の時計でも切る。
export async function withDeadline(ms, work, outer) {
  const stop = new AbortController()
  let cut, timer
  const dead = new Promise((_, reject) => {
    cut = () => {
      stop.abort()
      reject(new Error('timeout'))
    }
    timer = setTimeout(cut, ms)
    outer?.addEventListener('abort', cut, { once: true })
  })
  try {
    return await Promise.race([work(stop.signal), dead])
  } finally {
    clearTimeout(timer)
    outer?.removeEventListener('abort', cut)
  }
}
