// BOXP-1218: 検証用会話（principal verifier）だけが、設定で許したモデルの別 session を使える入口。
// 仕様: Obsidian vault の Projects/kohako-home/model-trial-spec.md「検証用会話のモデル指定」。
import type { ModelRoute } from './model-trial.js'

/** 依頼側が会話を選ぶ header。 */
export const VERIFY_MODEL_HEADER = 'x-kohako-model'
const MAX = 4

/** `provider:model` のカンマ区切り。未設定・空は空の一覧。形が正しくなければ起動させない。 */
export function parseVerifyModels(raw: string | undefined): ModelRoute[] {
  if (!raw) return []
  const invalid = Error('invalid verify models configuration')
  const name = /^[A-Za-z0-9._-]{1,64}$/
  const routes = raw.split(',').map((item) => {
    const parts = item.trim().split(':')
    if (parts.length !== 2 || !name.test(parts[0]) || !name.test(parts[1])) throw invalid
    return { provider: parts[0], model: parts[1] }
  })
  if (routes.length > MAX || new Set(routes.map((r) => r.model)).size !== routes.length) throw invalid
  return routes
}

/** 設定の並び順で m0〜m3。session の末尾と保存ファイルの名前に使う。 */
export const verifyModelTag = (index: number) => `m${index}`
