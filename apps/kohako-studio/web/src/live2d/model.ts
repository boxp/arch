// BOXP-441: Web 上で動く 2D リグ（PSD2Live の .p2lrt を WebAssembly runtime + WebGL で描画）の状態連動。
// 公式 Live2D Cubism Core は使わない。モデル固有の名前はここで解決し、無い名前は何もしない。

export type RigState = 'idle' | 'listening' | 'thinking' | 'speaking' | 'approval' | 'failed'

export const rigStates: readonly RigState[] = ['idle', 'listening', 'thinking', 'speaking', 'approval', 'failed']

export const stateLabels: Record<RigState, string> = {
  idle: '待機中',
  listening: '聞いています',
  thinking: '考えています',
  speaking: '話しています',
  approval: '承認待ち',
  failed: '失敗',
}

/** 状態ごとに試す表情・クリップ名の候補（先に見つかったものを使う。大文字小文字は無視）と視線。 */
type Wish = { expression: string[]; clip: string[]; look: [number, number] }
const wishes: Record<RigState, Wish> = {
  idle: { expression: [], clip: ['idle'], look: [0, 0] },
  listening: { expression: ['smile'], clip: ['nod', 'idle'], look: [0, 0.1] },
  thinking: { expression: ['think', 'sleepy', 'gloom'], clip: ['idle'], look: [0.6, 0.5] },
  speaking: { expression: ['smile'], clip: ['idle'], look: [0, 0] },
  approval: { expression: ['surprised'], clip: ['idle'], look: [0, 0] },
  failed: { expression: ['sad'], clip: ['shake', 'idle'], look: [0, -0.3] },
}

export type Pose = { expression: string | null; clip: string | null; look: [number, number] }

function pick(candidates: string[], available: readonly string[]): string | null {
  for (const wish of candidates) {
    const found = available.find((id) => id.toLowerCase() === wish.toLowerCase())
    if (found) return found
  }
  return null
}

/** [state] をモデルが持つ表情・クリップに解決する。 */
export function poseFor(state: RigState, expressions: readonly string[], clips: readonly string[]): Pose {
  const wish = wishes[state]
  return { expression: pick(wish.expression, expressions), clip: pick(wish.clip, clips), look: wish.look }
}

/** 発話中の口の開き 0..1。音声波形が取れない内蔵 TTS 用に、音節ごとの開閉を時間から作る。 */
export function speechMouth(seconds: number): number {
  const syllable = Math.abs(Math.sin(seconds * Math.PI * 6))
  const phrase = 0.75 + 0.25 * Math.sin(seconds * Math.PI * 0.9)
  return Math.min(1, Math.max(0, syllable * phrase))
}

/** マイク入力の RMS を口の開き 0..1 にする（無音域を切り、前回値で平滑化）。 */
export function micMouth(samples: Float32Array, previous: number): number {
  let sum = 0
  for (const s of samples) sum += s * s
  const rms = samples.length ? Math.sqrt(sum / samples.length) : 0
  const target = Math.min(1, Math.max(0, (rms - 0.015) * 12))
  const k = target > previous ? 0.6 : 0.25
  return previous + (target - previous) * k
}

/** 直近の描画間隔から FPS を数える。 */
export class FrameMeter {
  private times: number[] = []
  constructor(private readonly window = 2000) {}
  tick(now: number): void {
    this.times.push(now)
    while (this.times.length > 0 && now - (this.times[0] ?? now) > this.window) this.times.shift()
  }
  fps(): number {
    if (this.times.length < 2) return 0
    const span = (this.times[this.times.length - 1] ?? 0) - (this.times[0] ?? 0)
    return span > 0 ? ((this.times.length - 1) * 1000) / span : 0
  }
}

export type RigModelId =
  | 'kohako-next-v1'
  | 'kohako-full-v11r'
  | 'kohako-full-v11q'
  | 'kohako-full-v11p'
  | 'kohako-full-v11o'
  | 'kohako-full-v11n'
  | 'kohako-full-v11m'
  | 'kohako-full-v11l'
  | 'kohako-full-v11k'
  | 'kohako-full-v11j'
  | 'kohako-full-v11i'
  | 'kohako-full-v11h'
  | 'kohako-full-v11g'
  | 'kohako-full-v11f'
  | 'kohako-full-v11e'
  | 'kohako-full-v11d'
  | 'kohako-full-v11c'
  | 'kohako-full-v11b'
  | 'kohako-full-v11a'
  | 'kohako-full-v10l'
  | 'kohako-full-v10k'
  | 'kohako-full-v10j'
  | 'kohako-full-v10i'
  | 'kohako-full-v10h'
  | 'kohako-full-v10g'
  | 'kohako-full-v10f'
  | 'kohako-full-v10e'
  | 'kohako-full-v10d'
  | 'kohako-full-v10c'
  | 'kohako-full-v10b'
  | 'kohako-full-v10a'
  | 'kohako-full-v9'
  | 'kohako-full-v8'
  | 'kohako-full-v7'
  | 'kohako-full-v6'
  | 'kohako-full-v5'
  | 'kohako-full-v4'
  | 'kohako-full-v3'
  | 'kohako-full-v2'
  | 'kohako-full-v1'
  | 'kohako'
  | 'kohako-v1'
  | 'kohako-v2'
  | 'kohako-v3'
  | 'kohako-v5'
  | 'kohako-v6'
  | 'kohako-v11'
  | 'kohako-v12'
  | 'kohako-v13'
  | 'kohako-v14'
  | 'kohako-v14b'
  | 'kohako-v15'
  | 'kohako-v15b'
  | 'kohako-v15c'
  | 'kohako-v15e'
  | 'kohako-v16'
  | 'kohako-v17'
  | 'kohako-v23'
  | 'kohako-v24'
  | 'kohako-v25'
  | 'kohako-v27'
  | 'kohako-v29'
  | 'kohako-v30'
  | 'kohako-v35'
  | 'kohako-v36'
  | 'kohako-v37'
  | 'kohako-v38'
  | 'kohako-v45'
  | 'kohako-v46'
  | 'sample'
// v25 以降のビルドは物理モディファイアが 1 つ増え、モーションの ID が m14〜m17 にずれている（v24 までは m13〜m16）。
// v35 までこの表が m13〜m16 のままで、待機に Shake（首振り）が再生され失敗時の Shake が無かった（BOXP-441 TD-26 で修正）。
const CLIPS_M14: Readonly<Record<string, string>> = {
  'modifier:m14:6d6f74696f6e': 'Shake',
  'modifier:m15:6d6f74696f6e': 'Idle',
  'modifier:m16:6d6f74696f6e': 'Blink',
  'modifier:m17:6d6f74696f6e': 'Talk',
}
export type RigModel = {
  id: RigModelId
  label: string
  name: string
  rig: string
  notice: string
  credits: string
  clipNames?: Readonly<Record<string, string>>
  skipSmallMouth?: boolean
  noExpressions?: boolean
  /**
   * 全身モデル（全身の枠・?frame=upper・2 倍描画）かどうか。省略時は ID が `kohako-full-` で始まるかで決める（BOXP-1179 段2、方針 §6.3）。
   */
  fullBody?: boolean
  /**
   * 本人限定のモデル。ファイルは公開リポジトリに入れず（方針 BOXP-1177 §9）、試作の選択欄には選んでいるときだけ出す。
   */
  privateRig?: boolean
  /**
   * 演技の作り方（BOXP-1179 段3、vault の nextgen-acting-spec.md R1）。'v11r' は v11r 用の舞台（層番号・座標・補修）、
   * 'params' はモデルのパラメータだけで演じる舞台。省略時は表情名だけ合わせる舞台（`actingFor` を参照）。
   */
  acting?: 'v11r' | 'params'
  /** なでの当たり判定の層名（BOXP-1179 段3b、nextgen-acting-spec.md R11）。省略時は今の HEAD_MESHES・HAND_MESHES（`petMeshesFor`）。 */
  petMeshes?: { head: readonly string[]; hand: readonly string[] }
  status: 'candidate' | 'latest' | 'previous-latest' | 'old' | 'rejected'
  evaluation: string
  problems: string
}

export const rigModels: readonly RigModel[] = [
  {
    id: 'kohako-next-v1',
    label: '次世代 next-v1（凍結版プレビュー）',
    name: '次世代 next-v1',
    rig: '../kohako/kohako-next-v1.p2lrt',
    fullBody: true,
    privateRig: true,
    acting: 'params',
    // 次世代の ArtMeshHandwearL/R は前腕。手は armX-hand-point/fist/half/open の 2〜5（build の objects で確認）。
    petMeshes: {
      head: ['ArtMeshFrontHair', 'ArtMeshFrontHairL', 'ArtMeshFrontHairR', 'ArtMeshFace'],
      hand: [2, 3, 4, 5].flatMap((i) => [`ArtMeshHandwearL${i}`, `ArtMeshHandwearR${i}`]),
    },
    status: 'candidate',
    evaluation:
      '次世代モデルの凍結版（BOXP-1179 で段3 まで作って凍結した rig-draft18。段2 のリグは Neon 監修 BOXP-1217 で合格、段3 の演技は表情・母音・腕の 0.25 秒入替・待機の腕まで）。本人が確かめるためのプレビュー（BOXP-1222）で、採用・通常版昇格の印ではない。本人の受入前',
    problems:
      '制作を凍結した版で、直していない問題が残っています。目を閉じた笑顔で開いた目の線がうっすら残ります。照れの手が口元でなく腰に当たり、挨拶・案内の腕の形も通常版とかなり違います。腕の入替の 0.25 秒の間に腕が一瞬薄くなります。顔・体が通常版より少し小さく見えます。座る（着座）はまだありません。大きく揺れると三つ編みと腕の後ろの下地が見え、頭を傾けると首の脇に小さな透けが残ります。実機 GPU での見え方は未確認です。',
    notice: '既存の原画から作った部品の検証用試作です（新しい画像生成は使っていません）。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
  },
  {
    id: 'kohako-full-v11r',
    label: '全身 v11r',
    name: '全身 v11r',
    rig: '../kohako/kohako-full-v11r.p2lrt',
    acting: 'v11r',
    status: 'latest',
    evaluation:
      '最新の試作（全身）・手とスカートの間に残っていた線と断片を除いた版。v11q と同じ後ろ髪で、新規生成なし。本人が通常表示への昇格を受入済み（腕と衣装の間が髪で埋まる見え方を含む）',
    problems:
      '手とスカートの間に残っていた線と断片を除きました。v11q と同じ後ろ髪で、新規生成はしていません。体を大きく回すと前腕の内側に小さな黒い出っ張りが残ります。実機 GPU での見え方は未確認です。',
    notice: '生成素材を一部使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11q',
    label: '全身 v11q（比較候補）',
    name: '全身 v11q',
    rig: '../kohako/kohako-full-v11q.p2lrt',
    status: 'candidate',
    evaluation:
      '比較候補（全身）・体に隠れていた後ろ髪の合成をやり直し、切れ目と角ばった欠けを除いた版。v11p と同じ生成素材を使用し、新規生成なし。全身の美術受入前',
    problems:
      '体に隠れていた後ろ髪の合成をやり直し、切れ目と角ばった欠けを除きました。v11p と同じ生成素材を使用し、新規生成はしていません。',
    notice: '生成素材を一部使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11p',
    label: '全身 v11p',
    name: '全身 v11p',
    rig: '../kohako/kohako-full-v11p.p2lrt',
    status: 'previous-latest',
    evaluation:
      '以前の既定（全身）・体に隠れていた後ろ髪を限定補完した版。v11o からの差分は後ろ髪と腕の層のみで、顔配置 v11g・髪の動き v37・口 v45・裾/太もも/まばたきは v11o を保持。後ろ髪の断裂で本人は不受入',
    problems:
      '体に隠れて素材が無かった後ろ髪の部分だけを補完しました。見えている原画の髪と顔・口・衣装は変えていません。腕の黒いインナーが後ろ髪の層に混じっていたので腕の層へ移しました。実機 GPU での見え方は未確認です。',
    notice: '生成素材を一部使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11o',
    label: '全身 v11o',
    name: '全身 v11o',
    rig: '../kohako/kohako-full-v11o.p2lrt',
    status: 'previous-latest',
    evaluation:
      '最新の試作（全身）・スカート両端の欠け、太もも外側のずれ、まばたき途中の瞳を修正した版。顔配置 v11g・髪の動き v37・口 v45・v11m の手首と表情は保持、全身の美術受入前',
    problems:
      'スカートの裾の丸い角と外周線が層の矩形で切れていたので原画から戻しました。太ももの外側の帯をパネルから脚へ移し、裾の下で段差が出ないようにしました。まばたき途中の半開きの目は、開いた目の虹彩とハイライトを使って作り直しました。実機 GPU での見え方は未確認です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11n',
    label: '全身 v11n',
    name: '全身 v11n',
    rig: '../kohako/kohako-full-v11n.p2lrt',
    status: 'previous-latest',
    evaluation:
      '最新の試作（全身）・後ろ髪の隙間、スカートの切れ目、太もものずれを修正した版。顔配置 v11g・髪の動き v37・口 v45・v11m の手首と表情は保持、全身の美術受入前',
    problems:
      '後ろ髪の肩より下を原画から作り直し、腕とパネルの裏まで連続させました。パネルに混じっていた脚の絵を脚へ移し、外側の帯をパネルへ戻しました。胴の下端は脚へなじませています。実機 GPU での見え方は未確認です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11f',
    label: '全身 v11f',
    name: '全身 v11f',
    rig: '../kohako/kohako-full-v11f.p2lrt',
    status: 'rejected',
    evaluation: 'まつ毛の下端を調査・未受入の比較候補',
    problems:
      'まつ毛層の下端を除去すると点線が軽減しますが、開眼時の下まぶたの線も薄くなる退行があります。9姿勢の画素検査では少数の新規マゼンタ画素が出ており原因は未確定です。0.60 の灰色の重なり、0.15 から 0.10 の急な変化、開口の小ささ、髪脇の背景露出も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11m',
    label: '全身 v11m',
    name: '全身 v11m',
    rig: '../kohako/kohako-full-v11m.p2lrt',
    status: 'previous-latest',
    evaluation:
      '最新の試作（全身）・手首の隙間を修正し、状態ごとの表情を目を変えない形で戻した版。顔配置 v11g・髪の動き v37・口 v45 は保持、全身の美術受入前',
    problems:
      '手の層の手首部分の切り抜きを原画で埋め、後ろ髪の層に焼き込まれていた手首の穴埋めの塊を除きました。表情は眉・口の形・視線だけで作り、目の開きと頬は変えません（発話中の半眼と口元の白い斑を避けるため）。実機 GPU での見え方は未確認です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11l',
    label: '全身 v11l',
    name: '全身 v11l',
    rig: '../kohako/kohako-full-v11l.p2lrt',
    status: 'previous-latest',
    noExpressions: true,
    evaluation:
      '最新の試作（全身）・口を全身化前の v45 の素材に戻し、前髪と手の後ろのゴミを除去。顔配置は本人受入済みの v11g を保持、全身の美術受入前',
    problems:
      '口は本人が高評価した v45 の素材と開閉の仕組みに戻しました。前髪の点線、頬横の点線、手の後ろに髪の層へ残っていた手袋の断片と途切れた毛束を除きました。体を大きく回すと手首の周りに細い隙間が残ります。閉眼途中と全開の切替の段差も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11k',
    label: '全身 v11k',
    name: '全身 v11k',
    rig: '../kohako/kohako-full-v11k.p2lrt',
    status: 'previous-latest',
    noExpressions: true,
    evaluation: '最新の試作（全身）・本人指摘 4 点の修正版。顔配置は本人受入済みの v11g を保持、全身の美術受入前',
    problems:
      '受入原画の画素でキャラ左の頬横の房を作り直し、頭頂と長髪の欠けを戻しました。白い切れ目は、白縁の除去と下層の重ね込みで減らしましたが、体を ±5 度以上回すと袖の周りに細い隙間が少し残ります。まばたきの全開→半眼はほぼ全開の位置で切り替え、二重像は出ません（段階の切替は残ります）。口は歯に見えた淡い塊を除きました。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11j',
    label: '全身 v11j',
    name: '全身 v11j',
    rig: '../kohako/kohako-full-v11j.p2lrt',
    status: 'previous-latest',
    noExpressions: true,
    evaluation: '最新の試作（全身）・顔は本人受入済みの v11g を保持、全身の美術受入前',
    problems:
      '目尻のまつ毛が見えるようになり、暗い三角は消えました。開閉途中の四角い線も消えましたが、開度 0.90 の切替の瞬間に薄い重なりが残ります。手の周りの欠片は除去しましたが、体を ±10 度回すと袖の周りの細い隙間は残ります（通常の動きは ±5 度以内）。髪の境界の細い線も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11i',
    label: '全身 v11i',
    name: '全身 v11i',
    rig: '../kohako/kohako-full-v11i.p2lrt',
    status: 'rejected',
    evaluation: '比較用試作（最終判定は Opus）',
    problems:
      '前髪の上に目尻のまつ毛を重ねましたが改善は小さく、被りは残ります。まばたき中の下線、0.60 の灰色の重なり、閉眼への段差、体を回したときの腕と長髪の裂けも残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11h',
    label: '全身 v11h',
    name: '全身 v11h',
    rig: '../kohako/kohako-full-v11h.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用（v11g からの改善が小さいため比較用に掲載）',
    problems:
      '画面右の開口幅は少し広がりましたが、虹彩やまつ毛には原画より大きい部分があり、前髪が右目尻を覆います。0.60 の灰色の重なり、0.15 から 0.10 の急な切替、顔幅や髪脇の露出も残ります。9姿勢では背景画素が少数増加しています。目の大きさは左右で差の出方が異なり、一律の拡大では原画に揃いませんでした。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11g',
    label: '全身 v11g',
    name: '全身 v11g',
    rig: '../kohako/kohako-full-v11g.p2lrt',
    status: 'rejected',
    evaluation: '目の間隔を原画に合わせた未受入の比較候補',
    problems:
      '目の間隔は原画とほぼ一致し(虹彩間隔 101.0px、原画 101.4px、v11e 86.0px)、顔の印象は v11e より原画に近づきました。ただし原画より目がやや小さく、画面右の目尻が横髪の暗い三角に隠れ、顔幅もやや狭く、まつ毛と鼻・口の線は原画と異なります。同じ人物に見えるかは本人確認前です。9姿勢比較では髪の境界に背景の露出が少し増えています。目の開度 0.85 から 0.60 で虹彩の下に点線の四角が出て、0.60 で灰色に重なります。0.15 から 0.10 の急な変化、開口の小ささ、髪脇の背景露出も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11e',
    label: '全身 v11e',
    name: '全身 v11e',
    rig: '../kohako/kohako-full-v11e.p2lrt',
    status: 'rejected',
    evaluation: '目尻の影を軽減・未受入の比較候補',
    problems:
      '目尻の外の影は v11c より明確に薄くなりましたが、線の近くに小さな暗部が残ります。目の開度 0.85 から 0.60 で虹彩の下に点線の四角が出て、0.60 で灰色に重なります。0.15 から 0.10 の急な変化、開口の小ささ、髪脇の背景露出も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11d',
    label: '全身 v11d',
    name: '全身 v11d',
    rig: '../kohako/kohako-full-v11d.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用(目元修正の比較用)',
    problems:
      '上まぶたの旧線は薄くなりましたが、閉眼時に線の跡がピンクの帯として残り、v11c より目立つ箇所があります。目尻の外側の暗い影は修正の対象範囲外で残っています。目の開度 0.60 の灰色の重なりと 0.15 から 0.10 の急な変化、開口の小ささ、髪脇の背景露出も残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11c',
    label: '全身 v11c',
    name: '全身 v11c',
    rig: '../kohako/kohako-full-v11c.p2lrt',
    status: 'rejected',
    evaluation: '頭部キットの比較候補・担当評価: 未受入（頬の段差は解消）',
    problems:
      '頬と髪の境の段差は v11b から解消し、顔の輪郭は v10k に戻りました。一方、両目の目尻の外側に暗いにじみがあり、閉眼では目尻の横の影として目立ちます。目の開度 0.60 の灰色の重なりと 0.15 から 0.10 の急な変化、開口が原画よりやや小さいこと、首を大きく傾けたときの髪脇の背景露出（v10k から継続）が残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11b',
    label: '全身 v11b',
    name: '全身 v11b',
    rig: '../kohako/kohako-full-v11b.p2lrt',
    status: 'rejected',
    evaluation: '頭部キットの比較用・担当評価: 未受入',
    problems:
      '目の線と口の 3 状態は v11a より改善しました。一方、頬と髪の境に階段状の段差があり、顎も角張っています（顔が v10k より広く、髪の内側の切断線が見えるためと見ています）。目の開度 0.60 と 0.135 の切替中点で灰色の重なりが残り、0.15 から 0.10 の変化が急です。閉口線に黄緑寄りの色が残り、目の形は原画より横長です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v11a',
    label: '全身 v11a',
    name: '全身 v11a',
    rig: '../kohako/kohako-full-v11a.p2lrt',
    status: 'rejected',
    evaluation: '頭部キットの比較用・担当評価: 未受入',
    problems:
      '統合処理の不足で顎が角張り、左頬に切れ込みがあり、目の線が途切れています（素材の問題ではなく次版で修正予定）。目の開度0.60付近に灰色の重なり、0.15から0.10に急な切替があります。開口が小さく、口線に緑が残ります。頭部境界の差分と v10k 由来の髪の隙間は要確認です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10l',
    label: '全身 v10l',
    name: '全身 v10l',
    rig: '../kohako/kohako-full-v10l.p2lrt',
    status: 'rejected',
    evaluation: '共通格子の比較用・担当評価: 未受入',
    problems:
      '首の傾きで境界の隙間は一部減りましたが、顔の横振りで新たな隙間が生じ、三つ編みの形も変化します。反転三角形と結び目の確認が必要です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10k',
    label: '全身 v10k',
    name: '全身 v10k',
    rig: '../kohako/kohako-full-v10k.p2lrt',
    status: 'rejected',
    evaluation: '回転追従の比較用・担当評価: 未受入',
    problems:
      '首の傾きで三つ編みの肩下のずれは減りましたが、後ろ髪との境界には新たな隙間が残ります。三つ編みの一部の折れも確認が必要です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10j',
    label: '全身 v10j',
    name: '全身 v10j',
    rig: '../kohako/kohako-full-v10j.p2lrt',
    status: 'rejected',
    evaluation: '三つ編み上部の頭追従・担当評価: 未受入（隙間は大幅減）',
    problems:
      '頬横と首脇の隙間は待機・首振り・体回転で大きく減りました。首を左へ傾けた時に後ろ髪と三つ編みの間の細い隙間が左右に残り、三つ編みの肩下も体に完全には留まりません。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10i',
    label: '全身 v10i',
    name: '全身 v10i',
    rig: '../kohako/kohako-full-v10i.p2lrt',
    status: 'rejected',
    evaluation: '追従補正の比較候補・担当評価: 不採用',
    problems:
      '後ろ髪上部の姿勢追従を補正した試作。片側の隙間が縮む一方で反対側に隙間が生じ、体回転時の背景露出が増えました。細線は未解決です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10h',
    label: '全身 v10h',
    name: '全身 v10h',
    rig: '../kohako/kohako-full-v10h.p2lrt',
    status: 'rejected',
    evaluation: '静止時の穴補修・担当評価: 未受入',
    problems:
      '頭部の穴を後ろ髪と首で補修した比較候補。動作中の細い背景線が残り、腕周辺などの内部透明領域も残ります。後ろ髪領域を拡張した影響は要確認。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10g',
    label: '全身 v10g',
    name: '全身 v10g',
    rig: '../kohako/kohako-full-v10g.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems:
      '胸像 v36 の後ろ髪追従ワープ（顎より上は頭に追従、肩より下は体に留める）を全身へ適用しました。首を傾けたときに左肩の外側で長い髪が裂けて背景が見えていた所は、髪がつながるようになりました（静止時の見た目は v10e とほぼ同じ、差は200画素）。右頬横の細い縦の隙間は静止時にも残る別の問題で、未解決です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10f',
    label: '全身 v10f',
    name: '全身 v10f',
    rig: '../kohako/kohako-full-v10f.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems: '側髪外側を延長しましたが右頬脇の背景露出は残り、静止姿勢にも差分があります。担当評価は未受入です。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10e',
    label: '全身 v10e',
    name: '全身 v10e',
    rig: '../kohako/kohako-full-v10e.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems:
      '首の透明な隙間を補修し、顎下の背景露出は減りました。背景をマゼンタにした比較では、右耳横と左の桜飾り下の縦の線は、どの層のメッシュも無い所から背景が見えているもので、v10d から残っています。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10d',
    label: '全身 v10d',
    name: '全身 v10d',
    rig: '../kohako/kohako-full-v10d.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems:
      '後ろ髪の細い隙間を closing で埋めた検証版です。v10c と比べて、右頬横の縦白線・顎下の白い三角・体の回転時の縦白線は改善していません。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10c',
    label: '全身 v10c',
    name: '全身 v10c',
    rig: '../kohako/kohako-full-v10c.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems: '横白帯は改善しましたが、顎下の白三角と体の回転時の縦白線が残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10b',
    label: '全身 v10b',
    name: '全身 v10b',
    rig: '../kohako/kohako-full-v10b.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems: '目と口の状態は識別できますが、側髪を延長しましたが、髪の白線と顎下の境界が残ります。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v10a',
    label: '全身 v10a',
    name: '全身 v10a',
    rig: '../kohako/kohako-full-v10a.p2lrt',
    status: 'rejected',
    evaluation: '胸像 v45 の頭部を移植した試験モデル・担当評価: 未受入',
    problems: '目と口の状態は識別できますが、首の下地に角状の境界が残り、髪にも明線が見えます。',
    notice: '既存素材を使用した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v9',
    label: '全身 v9',
    name: '全身 v9',
    rig: '../kohako/kohako-full-v9.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 未受入',
    problems:
      '原寸 1536x2752（4096 アトラス1枚、約8MB）で構築し外周の白混じりを推定補正しましたが、分離マスクは v8 の拡大で、目のぼけ・閉眼時の明るい肌パッチ・口の細線・髪や腕の断片・回転時の継ぎ目は v8 から明確に改善していません。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v8',
    label: '全身 v8',
    name: '全身 v8',
    rig: '../kohako/kohako-full-v8.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 未受入',
    problems:
      '髪片と目の下地を調整しましたが明確な改善は見られず、口の細線、閉眼端の影、髪や腕の断片、回転時の継ぎ目が残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v7',
    label: '全身 v7',
    name: '全身 v7',
    rig: '../kohako/kohako-full-v7.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 未受入',
    problems: '原画の口線に戻しましたが全身表示で細く、閉眼端の影、髪や腕の断片、回転時の継ぎ目が残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v6',
    label: '全身 v6',
    name: '全身 v6',
    rig: '../kohako/kohako-full-v6.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 未受入',
    problems:
      '口線の両端は濃くなりましたが中央の途切れは残り、原画との差も増えました。目周辺の乱れ、髪や腕の断片、回転時の継ぎ目が残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v5',
    label: '全身 v5',
    name: '全身 v5',
    rig: '../kohako/kohako-full-v5.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 不採用（本人確認用）',
    problems:
      'v4 より改善: 開眼時の虹彩の欠けが減り、碧眼の色が戻りました（原因は描画縮小ではなく目の層の被覆不足）。未解決: 原画との差や目の周囲の乱れは残ります。口の細線は全身表示で見えにくく、髪や腕の断片、回転時の継ぎ目も残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v4',
    label: '全身 v4',
    name: '全身 v4',
    rig: '../kohako/kohako-full-v4.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 不採用（本人確認用）',
    problems:
      'v3 より改善: まばたきで目が 1→0.5→0 と連続して閉じるようになりました（v3 は点やぼけ）。悪化/未解決: 開眼時の虹彩・輪郭が v3 より大きくぼけ、目元の原画との差が増えました。口には原画の線を使いますが、静止時にもぼけ・途切れが残り、開口の品質も不十分です。髪や腕の断片、回転時の継ぎ目も残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v3',
    label: '全身 v3',
    name: '全身 v3',
    rig: '../kohako/kohako-full-v3.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 不採用（本人確認用）',
    problems:
      'v2 より改善: 開眼時の目元の肌色の矩形が消え、虹彩の色が戻りました（ただし原画よりややぼけます）。未解決/悪化: 閉眼は暗いぼけと点になり、まぶたの線になりません。静止時の口は笑みの線が消え、薄い赤みと点だけになります。髪の白片・衣装片と、動作時の肩・腕の継ぎ目も残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v2',
    label: '全身 v2',
    name: '全身 v2',
    rig: '../kohako/kohako-full-v2.p2lrt',
    status: 'rejected',
    evaluation: '全身モデル試作・担当評価: 不採用（本人確認用）',
    problems:
      'v1 より改善: 口元の黒い穴が消え、長髪の房の間・腕の外側・足元の白背景が大きく減りました。悪化/未解決: 目の周りに肌色の矩形が出て虹彩が薄く、閉眼は単純な線です。口線が途切れ、自然に開きません。髪に細い白片・衣装片が残り、体の回転で継ぎ目が残ります。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m16:6d6f74696f6e': 'Shake',
      'modifier:m17:6d6f74696f6e': 'Idle',
      'modifier:m18:6d6f74696f6e': 'Blink',
      'modifier:m19:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-full-v1',
    label: '全身 v1',
    name: '全身 v1',
    rig: '../kohako/kohako-full-v1.p2lrt',
    status: 'old',
    evaluation: '全身モデル試作・本人の美術受入前',
    problems:
      '目が閉じず、口元に透過穴があります。髪周囲と足元に白背景が残り、動作で継ぎ目が露出します。自動分離は未完成です。',
    notice: '原画からローカル処理で切り出した検証用試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクター。',
    clipNames: {
      'modifier:m15:6d6f74696f6e': 'Shake',
      'modifier:m16:6d6f74696f6e': 'Idle',
      'modifier:m17:6d6f74696f6e': 'Blink',
      'modifier:m18:6d6f74696f6e': 'Talk',
    },
  },

  {
    id: 'kohako',
    status: 'old',
    evaluation: '旧版',
    problems: '髪固定、目の下の境目、開口の二重線。',
    label: 'コハコ（最小本人モデル）',
    name: 'コハコ 最小本人モデル v0',
    rig: '../kohako/kohako-min.p2lrt',
    notice:
      'コハコ正本キャラシートの胸像 1 体から、切り抜き・透過・周囲の肌色での穴埋めと、正本の線色での閉じ目・閉じ口の描き足しだけで作った試作 v0 です（画像生成 AI は不使用）。動くもの: まばたき・口の開閉・顔まわりの角度変形・呼吸・視線・表情。固定のもの: 髪（前後の分離と揺れ）・腕と手・眉。目の下の境目と、口を開いたときの二重線が残っています。',
    credits: 'コハコ: Owner のオリジナルキャラクター（正本シートからの派生、公開許可済み）。',
    clipNames: {
      'modifier:m23:6d6f74696f6e': 'Idle',
      'modifier:m24:6d6f74696f6e': 'Blink',
      'modifier:m25:6d6f74696f6e': 'Nod',
      'modifier:m26:6d6f74696f6e': 'Shake',
      'modifier:m27:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v5',
    status: 'old',
    evaluation: '旧版',
    problems: '閉眼でまつげが残り、口がやや下、上向きで髪下が赤い。',
    label: 'コハコ v5 試作（三つ編み下の衣装）',
    name: 'コハコ 本人モデル v5 試作',
    rig: '../kohako/kohako-v5.p2lrt',
    notice:
      'v3 の構成のまま、三つ編みが揺れたときに見える胸の衣装（金紐・桜飾り・紫の着物）を、正本の欠損部だけを描き足した生成素材（Codex の ChatGPT 契約内の画像生成）で補完し、v3 のぼけた補完跡をなくした試作です。既定の見た目は v3 と同じです。既知の不具合: 後ろ髪の大半は体と同じ層で揺れません。桜の髪飾りの脇の白い縁と、前髪の隙間の細い肌色が一部残ります。Nod クリップと腕・手・眉は未対応です。',
    credits:
      'コハコ: Owner のオリジナルキャラクター（正本シートからの派生と、正本を参照して生成した下地。公開許可済み）。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v6',
    status: 'old',
    evaluation: '前回の最新配備版',
    problems: 'まつげ残り、閉眼の四角いパッチ、口が上すぎ、前髪下の赤み。口パク動作確認済み。',
    label: 'コハコ v6 試作（目・口・額）',
    name: 'コハコ 本人モデル v6 試作',
    rig: '../kohako/kohako-v6.p2lrt',
    skipSmallMouth: true,
    notice:
      'v5 の目尻・閉眼時のまつげと額の下地を調整し、閉じた口の位置を上げた試作です。小さく開いた口（0.1〜0.3）では閉口線と開口が重なるため、口パクではこの帯を飛ばしています。後ろ髪の大半は体と同じ層で揺れません。Nod クリップと腕・手・眉は未対応です。',
    credits:
      'コハコ: Owner のオリジナルキャラクター（正本シートからの派生と、正本を参照して生成した下地。公開許可済み）。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v1',
    label: 'コハコ v1',
    name: 'コハコ v1',
    rig: '../kohako/kohako-v1.p2lrt',
    status: 'old',
    evaluation: '旧版・試作',
    problems: '前髪と横髪を層分離し髪物理を追加。首振り極値で額・頬、三つ編み極値で衣装に継ぎ目。',
    notice: '前髪と横髪を層分離し髪物理を追加。首振り極値で額・頬、三つ編み極値で衣装に継ぎ目。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m11:6d6f74696f6e': 'Shake',
      'modifier:m12:6d6f74696f6e': 'Idle',
      'modifier:m13:6d6f74696f6e': 'Blink',
      'modifier:m14:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v2',
    label: 'コハコ v2',
    name: 'コハコ v2',
    rig: '../kohako/kohako-v2.p2lrt',
    status: 'old',
    evaluation: '旧版・試作',
    problems: '顔を分離し頬の継ぎ目を解消。頭頂の白縁、前髪隙間、三つ編み下の補完跡。',
    notice: '顔を分離し頬の継ぎ目を解消。頭頂の白縁、前髪隙間、三つ編み下の補完跡。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v3',
    label: 'コハコ v3',
    name: 'コハコ v3',
    rig: '../kohako/kohako-v3.p2lrt',
    status: 'old',
    evaluation: '旧版・試作',
    problems: '頭頂の白縁を軽減。桜飾り脇の白縁、前髪隙間の肌色、三つ編み下の補完跡。',
    notice: '頭頂の白縁を軽減。桜飾り脇の白縁、前髪隙間の肌色、三つ編み下の補完跡。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v11',
    label: 'コハコ v11',
    name: 'コハコ v11',
    rig: '../kohako/kohako-v11.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用',
    problems: '開眼の縁は解消。閉眼の白い補修面と太い二重まつげが v6 より悪化。口 0.5 の二重線、額の赤三角。',
    notice: '開眼の縁は解消。閉眼の白い補修面と太い二重まつげが v6 より悪化。口 0.5 の二重線、額の赤三角。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v12',
    label: 'コハコ v12',
    name: 'コハコ v12',
    rig: '../kohako/kohako-v12.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用',
    problems: '目・額は v6 と同じ。口 0.75/1 は原画にほぼ一致、閉口は高い位置のギザついた平坦線、0.25/0.5 は二重線。',
    notice: '目・額は v6 と同じ。口 0.75/1 は原画にほぼ一致、閉口は高い位置のギザついた平坦線、0.25/0.5 は二重線。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v13',
    label: 'コハコ v13',
    name: 'コハコ v13',
    rig: '../kohako/kohako-v13.p2lrt',
    status: 'old',
    evaluation: '前回の試作（首振りを抑制・髪の違和感と目口額は未達、本人確認用）',
    problems:
      '髪の大きなずれの主因は「考え中」の首振り（約40°）でした。全本人モデル共通で首振りを0.3倍（最大約21°）に抑えて軽減。v13 の後ろ髪レイヤー移動自体の効果は小さく、後ろ髪の大半は体と同じ層で揺れません。目・口・額は v6 の課題が残っています。',
    notice:
      '原画由来の後ろ髪の露出部分を体から後ろ髪レイヤーへ移した試作です。静止画の髪の輪郭は原画とおおむね一致しており、大きなずれは「考え中」の首振りで頭髪が体側の髪から外れて後ろ髪の下地が見えることが原因でした（首振りを抑えて軽減）。目・口・額は v6 と同じです。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v14',
    label: 'コハコ v14',
    name: 'コハコ v14',
    rig: '../kohako/kohako-v14.p2lrt',
    status: 'old',
    evaluation: '前回の試作・担当評価: 不採用・本人確認用',
    problems:
      '後ろ髪の下地を原画由来の髪に変更。体側に残る髪との継ぎ目と、目・口・額の既知の課題は残ります。動作時の美術上の違和感は本人確認が必要です。',
    notice:
      'v13 の後ろ髪の生成下地を、原画の髪から採った色と線を拡張した下地に置き換えた試作です。元の髪の一部は体に残り、動く髪との段差を解消していません。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v14b',
    label: 'コハコ v14b',
    name: 'コハコ v14b',
    rig: '../kohako/kohako-v14b.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用・比較用',
    problems: '体側の髪をさらに後ろ髪に移す試作。既定ポーズにも差が生じ、髪揺れの輪郭や継ぎ目が残ります。',
    notice:
      'v14 の下地に加えて、体側と後ろ髪側に重なっていた一部の髪を後ろ髪側にまとめた比較試作です。原画の髪の完全分離や衣装境界の補完には至っていません。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v15',
    label: 'コハコ v15',
    name: 'コハコ v15',
    rig: '../kohako/kohako-v15.p2lrt',
    status: 'old',
    evaluation: '旧版・試作・担当評価: 不採用',
    problems: '外側の髪を部分移動したが、完全分離と衣装下地の補完は未達。首振り時の継ぎ目が残ります。',
    notice:
      'v14 の body 上の外側の髪を多角形と暗色で選び、頭角度と HairBack に追従する後ろ髪へ移した試作です。目・口・額は v14 と同じです。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v15b',
    label: 'コハコ v15b',
    name: 'コハコ v15b',
    rig: '../kohako/kohako-v15b.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用・比較用',
    problems: '手描きに近い選択範囲と補完は近似で、外側の輪郭と明るい筋が残ります。',
    notice: '原画の髪画素と肩付近の局所補完を使う比較試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v15c',
    label: 'コハコ v15c',
    name: 'コハコ v15c',
    rig: '../kohako/kohako-v15c.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用・比較用',
    problems: '三つ編み裏の体側補完を減らした試作。顔横に白い抜けが生じ、細い明線も残ります。',
    notice: 'v15b から、独立した三つ編みの裏に残る暗い体側補完を削り、髪の外周の半透明画素を補正した試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v15e',
    label: 'コハコ v15e',
    name: 'コハコ v15e',
    rig: '../kohako/kohako-v15e.p2lrt',
    status: 'rejected',
    evaluation: '担当評価: 不採用・閉眼素材の比較用',
    problems:
      '完全に閉じた状態は v13 より改善。半開きには肌色パッチと青い目が残り、閉眼への切り替えが不自然です。髪は v15 と同じ課題が残ります。',
    notice: 'v15 の閉眼だけ、事前生成された画像の目周辺を位置合わせして重ねた試作です。開眼素材は v15 と同じです。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v16',
    label: 'コハコ v16',
    name: 'コハコ v16',
    rig: '../kohako/kohako-v16.p2lrt',
    status: 'rejected',
    evaluation: '前回の試作・担当評価: 不採用',
    problems:
      '完全閉眼（まぶたの弧）と閉口（原画位置の穏やかな笑み）は v13 より改善。一方、閉眼は 0.3〜0.35 の切替が急で、目周辺に肌色境界が残ります。口 0.25〜0.5 に閉口線と開口の二重線が残り、口 1 の上唇に段差があります。髪は v13 と同じく体側に残る髪との継ぎ目が残ります。',
    notice: 'v13 に閉眼と閉口の生成素材を位置合わせして統合した試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
    skipSmallMouth: true,
  },
  {
    id: 'kohako-v17',
    label: 'コハコ v17',
    name: 'コハコ v17',
    rig: '../kohako/kohako-v17.p2lrt',
    status: 'old',
    evaluation: '前回の試作・担当評価: 不採用（髪ずれは v23 で修正）',
    problems:
      '口 0.4〜0.5 は v16 の二重線から単一の口形に改善。一方、口 0.25 では閉口線と半開き口の二重線が残り、0.4〜0.5 でも口端に線の断片が残ります。口 1 の上唇に段差があり、閉眼は切替が急で目周辺に肌色境界があります。髪は v13 と同じく体側に残る髪との継ぎ目が残ります。',
    notice: 'v16 に半開き口の生成素材を位置合わせして統合した試作です。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v23',
    label: 'コハコ v23',
    name: 'コハコ v23',
    rig: '../kohako/kohako-v23.p2lrt',
    status: 'old',
    evaluation: '前回の試作・担当評価: 髪の首振りずれを改善（髪飾り形の下地と口・目は v24 で修正）',
    problems:
      '首振り（AngleX ±20〜30）でも肩から下の髪と三つ編みが体に留まり、v17 で起きていた髪全体の横ずれ・下地の露出・衣装への重なりは解消しました。残る点: 肩線（y 365〜425）で上下の髪がつながる位置に ±30° 時に数 px の段差。目・口は v17 と同じ（口 0.2〜0.3 の二重線、閉眼の急な切替）。',
    notice:
      'v17 の髪（後ろ髪・左右の横髪/三つ編み）を肩線で「頭に追従する上部」と「体に留まる下部」の 2 層に分けた試作です。素材追加・画像生成なし。原因は素材不足ではなく、psd2live の髪テンプレートが胸まである髪全体を頭に追従させていたこと（TD-21 再評価）。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v24',
    label: 'コハコ v24',
    name: 'コハコ v24',
    rig: '../kohako/kohako-v24.p2lrt',
    status: 'old',
    evaluation: '前回の試作・担当評価: 髪飾り形の下地を除去し、口と目を連続変形に変更（採用候補・本人確認用）',
    problems:
      '残る点: 閉口（口 0）の線が細く薄い。まばたきの最後（目 0.15→0）で生成閉眼パッチへ切り替わるため、0.1 付近で一瞬まぶたが二重に見える。三つ編み脇に体側の淡い補完跡が少し残る。肩線（±30°）の数 px の段差は v23 と同じ。',
    notice:
      'v23 の髪分割を維持したうえで 3 点を直した試作です（画像生成なし）。(1) 髪飾り: 桜の髪飾りを前髪層へ切り出したとき、その形のまま髪色で塗られた下地が体と後ろ髪に残っていて、首振りで髪飾りの左に黒い花形が出ていました。推定した頭の輪郭の外側だけ透明にしました。(2) 口: v6〜v22 で重ねていた閉口線・半開きの層を外し、原画の開口 1 枚を psd2live のメッシュ変形で閉じるようにしました（閉口層は生成器の切替規則で中開度まで表示され続け、不透明度キーが効いていなかったのが二重線の原因）。(3) 目: まぶたの変形で 1→0.15 まで閉じ、0.15 以下だけ生成閉眼パッチに切り替えます。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: {
      'modifier:m13:6d6f74696f6e': 'Shake',
      'modifier:m14:6d6f74696f6e': 'Idle',
      'modifier:m15:6d6f74696f6e': 'Blink',
      'modifier:m16:6d6f74696f6e': 'Talk',
    },
  },
  {
    id: 'kohako-v25',
    label: 'コハコ v25',
    name: 'コハコ v25',
    rig: '../kohako/kohako-v25.p2lrt',
    status: 'old',
    evaluation: '前回の試作・担当評価: v24 の静止時の口(赤い点線)を修正。髪飾り混入解消・口目連続変形は v24 と同じ',
    problems:
      '口 0.04 では閉口線と開口形が薄く重なります。髪: 肩線で上下に分けた構造のため、首振り（X±20〜30、考え中の約 14〜21°）で外側の髪の輪郭に段差・折れ、三つ編みの折れ、離れた側で下の髪の縁が体の横にはみ出します（TD-23 の録画で確認。v24 と同じ。次は分割をやめて追従を勾配にする v26 を予定）。',
    notice: '静止時は顔に追従する閉口線を表示し、開口に切り替えます。画像生成なし。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v27',
    label: 'コハコ v27',
    name: 'コハコ v27',
    rig: '../kohako/kohako-v27.p2lrt',
    status: 'old',
    evaluation: '過去の試作・担当評価: 自然な首振りの範囲で肩の髪の段差を軽減（本人確認用）',
    problems:
      '髪の肩線での分割をやめ、肩より下の髪の頂点を頭の動きと逆向きに補正しました。実際の動き（考え中の首振り X 約 15°）の録画では v25 の右肩外側の段差が目立たなくなりましたが、左肩外側に細い白い筋が出る瞬間があり、大きな首振り（X±30 と上下の組合せ）では肩下に約 10px のずれが残ります。口・目・髪飾りは v25 と同じ処理です。',
    notice: 'v26（髪の分割なし）に肩下の頂点補正を加えた試作です。画像生成なし。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v29',
    label: 'コハコ v29',
    name: 'コハコ v29',
    rig: '../kohako/kohako-v29.p2lrt',
    status: 'previous-latest',
    evaluation: '前回の試作・担当評価: 長い髪を体から分離し肩の下地を補完（本人確認用）',
    problems:
      '肩に掛かる長い髪（外側の細い房を含む）を、髪の色だけで選んで体から切り離し、後ろ髪と一緒に動くようにしました。体側の隠れていた肩・衣装は生成済みの下地（髪枠 1/4）で埋め、衣装の外の白い背景は透明にしています。v27 と同じ動きの録画では、右肩外側の白い筋と左肩の房と肩当ての間の白い帯が消えました。一方、左肩当ての上端に小さな白い欠片と細い線が出る瞬間が残ります。髪は全長が頭に追従するので、大きな首振りでは髪の先も一緒に動きます。口・目・髪飾りは v25 と同じ処理です。',
    notice: 'v26 の部品（v17 配置＋髪飾り下地修正）から作り直した試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v30',
    label: 'コハコ v30',
    name: 'コハコ v30',
    rig: '../kohako/kohako-v30.p2lrt',
    status: 'previous-latest',
    evaluation: '前回の試作・担当評価: 左肩当て上端の白い欠片を解消（本人確認用）',
    problems:
      'v29 で考え中の首振り（t≈6.0s）に左肩当ての上端に出ていた白い欠片は、体の層の肩の上端が水平に切れていて、髪が動くと背景が見えていたものでした（原画では三つ編みに隠れ、生成下地も背景だった所）。肩当ての上端から襟の脇までの自然な肩の線の下を、衣装の暗色で埋めました。同じ動きの録画では大きな白い欠片は消え、ごく小さな点と髪の中の細い線は残ります。大きな首振りでは v29 と同じく髪の先も一緒に動きます。口・目・髪飾り・髪は v29 と同じ処理です。',
    notice: 'v29 の体の層の左肩だけを直した試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v35',
    label: 'コハコ v35',
    name: 'コハコ v35',
    rig: '../kohako/kohako-v35.p2lrt',
    status: 'previous-latest',
    evaluation: '前回の試作・担当評価: 左肩上の髪の中の点線を解消（本人確認用）',
    problems:
      '考え中の首振りで左肩当ての上の暗い髪に出ていた細い白っぽい点線は、v29 で髪を色で切り出したとき、原画で房と房の間に残っていた 1〜3px の明るい隙間が後ろ髪の層の中で透ける細い切れ目になっていたものでした（描画のフィルタを変えても残ることを確認）。後ろ髪の層で幅 5px 未満の切れ目だけを隣の髪色で埋めました（1,674px、外形と房の先の広い隙間はそのまま）。v30 と同じ動きの録画では点線が消え、首振り全体でも退行は見当たりません。首振り開始直後の肩当て左上のごく小さな白い点は残り、大きな首振りでは髪の先も一緒に動きます。口・目・髪飾り・体は v30 と同じ処理です。',
    notice: 'v30 の後ろ髪の層の細い切れ目だけを埋めた試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v36',
    label: 'コハコ v36',
    name: 'コハコ v36',
    rig: '../kohako/kohako-v36.p2lrt',
    status: 'previous-latest',
    evaluation: '前回の試作・本人評価: 後ろ髪が顔と無関係に動く症状は未解決（担当の当時の判断は v37 で撤回）',
    problems:
      '【v37 で判明】顔の横に見える髪と頭頂の外周は、実際には体の層に焼き込まれたままで、首を振っても体と一緒に止まっていました。v36 で直したのは体の裏に隠れた後ろ髪の頂点で、見えている髪ではありませんでした。以下は当時の記録です。v35 では、首を左右に向けても後ろ髪の根元がほとんど動かず（顔 +8px に対し 0px）、首の傾き（待機中の揺れ）では肩より下の長い髪が顔と逆向きに動き（体は動かないのに −10〜−19px）、さらに髪の物理が胸までの長い髪全体を顔の約 2 倍の幅・約 0.2 秒遅れで振っていました。v36 では、根元（顎より上）は頭の向き・うなずきに追従し、肩より下は首の傾きを打ち消して体に留まるようにし（間はなめらかにつなぐ）、物理の振れ幅を約 4 割に下げました（毛先の遅れは残しています）。同じ動きの録画で、肩の外側の長い房が肩当てから離れて浮く動きはなくなりました。首の傾きで毛先がわずかに上下する（±3px 程度）点と、口・目の既知の課題は残ります。',
    notice: 'v35 と同じ素材で、後ろ髪の追従と揺れだけを直した試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v37',
    label: 'コハコ v37',
    name: 'コハコ v37',
    rig: '../kohako/kohako-v37.p2lrt',
    status: 'previous-latest',
    evaluation: '前回の試作・本人評価: 顔と後ろ髪の動きは自然（2026-11-07 Owner 受入、髪の動きの退行比較基準）',
    problems:
      'v36 までは、顔の横に見える髪と頭頂の外周の髪が体の層に焼き込まれたままでした（描画順は 後ろ髪 < 体 < 顔 < 前髪 のため、頭に追従する後ろ髪の上部はその裏に隠れていました）。首を振ると顔・前髪・三つ編み・外側の長い髪は頭と一緒に動くのに、顔のすぐ横の髪は体と一緒に止まり、互いにすべって見えていました。さらに、psd2live が体の層の範囲から肩の線を頭の中（y≈92）と推定していたため、体の回転（待機中の揺れ）で頭ごと ±35px 振れていました。v37 では体の層の顎より上の髪（41,757px）と側面の細い髪の輪郭（1,488px）を、同じ位置のまま後ろ髪の層へ移しました（静止時の見た目は同じ）。同じ動きの録画で、顔の横に見える髪の、顔に剛体追従した場合の位置からのずれは、v36 の最大 10〜40px から 1〜4px になりました（顔の向き・首の傾き・呼吸・体の回転とも）。体の回転では首がほぼ動かなくなり（psd2live 本来の動き）、肩より下の長い髪は胴の回転に追従させました。毛先の自然な揺れ（物理）は残しています。首を大きく傾けたときに右肩の外側に小さな暗い欠片が見えることがある点と、口・目の既知の課題は残ります。',
    notice:
      'v36 と同じ素材で、体の層に残っていた頭の髪を後ろ髪の層へ移し、肩より下の長い髪を体の回転に追従させた試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v38',
    label: 'コハコ v38',
    name: 'コハコ v38',
    rig: '../kohako/kohako-v38.p2lrt',
    status: 'previous-latest',
    evaluation:
      '前回の試作・担当評価: 首を傾けたときの右肩の外側の小さな暗い欠片を解消（髪の動きは本人受入済みの v37 と同じ）',
    problems:
      '首を大きく傾けたときに右肩の外側に見えていた小さな暗い欠片は、体の層に残っていた髪の残り（浮いた髪のハイライト、古い外輪郭の点線、右肩の上端に突き出た暗い髪の輪郭）でした。静止時は後ろ髪の裏に隠れていて、首を傾けて後ろ髪が離れると見えていました。体の本体につながっていない画素（約 570px）と、肩の上端の突起（44px）を透明にしました。衣装そのものと髪の動き（v37 で本人に「自然」と受入済み）は変えていません。口・目の既知の課題は残ります。',
    notice: 'v37 の体の層から髪の残りの欠片だけを消した試作です。今回の画像生成は 0 回です。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07、髪枠 1/4）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v46',
    label: 'コハコ v46',
    name: 'コハコ v46',
    rig: '../kohako/kohako-v46.p2lrt',
    status: 'old',
    evaluation: 'Gemini API 素材の半開き目・比較用',
    problems:
      'v45 と同じ切替方式ですが、Gemini 素材は両目が大きく開き、まつ毛が濃いため、閉眼との切替に大きな段差が見えます。静止の開度 0.60 には両案とも灰色の重なりが残ります。',
    notice: '既存の Gemini 素材を位置合わせした比較用モデルです。最新の試作は v45 のままです。',
    credits: 'コハコ: Owner のオリジナルキャラクターからの派生。半開き目は生成済み Gemini 素材。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'kohako-v45',
    label: 'コハコ v45',
    name: 'コハコ v45',
    rig: '../kohako/kohako-v45.p2lrt',
    status: 'previous-latest',
    evaluation:
      '胸像の前回の試作・本人の美術受入前（担当評価: まばたき途中の灰色の二重像が通常速度・スローの録画で消えた）',
    problems:
      'v38 は、まばたきの途中で開いた目と閉じた目が半透明で重なり、灰色の二重像（特に閉じる直前・開き始め）が出ていました。v45 では、TD-30 で生成した半開きの目素材を開度 0.135〜0.60 の間だけ表示し、その前後は短い区間で切り替えます。通常待機 15 秒（まばたき 8 回）、0.15 秒の開閉、同じ軌道の 1/5 スローの録画で、灰色の二重像は見えませんでした。残る課題: 切替点（開度 0.135 / 0.60）ちょうどの値で描画されると 1 フレームだけ薄い重なりが出る可能性があり、スローでは半開き→閉眼で目の形が段階的に切り替わります。口は v38 と同じ既知の課題が残ります。髪と右肩は v38 と同じです。',
    notice:
      'v38 の目だけを変えた試作です（目元以外の描画は v38 と画素一致）。今回の画像生成は 0 回で、半開きの目素材は TD-30 で Codex 組込み画像生成により作成済みのものです。選択欄の「v45-video」で v38 との比較動画を見られます。',
    credits:
      'コハコ: Owner のオリジナルキャラクターからの派生。肩の下地・半開きの目は Codex 組込み画像生成（ChatGPT 契約内、2026-11-07）。',
    clipNames: CLIPS_M14,
  },
  {
    id: 'sample',
    status: 'old',
    evaluation: '比較用サンプル',
    problems: '本人モデルではありません。',
    label: 'サンプル（tml）',
    name: 'tml（PSD2Live の CC0 サンプル）',
    rig: 'tml.p2lrt',
    notice: '比較用のサンプルです。コハコのモデルではありません。',
    credits: 'サンプル tml: CC0 1.0。',
  },
]

/**
 * クエリ無しの URL で表示する「最新の配備済み本人モデル」（現在は全身 v11r）。新しい版を配備したらここを更新する。
 * 本人の美術受入とは別で、検証版として表示する（受入済みの意味ではない）。
 */
export const LATEST_MODEL_ID: RigModelId = 'kohako-full-v11r'

/**
 * 本人モデルの視線（= 首振り）の倍率。BOXP-441 TD-18: 「考え中」の視線 (0.6, 0.5) と待機モーションが重なると
 * AngleX が約 40° まで回り、頭髪の塊が体側の長い髪から外れて後ろ髪の下地が露出した（実ブラウザで再現）。
 * 本人モデルは髪が体と同じ層に残っているため、首振りを継ぎ目が目立たない範囲に抑える。サンプルは原寸のまま。
 */
export const KOHAKO_LOOK_SCALE = 0.3

/** モデルに合わせて視線を縮める。 */
export function lookFor(model: RigModel, x: number, y: number): [number, number] {
  const s = model.id === 'sample' ? 1 : KOHAKO_LOOK_SCALE
  return [x * s, y * s]
}

/** 全身モデルか。モデルの設定 `fullBody` を優先し、無ければ ID が `kohako-full-` で始まるかで決める。 */
export function isFullBodyModel(model: Pick<RigModel, 'id' | 'fullBody'>): boolean {
  return model.fullBody ?? model.id.startsWith('kohako-full-')
}

/** 演技の作り方。設定優先、書いていない古い呼び出しは ID が kohako-full-v11r のときだけ 'v11r'（nextgen-acting-spec.md R1）。 */
export function actingFor(model: Pick<RigModel, 'id' | 'acting'>): RigModel['acting'] {
  return model.acting ?? (model.id === 'kohako-full-v11r' ? 'v11r' : undefined)
}

/** `?model=` の値をモデル ID に直す（`kohako-v0` は v0 の別名）。 */
export function normalizeModelId(id: string | null): string | null {
  return id === 'kohako-v0' ? 'kohako' : id
}

/** URL の `?model=` からモデルを選ぶ。無い・不明な値なら最新の配備済み本人モデル。 */
/** 試作の選択欄に出すモデル。本人限定のモデルは選んでいるときだけ出す。 */
export function selectorRigModels(selectedId: string): readonly RigModel[] {
  return rigModels.filter((m) => !m.privateRig || m.id === selectedId)
}
export function modelFor(search: string): RigModel {
  const id = normalizeModelId(new URLSearchParams(search).get('model'))
  return rigModels.find((m) => m.id === id) ?? (rigModels.find((m) => m.id === LATEST_MODEL_ID) as RigModel)
}

/** 表示中のモデルが「クエリ無しで出る最新配備版」か、明示指定された比較用の版かの説明。 */
export function modelStatus(model: RigModel): string {
  return model.evaluation
}

/** モデルのクリップ ID を表示名に直す（名前が無い ID はそのまま）。 */
export function clipName(model: RigModel, id: string): string {
  return model.clipNames?.[id] ?? id
}

/** 表示名からクリップ ID に戻す。 */
export function clipIdFor(model: RigModel, ids: readonly string[], name: string | null): string | null {
  if (name == null) return null
  return ids.find((id) => clipName(model, id) === name) ?? null
}

/** 口パク出力の写像。skipSmallMouth のモデル（v6、v11、v12: 小開度で二重線が残る）だけ、0.12 未満を閉口、それ以上を 0.35 以上の開口にする。他のモデルは 0..1 にそのまま収める。 */
export function mouthLevel(model: Pick<RigModel, 'skipSmallMouth'>, level: number): number {
  if (!(level > 0)) return 0
  if (!model.skipSmallMouth) return Math.min(1, level)
  if (!(level >= 0.12)) return 0
  return Math.min(1, 0.35 + 0.65 * level)
}

export type LostPrototype = { id: string; evaluation: string; problems: string; images: string[]; note?: string }
export const lostPrototypes: readonly LostPrototype[] = [
  {
    id: 'kohako-full-art-v0',
    evaluation: '全身原画の試作（Gemini 生成・本人の原画受入前、未分離・未リグ）',
    problems:
      '正面・中立の立ち姿で、頭から足先まで入り、両腕は体から離れています。担当確認では、髪飾りの垂れ飾りが短い、脚がやや長細い、長い髪が腕の外側に沿って重なる、の差があります。1 枚の原画で、レイヤー分離もリグもまだありません。',
    images: [
      './kohako/live2d/compare/kohako-full-art-v0.jpg',
      './kohako/live2d/compare/kohako-full-art-v0-vs-sheet.jpg',
    ],
    note: '全身モデル用の新しい原画です（左: 作画資料の全身図、右: 新しい原画）。本人の原画受入後にパーツ分離・リグへ進みます。最新の試作モデルは v45 のままです。',
  },
  {
    id: 'kohako-v46-video',
    evaluation: 'v45 と v46 の比較動画',
    problems:
      'v46 は v45 より両目が大きく開き、閉眼との段差が目立ちます。録画で確認した範囲では明瞭な二重像や片目残りは見えませんが、静止の切替点では両案に重なりがあります。',
    images: [
      './kohako/live2d/compare/kohako-v46-material.jpg',
      './kohako/live2d/compare/kohako-v46-alignment-overlay.jpg',
      ...Array.from({ length: 5 }, (_, i) => `./kohako/live2d/compare/kohako-v46-sequence-${i}.jpg`),
      './kohako/live2d/compare/kohako-v46-idle-sheet.jpg',
      './kohako/live2d/compare/kohako-v46-blink-sheet.jpg',
      './kohako/live2d/compare/kohako-v46-slow-sheet.jpg',
    ],
    note: '連続シートは上が v45、下が v46。動画は左が v45、右が v46。開度 0 → 1 → 0、正面と X ±30 / Y ±20。',
  },
  {
    id: 'kohako-v45-video',
    evaluation: 'v38 と v45 の比較動画',
    problems:
      'v38 はまばたき途中に灰色の二重像が出ます。v45 では半開きの目素材で置き換え、録画した範囲では二重像が消えました。切替点ちょうどの値での 1 フレームの薄い重なりの可能性と、スローでの目の形の段階的な切替が残ります。',
    images: [
      ...Array.from({ length: 5 }, (_, i) => `./kohako/live2d/compare/kohako-v45-eyes-${i}.jpg`),
      ...Array.from({ length: 5 }, (_, i) => `./kohako/live2d/compare/kohako-v45-sequence-${i}.jpg`),
      './kohako/live2d/compare/kohako-v45-idle-sheet.jpg',
      './kohako/live2d/compare/kohako-v45-blink-sheet.jpg',
      './kohako/live2d/compare/kohako-v45-slow-sheet.jpg',
    ],
    note: '静止画と連続シートは上が v38、下が v45、動画は左が v38、右が v45 です。静止画は正面、X −30 / +30、Y −20 / +20 の順。連続シートは開度 0 → 1 → 0 の 0.05 刻み（静止画では切替点付近に薄い重なりが見えます）。待機は 15 秒、等速は開閉 0.15 秒、スローは同じ軌道の 1/5 倍速です。v45 のモデル自体は選択欄の v45 で表示できます。',
  },
  {
    id: 'kohako-v44',
    evaluation: '不採用・比較画像',
    problems: '開眼時の片目残りは解消しましたが、開閉の切替で急な段差と灰色の重なりが残ります。',
    images: [
      './kohako/live2d/compare/kohako-v44-eyes-0.jpg',
      './kohako/live2d/compare/kohako-v44-eyes-1.jpg',
      './kohako/live2d/compare/kohako-v44-eyes-2.jpg',
      './kohako/live2d/compare/kohako-v44-eyes-3.jpg',
      './kohako/live2d/compare/kohako-v44-eyes-4.jpg',
      './kohako/live2d/compare/kohako-v44-blink.jpg',
    ],
    note: 'v44 は不採用のため v38 を表示します。上段は v38、下段は候補、左端は原画です。正面、X −30 / +30、Y −20 / +20 の順。開度は 1 / 0.95 / 0.9 / 0.75 / 0.6 / 0.59 / 0.5 / 0.4 / 0.3 / 0.2 / 0.15 / 0.11 / 0.1 / 0.05 / 0。連続シートは正面で 0 → 1 → 0 を 0.05 刻みで並べた静止画です。',
  },
  {
    id: 'kohako-v43',
    evaluation: '不採用・比較画像',
    problems: '開眼時に片目が半開きとなり、切替中には目が薄く重なります。',
    images: [
      './kohako/live2d/compare/kohako-v43-eyes-0.jpg',
      './kohako/live2d/compare/kohako-v43-eyes-1.jpg',
      './kohako/live2d/compare/kohako-v43-eyes-2.jpg',
      './kohako/live2d/compare/kohako-v43-eyes-3.jpg',
      './kohako/live2d/compare/kohako-v43-eyes-4.jpg',
      './kohako/live2d/compare/kohako-v43-blink.jpg',
      './kohako/live2d/compare/kohako-v43-source.jpg',
      './kohako/live2d/compare/kohako-v43-generated.png',
    ],
    note: 'v43 は不採用のため v38 を表示します。静止比較の上段は v38、下段は候補、左端は原画です。順に正面、X −30 / +30、Y −20 / +20。開度は 1 / 0.75 / 0.6 / 0.5 / 0.4 / 0.3 / 0.2 / 0.15 / 0.1 / 0。連続シートは正面で 0 → 1 → 0 を 0.05 刻みで並べた静止画です。',
  },
  {
    id: 'kohako-v42',
    evaluation: '不採用・比較画像',
    problems: '中間口への切替時の 0.02 と開口への切替時の 0.3 で二重線が見えます。',
    images: [
      './kohako/live2d/compare/kohako-v42-mouth-0.jpg',
      './kohako/live2d/compare/kohako-v42-mouth-1.jpg',
      './kohako/live2d/compare/kohako-v42-mouth-2.jpg',
      './kohako/live2d/compare/kohako-v42-mouth-3.jpg',
      './kohako/live2d/compare/kohako-v42-mouth-4.jpg',
    ],
    note: 'v42 は不採用のため v38 を表示します。上段は v38、下段は中間口層の候補、左端は原画です。順に正面、X −30 / +30、Y −20 / +20。開度は 0 / 0.02 / 0.04 / 0.1 / 0.2 / 0.3 / 0.4 / 0.5 / 1。',
  },
  {
    id: 'kohako-v41',
    evaluation: '不採用・比較画像',
    problems: '目素材の生成は参照枚数制限で失敗しました。口の試作は開度 0.04 の二重線が残り、全開時も浅くなりました。',
    images: [
      './kohako/live2d/compare/kohako-v41-eyes-0.jpg',
      './kohako/live2d/compare/kohako-v41-eyes-1.jpg',
      './kohako/live2d/compare/kohako-v41-eyes-2.jpg',
      './kohako/live2d/compare/kohako-v41-eyes-3.jpg',
      './kohako/live2d/compare/kohako-v41-eyes-4.jpg',
      './kohako/live2d/compare/kohako-v41-mouth-0.jpg',
      './kohako/live2d/compare/kohako-v41-mouth-1.jpg',
      './kohako/live2d/compare/kohako-v41-mouth-2.jpg',
      './kohako/live2d/compare/kohako-v41-mouth-3.jpg',
      './kohako/live2d/compare/kohako-v41-mouth-4.jpg',
      './kohako/live2d/compare/kohako-v41-source.jpg',
    ],
    note: 'v41 は不採用のため v38 を表示します。静止比較の上段は v38、下段は口素材を開口メッシュに差し替えた試作、左端は原画です。順に正面、X −30 / +30、Y −20 / +20。素材比較は左から原画、閉口、今回の口、v17 の口です。',
  },
  {
    id: 'kohako-v40',
    evaluation: '不採用・比較画像',
    problems: '切替案は 0.12 で目が消え、羽状化案は開眼時に虹彩周辺の切れ目が生じ、肌の境界も残りました。',
    images: [
      './kohako/live2d/compare/kohako-v40-a-0.jpg',
      './kohako/live2d/compare/kohako-v40-a-1.jpg',
      './kohako/live2d/compare/kohako-v40-a-2.jpg',
      './kohako/live2d/compare/kohako-v40-a-3.jpg',
      './kohako/live2d/compare/kohako-v40-a-4.jpg',
      './kohako/live2d/compare/kohako-v40-b-0.jpg',
      './kohako/live2d/compare/kohako-v40-b-1.jpg',
      './kohako/live2d/compare/kohako-v40-b-2.jpg',
      './kohako/live2d/compare/kohako-v40-b-3.jpg',
      './kohako/live2d/compare/kohako-v40-b-4.jpg',
      './kohako/live2d/compare/kohako-v40-transition.png',
    ],
    note: 'v40 は不採用のため v38 を表示します。各画像は上が v38、下が候補、左端は原画です。A は切替案、B は白目画像の羽状化案。順に正面、左右 ±30、上下 ±20、各列は開度 1 / 0.75 / 0.5 / 0.3 / 0.15 / 0.1 / 0。最後は切替案の 0.1 / 0.11 / 0.12 / 0.13 / 0.15 です。',
  },
  {
    id: 'kohako-v39',
    evaluation: '不採用・比較画像',
    problems:
      '遷移を短くすると二重線は 0.02 に移り、順番に消すと 0.01 で口が消えます。上唇の段差も解消できませんでした。',
    images: [
      './kohako/live2d/compare/kohako-v39-mouth-a.jpg',
      './kohako/live2d/compare/kohako-v39-mouth-b.jpg',
      './kohako/live2d/compare/kohako-v39-mouth-c.jpg',
      './kohako/live2d/compare/kohako-v39-transition.jpg',
    ],
    note: 'v39 の3案は不採用のため比較画像のみ掲載し、v38 を引き続き表示します。各画像の左端は原画、以降は各開度の v38 と候補です。最後の画像 A〜F は開度 0 / 0.005 / 0.01 / 0.015 / 0.02 / 0.03 です。',
  },
  {
    id: 'kohako-v34',
    evaluation: '不採用・比較画像',
    problems:
      '透明部分の色を隣の髪色で埋めても、左肩上の点線は録画で残りました（描画は premultiplied で、白のにじみが原因ではないと判断）。',
    images: ['./kohako/live2d/compare/kohako-v34-left.jpg', './kohako/live2d/compare/kohako-v34-right.jpg'],
    note: 'v34 は不採用のため比較画像のみ掲載し、v30 を引き続き表示します。各画像は上が v30、下が v34 です。',
  },
  {
    id: 'kohako-v33',
    evaluation: '不採用・比較画像',
    problems:
      '後ろ髪・三つ編みの縁に残った白いにじみ（約900画素）を髪色に置き換えました。層単体では外側の白い点列が消えますが、左肩上の点線は録画で残りました。',
    images: ['./kohako/live2d/compare/kohako-v33-left.jpg', './kohako/live2d/compare/kohako-v33-layer.jpg'],
    note: 'v33 は不採用のため比較画像のみ掲載し、v30 を引き続き表示します。録画の画像は上が v30、下が v33、層の画像は左が v30、右が v33 です。',
  },
  {
    id: 'kohako-v32',
    evaluation: '不採用・比較画像',
    problems: '後ろ髪の明るい画素を局所補正しましたが、左肩上の点線は録画で残りました。',
    images: [
      './kohako/live2d/compare/kohako-v32-left.jpg',
      './kohako/live2d/compare/kohako-v32-right.jpg',
      './kohako/live2d/compare/kohako-v32-det.jpg',
    ],
    note: 'v32 は不採用のため比較画像のみ掲載し、v30 を引き続き表示します。各画像は上が v30、下が v32 です。',
  },
  {
    id: 'kohako-v31',
    evaluation: '不採用・比較画像',
    problems: '髪の中の点線が録画で残ったため、低 alpha の孤立画素の除去だけでは解消できませんでした。',
    images: [
      './kohako/live2d/compare/kohako-v31-left.jpg',
      './kohako/live2d/compare/kohako-v31-right.jpg',
      './kohako/live2d/compare/kohako-v31-det.jpg',
    ],
    note: 'v31 は不採用のため比較画像のみ掲載し、v30 を引き続き表示します。各画像は上が v30、下が v31 です。',
  },
  {
    id: 'kohako-v28',
    evaluation: '予備候補は不採用・検証未完',
    problems: '長髪マスクに衣装の暗色部分が混入し、肩に白い縁と衣装の欠けが生じます。補正あり・中間案は未検証です。',
    images: [
      './kohako/live2d/compare/kohako-v28-probe-rest.jpg',
      './kohako/live2d/compare/kohako-v28-probe-layer.jpg',
      './kohako/live2d/compare/kohako-v28-probe-det.jpg',
      './kohako/live2d/compare/kohako-v28-probe-nat.jpg',
    ],
    note: 'v28 の補正なし予備候補は不採用です。完成版ではありません。v27 を引き続き表示します。',
  },
  {
    id: 'kohako-v26',
    evaluation: '不採用・本人確認用',
    problems: '肩線分割を廃止し追従の勾配を試したが、肩以下の残差が大きく、録画でも改善を確認できませんでした。',
    images: [
      './kohako/live2d/compare/kohako-v26-full.jpg',
      './kohako/live2d/compare/kohako-v26-shoulder.jpg',
      './kohako/live2d/compare/kohako-v26-ornament.jpg',
      './kohako/live2d/compare/kohako-v26-sheet.jpg',
      './kohako/live2d/compare/kohako-v26-extra.jpg',
    ],
    note: 'v26 は不採用のためモデルを配布せず、比較資料のみ掲載しています。',
  },
  {
    id: 'kohako-v4',
    evaluation: '消失・担当不採用',
    problems: '生成した衣装下地の桜飾り・金縁が正本と合わず、揺れで縦筋。',
    images: ['./kohako/live2d/compare/kohako-v4-compare-v3.png'],
  },
  {
    id: 'kohako-v7',
    evaluation: '消失・担当不採用',
    problems: '閉眼パッチは消えたが目周りがぼけ、開眼の目尻に白縁。口 0.5/1 に二重線。',
    images: [
      './kohako/live2d/compare/kohako-v7-compare-eyes.png',
      './kohako/live2d/compare/kohako-v7-compare-mouth.png',
      './kohako/live2d/compare/kohako-v7-compare-forehead.png',
    ],
  },
  {
    id: 'kohako-v8',
    evaluation: '消失・担当不採用',
    problems: '閉眼が平坦線と肌ブロック、開眼の目頭に明るい三角、口 0.1〜0.5 に二重線。',
    images: [
      './kohako/live2d/compare/kohako-v8-compare-eyes.png',
      './kohako/live2d/compare/kohako-v8-compare-mouth.png',
    ],
  },
  {
    id: 'kohako-v9',
    evaluation: '消失・担当不採用',
    problems: '閉眼に縦筋とまつ毛の垂れ、口 1.0 で上唇段差、額 Y−30 の縦筋が悪化。',
    images: ['./kohako/live2d/compare/kohako-v9-compare-eyes.png'],
  },
  {
    id: 'kohako-v10',
    evaluation: '消失・担当不採用',
    problems: '開眼の縁は解消。閉眼の上まぶたが平坦な淡色で二重線の断片が残る。',
    images: ['./kohako/live2d/compare/kohako-v10-compare-eyes.png'],
  },
  {
    id: 'kohako-v18',
    evaluation: '担当不採用(画像生成なしの調整案)',
    problems:
      '案a: 閉口/半開きの交差を 0.08〜0.12 に狭めると口 0.1〜0.2 から二重線が出て悪化。閉眼を EyeOpen 0〜0.35 で線形交差すると 0.1〜0.2 で青い目とまつ毛の二重弧。案b: 半開きパッチを広げ縁をぼかすと頬・首元に黒/青の断片。口 1 の上唇は ±1px ずらしでも元位置が最良。いずれも v17 より悪いため v17 のまま。',
    images: [
      './kohako/live2d/compare/kohako-v18a-compare-mouth.jpg',
      './kohako/live2d/compare/kohako-v18a-compare-eyes.jpg',
      './kohako/live2d/compare/kohako-v18b-compare-mouth.jpg',
    ],
    note: 'v18 の調整案は v17 より悪化したため p2lrt は配備していません(最終結果は v17 と同一)。試した案の比較画像を表示します(各画像は 原画 / v17 / 調整案 の順)。',
  },
  {
    id: 'kohako-v19',
    evaluation: '担当評価: 不採用（メッシュ変形試行）',
    problems:
      '半開き層を閉口側で上に移動したが、口 0.2〜0.25 の二重線と口端の断片が残り、強い変形では断片が目立つため v17 に戻しました。口 1 の上唇の段差、目の中間開度の急な切替と肌色境界、v13 と同じ体側に残る髪との継ぎ目が残ります。',
    images: [
      './kohako/live2d/compare/kohako-v19-compare-mouth.jpg',
      './kohako/live2d/compare/kohako-v19-compare-full.jpg',
      './kohako/live2d/compare/kohako-v19-trial1-mouth.jpg',
      './kohako/live2d/compare/kohako-v19-trial2-mouth.jpg',
      './kohako/live2d/compare/kohako-v19-trial3-mouth.jpg',
    ],
    note: '最終 v19 は v17 と同一のため比較画像のみ掲載します。前の2枚は原画 / v17 / 最終 v19、後の3枚は原画 / v17 / 各変形案です。',
  },
  {
    id: 'kohako-v20',
    evaluation: '担当評価: rejected（半開き素材を不採用）',
    problems:
      '生成素材の上唇は閉口線と曲率・口角が一致せず、白い歯状部分もあるため統合を見送りました。v17 の口 0.2〜0.3 の二重線、0.4〜0.5 の口端の断片、口 1 の上唇の段差と目の切替・肌色境界が残ります。髪は v13 と同じく体側に残る髪との継ぎ目が残ります。',
    images: [
      './kohako/live2d/compare/kohako-v20-compare-mouth.jpg',
      './kohako/live2d/compare/kohako-v20-compare-full.jpg',
      './kohako/live2d/compare/kohako-v20-material.jpg',
    ],
    note: '素材は不採用のため最終 v20 は v17 と同一です。比較画像の3列目は v17 と同じ最終状態です。',
  },
  {
    id: 'kohako-v21',
    evaluation: '担当評価: rejected（閉口素材を不採用）',
    problems:
      '新閉口線の曲率と口角が v17 の半開き上唇に一致せず、統合を見送りました。v17 の口 0.2〜0.3 の二重線、0.4〜0.5 の口端の断片、口 1 の上唇の段差と目の切替・肌色境界が残ります。髪は v13 と同じく体側に残る髪との継ぎ目が残ります。',
    images: [
      './kohako/live2d/compare/kohako-v21-compare-mouth.jpg',
      './kohako/live2d/compare/kohako-v21-compare-full.jpg',
      './kohako/live2d/compare/kohako-v21-material.jpg',
    ],
    note: '素材は不採用のため最終 v21 は v17 と同一です。比較画像の3列目は v17 と同じ最終状態です。',
  },
  {
    id: 'kohako-v22',
    evaluation: '担当評価: rejected（上唇画素の流用を不採用）',
    problems:
      '抽出した閉口線が途切れ口角に赤い断片が残り、口 0.2〜0.3 の二重線も解消しません。角度付きの閉口も不自然です。v17 の口端の断片、開口時の上唇の段差、目と肌色の境界、髪の継ぎ目も残ります。',
    images: [
      './kohako/live2d/compare/kohako-v22-compare-mouth.jpg',
      './kohako/live2d/compare/kohako-v22-compare-full.jpg',
    ],
    note: '比較画像の3列目は不採用の試作です。最終 v22 は採用されていません。',
  },
]
