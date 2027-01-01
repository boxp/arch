import { isAbsolute } from 'node:path'
import { parseModelTrial } from './model-trial.js'
import { parseVerifyModels } from './verify-models.js'
export function readConfig(env: NodeJS.ProcessEnv) {
  const team = env.KOHAKO_ACCESS_TEAM_DOMAIN ?? '',
    audience = env.KOHAKO_ACCESS_AUD ?? '',
    ownerEmails = (env.KOHAKO_OWNER_EMAILS ?? '')
      .split(',')
      .map((x) => x.trim().toLowerCase())
      .filter(Boolean)
  const hermesUrl = env.KOHAKO_HERMES_URL,
    hermesKey = env.KOHAKO_HERMES_KEY,
    sttUrl = env.KOHAKO_STT_URL,
    haasUrl = env.KOHAKO_HAAS_URL || undefined,
    ttsUrl = env.KOHAKO_TTS_URL || undefined,
    ttsConcurrency = Number(env.KOHAKO_TTS_CONCURRENCY ?? '1')
  const origin = (x: string, https = false) => {
    try {
      const u = new URL(x)
      return u.origin === x && (https ? u.protocol === 'https:' : ['https:', 'http:'].includes(u.protocol))
    } catch {
      return false
    }
  }
  if (
    team &&
    (!origin(team, true) ||
      !audience ||
      !/^[a-f\d]+$/i.test(audience) ||
      ownerEmails.length !== 1 ||
      !/^[^@\s]+@[^@\s]+$/.test(ownerEmails[0]))
  )
    throw Error('invalid access configuration')
  if ((hermesUrl || hermesKey) && (!hermesUrl || !origin(hermesUrl) || !hermesKey || hermesKey.length < 32))
    throw Error('invalid Hermes configuration')
  if (ttsUrl && !origin(ttsUrl)) throw Error('invalid TTS configuration')
  if (!Number.isInteger(ttsConcurrency) || ttsConcurrency < 1 || ttsConcurrency > 4)
    throw Error('invalid TTS concurrency')
  if (sttUrl && !origin(sttUrl)) throw Error('invalid STT configuration')
  if (haasUrl && (!sttUrl || haasUrl !== 'http://kohako-stt-haas.even-g2-lab.svc.cluster.local:8080'))
    throw Error('invalid Haas configuration')
  const dataDir = env.KOHAKO_DATA_DIR || undefined,
    pushSubject = env.KOHAKO_PUSH_SUBJECT ?? 'https://kohako-home.b0xp.io',
    quietHours = env.KOHAKO_PUSH_QUIET_HOURS ?? '2-9'
  if (dataDir && !isAbsolute(dataDir)) throw Error('invalid data directory')
  // BOXP-1322: 声の候補の試聴ページで配る HTML の SHA-256。未設定ならページは無く、保存済みのファイルも消す。
  const voiceLabSha256 = env.KOHAKO_VOICE_LAB_SHA256 || undefined
  if (voiceLabSha256 && (!dataDir || !/^[a-f\d]{64}$/.test(voiceLabSha256)))
    throw Error('invalid voice lab configuration')
  if (!origin(pushSubject, true) && !/^mailto:[^\s@]+@[^\s@]+$/.test(pushSubject)) throw Error('invalid push subject')
  if (!/^(?:[01]?\d|2[0-3])-(?:[01]?\d|2[0-3])$/.test(quietHours)) throw Error('invalid quiet hours')
  // BOXP-657: 眼鏡の入口（principal g2）。未設定なら無効で、今までと同じ動作。read = 履歴と依頼の読み取りだけ、write = 送信・停止・許可も。
  const g2Mode = env.KOHAKO_G2_MODE || undefined,
    g2Audience = env.KOHAKO_G2_ACCESS_AUD ?? '',
    // 既定値は持たない（眼鏡の Pod 専用の ServiceAccount を lolice で作り、その名前を明示する。default の SA では通さない）。
    g2Username = env.KOHAKO_G2_USERNAME ?? ''
  if (g2Mode !== undefined && g2Mode !== 'read' && g2Mode !== 'write') throw Error('invalid G2 mode')
  // 家用の AUD と同じ値は受け付けない（家の画面用の JWT を眼鏡の入口の証明として流用させない）。
  if (
    g2Mode &&
    (!team ||
      !/^[a-f\d]+$/i.test(g2Audience) ||
      g2Audience.toLowerCase() === audience.toLowerCase() ||
      !/^system:serviceaccount:[a-z0-9-]+:[a-z0-9-]+$/.test(g2Username) ||
      g2Username.endsWith(':default'))
  )
    throw Error('invalid G2 configuration')
  // BOXP-1040 TD-02（CD-10）: Even AI の adapter 用 principal evenai。
  // 承認・停止は家の画面でだけ行うので、家の Access 設定がある時だけ有効にできる。default の SA では通さない。
  // 家の Access 設定がある時、未設定なら lolice の専用 SA を既定にする（lolice で家 BFF の Deployment に env を
  // 足すと単一 replica の Recreate で家 BFF が止まる時間が増えるため。image 更新の入れ替えと同時に有効になる）。
  // 空文字なら無効。既定でも通すのは audience kohako-bff-evenai の token の username がこの SA と一致した時だけ。
  const evenaiUsername = env.KOHAKO_EVENAI_USERNAME ?? (team ? 'system:serviceaccount:even-g2-lab:kohako-evenai' : '')
  if (
    evenaiUsername &&
    (!team ||
      !/^system:serviceaccount:[a-z0-9-]+:[a-z0-9-]+$/.test(evenaiUsername) ||
      evenaiUsername.endsWith(':default'))
  )
    throw Error('invalid Even AI configuration')
  // BOXP-657 段2: 眼鏡発の turn の指示文にだけ添える参照（どちらも任意・未設定なら付けない＝今までと同じ指示文）。
  // KOHAKO_G2_BOARD_CONTEXT=summary で Board 要約、KOHAKO_G2_SHARED_CONTEXT=telegram-dm で本人の Telegram DM の直近（読むだけ）。
  const g2BoardContext = env.KOHAKO_G2_BOARD_CONTEXT || undefined,
    g2SharedContext = env.KOHAKO_G2_SHARED_CONTEXT || undefined,
    g2TelegramUserId = env.KOHAKO_G2_TELEGRAM_USER_ID || undefined
  if (
    (g2BoardContext !== undefined && g2BoardContext !== 'summary') ||
    (g2SharedContext !== undefined && g2SharedContext !== 'telegram-dm') ||
    (g2TelegramUserId !== undefined && !/^\d{1,20}$/.test(g2TelegramUserId)) ||
    // 参照する相手は Owner 本人の Telegram user に固定する（未設定なら共有しない＝起動失敗）。
    (g2SharedContext === 'telegram-dm' && (g2TelegramUserId === undefined || !hermesUrl))
  )
    throw Error('invalid G2 context configuration')
  // BOXP-706: 家の会話だけで別のモデルを回数・期限つきで試す設定（JSON）。未設定なら試行なし。
  const modelTrial = parseModelTrial(env.KOHAKO_MODEL_TRIAL)
  // 保存先が無いと回数と失敗の回数が再起動で消え、上限を超えて指定が続くので、試行を始めない。
  if (modelTrial && !dataDir) throw Error('invalid model trial configuration')
  // BOXP-1218: 検証用会話だけが選べるモデル（provider:model のカンマ区切り）。未設定なら header は 400。
  const verifyModels = parseVerifyModels(env.KOHAKO_VERIFY_MODELS)
  // BOXP-1304: スマホ中継の端末の口。Access の service token の client id（空なら端末の口は閉じる）と、その JWT の audience。
  const phoneRelayClientId = env.KOHAKO_PHONE_RELAY_ACCESS_CLIENT_ID ?? '',
    phoneRelayAudience = env.KOHAKO_PHONE_RELAY_ACCESS_AUD || audience
  if (
    phoneRelayClientId &&
    (!team || !/^[A-Za-z0-9._-]{1,200}$/.test(phoneRelayClientId) || !/^[a-f\d]+$/i.test(phoneRelayAudience))
  )
    throw Error('invalid phone relay configuration')
  // BOXP-1557: 登録した端末の kohako CLI の入口（Access の専用の service token と、その JWT の audience）。3 つとも無ければ閉じたまま。
  const cliDevice = {
    clientId: env.KOHAKO_CLI_DEVICE_ACCESS_CLIENT_ID ?? '',
    clientSecret: env.KOHAKO_CLI_DEVICE_ACCESS_CLIENT_SECRET ?? '',
    audience: env.KOHAKO_CLI_DEVICE_ACCESS_AUD ?? '',
  }
  const cliDeviceSet = Object.values(cliDevice).some(Boolean)
  if (
    cliDeviceSet &&
    (!team ||
      !/^[A-Za-z0-9._-]{1,200}$/.test(cliDevice.clientId) ||
      !/^[A-Za-z0-9._-]{16,200}$/.test(cliDevice.clientSecret) ||
      !/^[a-f\d]+$/i.test(cliDevice.audience) ||
      // 家の画面と同じ入口は受け付けない（本人のログインの証明と混ざらないように）。
      cliDevice.audience.toLowerCase() === audience.toLowerCase())
  )
    throw Error('invalid CLI device configuration')
  // BOXP-1326: 家のコハコが自分から話しかける試行の開始時刻（時差つきの ISO 8601）。未設定なら無効。長さは talk.ts の定数（72 時間）。
  const talkStart = env.KOHAKO_TALK_START_AT || undefined,
    talkStartAt = talkStart === undefined ? undefined : Date.parse(talkStart)
  if (
    talkStart !== undefined &&
    (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})$/.test(talkStart) ||
      !Number.isFinite(talkStartAt) ||
      !dataDir)
  )
    throw Error('invalid talk configuration')
  // BOXP-1568: 頼まれた時刻の声かけの試行の開始時刻（時差つきの ISO 8601）。未設定なら無効。長さは koekake.ts の定数（7 日）。
  const koekakeStart = env.KOHAKO_KOEKAKE_START_AT || undefined,
    koekakeStartAt = koekakeStart === undefined ? undefined : Date.parse(koekakeStart)
  if (
    koekakeStart !== undefined &&
    (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})$/.test(koekakeStart) ||
      !Number.isFinite(koekakeStartAt) ||
      !dataDir)
  )
    throw Error('invalid koekake configuration')
  // BOXP-1403: VRChat の接触の疎通確認で受ける UDP のポート。未設定なら始められない（開くのは本人が始めている間だけ）。
  const vrchatOscPort = env.KOHAKO_VRCHAT_OSC_PORT ? Number(env.KOHAKO_VRCHAT_OSC_PORT) : undefined
  if (
    vrchatOscPort !== undefined &&
    !(Number.isInteger(vrchatOscPort) && vrchatOscPort > 1023 && vrchatOscPort < 65536)
  )
    throw Error('invalid VRChat OSC port')
  const port = Number(env.KOHAKO_BFF_PORT ?? '8787')
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error('invalid port')
  return {
    g2Mode: g2Mode as 'read' | 'write' | undefined,
    g2Audience,
    g2Username,
    evenaiUsername,
    phoneRelayClientId,
    phoneRelayAudience,
    cliDeviceAccess: cliDeviceSet ? cliDevice : undefined,
    g2BoardContext: g2BoardContext === 'summary',
    g2SharedContext: g2SharedContext === 'telegram-dm',
    g2TelegramUserId,
    modelTrial,
    verifyModels,
    dataDir,
    voiceLabSha256,
    pushSubject,
    quietHours,
    pushMinimal: env.KOHAKO_PUSH_CONTENT === 'minimal',
    notifierEnabled: env.KOHAKO_NOTIFIER_ENABLED === 'true',
    notifierUsername: env.KOHAKO_NOTIFIER_USERNAME ?? 'system:serviceaccount:codex-workspace:codex-workspace',
    // BOXP-944 CD-03: Crystal701 のひとこと専用の入口。audience kohako-bff-telop の SA token だけを通す（既定は無効）。
    telopEnabled: env.KOHAKO_TELOP_ENABLED === 'true',
    telopUsername: env.KOHAKO_TELOP_USERNAME ?? 'system:serviceaccount:codex-workspace:codex-workspace',
    vrchatOscPort,
    talkStartAt,
    koekakeStartAt,
    // 中継 kohako-talk-relay の token（audience kohako-bff-talk）だけを通す。
    talkUsername: env.KOHAKO_TALK_USERNAME ?? 'system:serviceaccount:codex-workspace:codex-workspace',
    quotaUrl:
      env.KOHAKO_STATUS_QUOTA_URL ??
      'http://codex-workspace-ai-ops-metrics.codex-workspace.svc.cluster.local:9464/metrics',
    boardUrl:
      env.KOHAKO_STATUS_BOARD_URL ??
      'http://codex-task-board-kohako.codex-workspace.svc.cluster.local:8090/api/kohako/board',
    // BOXP-982: 盤・票の Markdown の読み取り口（{base}/board・{base}/tickets/BOXP-N）。未設定なら盤は 503。
    kanbanBase: env.KOHAKO_KANBAN_BASE_URL ?? '',
    // 段 2a: runner の適用口（POST /apply）と Bearer token。両方ある時だけ並べ替え・メモを開く。
    kanbanApplyUrl: env.KOHAKO_KANBAN_APPLY_URL ?? '',
    kanbanApplyToken: env.KOHAKO_KANBAN_APPLY_TOKEN ?? '',
    // BOXP-1017 段 2: 通常ノートの読み取り口（BFF から {base}/notes?path= へ直接。家の画面から BFF へは POST の本文でパスを渡す）。盤とは別の設定で、未設定ならノートは 503 note_disabled。
    noteBase: env.KOHAKO_NOTE_BASE_URL ?? '',
    // BOXP-1046: ノートの相談。'1' の時だけ有効（既定は無効）。本人はノートの読み取り口もある時だけ使える。
    noteChat: env.KOHAKO_NOTE_CHAT === '1',
    team,
    audience,
    ownerEmails,
    hermesUrl,
    hermesKey,
    sttUrl,
    haasUrl,
    ttsUrl,
    ttsConcurrency,
    port,
    host: env.KOHAKO_BFF_HOST ?? '0.0.0.0',
    verifierEnabled: env.KOHAKO_VERIFIER_ENABLED === 'true',
    verifierUsername: env.KOHAKO_VERIFIER_USERNAME ?? 'system:serviceaccount:codex-workspace:codex-workspace',
    allowedToolsets: (env.KOHAKO_HERMES_TOOLSETS ?? '')
      .split(',')
      .map((x) => x.trim())
      .filter(Boolean),
  }
}
