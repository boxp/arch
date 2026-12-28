// BOXP-1348: private weights stay in memory and never enter chibi-runtime's persistent cache.
export const VOICE_G_SIZE = 3101664
export const VOICE_G_SHA256 = '5975b2484f103572c54a63e9c3823df9bc95ed2b9ef86c8fa3efd63638c39215'

export async function fetchVoiceG(
  fetcher: typeof fetch = fetch,
  digest: (bytes: ArrayBuffer) => Promise<ArrayBuffer> = (bytes) => crypto.subtle.digest('SHA-256', bytes),
): Promise<Uint8Array> {
  const response = await fetcher('/kohako/api/v1/voice-g', {
    method: 'GET',
    credentials: 'same-origin',
    cache: 'no-store',
    redirect: 'error',
  })
  if (!response.ok) throw new Error('voice_g_unavailable')
  const buffer = await response.arrayBuffer()
  if (buffer.byteLength !== VOICE_G_SIZE) throw new Error('voice_g_size')
  const hash = Array.from(new Uint8Array(await digest(buffer)), (b) => b.toString(16).padStart(2, '0')).join('')
  if (hash !== VOICE_G_SHA256) throw new Error('voice_g_hash')
  return new Uint8Array(buffer)
}
