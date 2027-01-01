import { createFilesReader } from './files.js'
import { createMediaReader } from './media.js'
import { createPdfReader } from './pdf.js'
import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { readConfig } from './config.js'
import { createJwksProvider } from './jwks.js'
import { createAuth } from './auth.js'
import { createHermes } from './hermes.js'
import { createModelTrial } from './model-trial.js'
import { createKanban, createKanbanApply } from './kanban.js'
import { createNotes, syntheticNote } from './notes.js'
import { createNoteChat } from './note-chat.js'
import { createStatus } from './status.js'
import { createPush } from './push.js'
import { createDeviceTrial } from './device-trial.js'
import { createPhoneRelay } from './phone-relay.js'
import { createCliDevices } from './cli-devices.js'
import { createShutdown } from './shutdown.js'
import { atomic, load } from './storage.js'
import { join } from 'node:path'
import { createNotifications } from './notifications.js'
import { createGeocoder } from './geocode.js'
import { createConversation } from './conversation.js'
import { verifyModelTag } from './verify-models.js'
import { createGateLedger, openLedger } from './gate-ledger.js'
import { createAttachments } from './attachments.js'
import { createTts } from './tts.js'
import { createApp } from './app.js'
import { createTalk } from './talk.js'
import { createKoekake } from './koekake/koekake.js'
import { createVrchatRoom } from './vrchat-room.js'
import { createAvatarFiles } from './avatar-files.js'
import { createVoiceLab, VOICE_G_SHA256 } from './voice-lab.js'
import { createLocationStore, fileText } from './location-share.js'
import { createBoardSummary, createG2Reference, createSharedContext } from './g2-context.js'
const config = readConfig(process.env)
const jwks = createJwksProvider({
  url: `${config.team}/cdn-cgi/access/certs`,
  fetch,
  now: Date.now,
  onError: (reason) => console.warn(`access keys refresh failed: ${reason}`),
})
// BOXP-1422: 控えの期限（10 分）が来る前に裏で取り直す。
void jwks.maintain()
setInterval(() => void jwks.maintain(), 10_000).unref()
const authenticate = createAuth({
  jwks,
  issuer: config.team,
  audience: config.audience,
  ownerEmails: config.ownerEmails,
  verifierEnabled: config.verifierEnabled,
  verifierUsername: config.verifierUsername,
  notifierEnabled: config.notifierEnabled,
  notifierUsername: config.notifierUsername,
  telopEnabled: config.telopEnabled,
  telopUsername: config.telopUsername,
  g2Enabled: !!config.g2Mode,
  g2Username: config.g2Username,
  g2Audience: config.g2Audience,
  evenaiUsername: config.evenaiUsername,
  talkEnabled: config.talkStartAt !== undefined,
  talkUsername: config.talkUsername,
  now: Date.now,
})
const hermes =
  config.hermesUrl && config.hermesKey
    ? createHermes({ url: config.hermesUrl, key: config.hermesKey, fetch, allowedToolsets: config.allowedToolsets })
    : undefined
// BOXP-657 段2: 眼鏡発の turn の指示文にだけ添える参照。env で明示した時だけ作る（既定は付けない）。
const g2Reference =
  config.g2Mode && (config.g2BoardContext || config.g2SharedContext)
    ? createG2Reference({
        board: config.g2BoardContext ? createBoardSummary({ url: config.boardUrl, fetch, now: Date.now }) : undefined,
        shared:
          hermes && config.g2SharedContext && config.g2TelegramUserId
            ? createSharedContext({ hermes, userId: config.g2TelegramUserId, now: Date.now })
            : undefined,
        now: Date.now,
      })
    : undefined
const push = config.dataDir
  ? await createPush(config.dataDir, {
      subject: config.pushSubject,
      quietHours: config.quietHours,
      minimal: config.pushMinimal,
    })
  : undefined
const notifications = config.dataDir && push ? await createNotifications(config.dataDir, push.send) : undefined
// BOXP-752: 端末へ 1 タップで地図を開く試験。家の Push と同じ購読に送る。
const deviceTrialPath = config.dataDir ? join(config.dataDir, 'device-trial.json') : undefined
const deviceTrial =
  deviceTrialPath && push
    ? await createDeviceTrial({
        store: { load: () => load<unknown>(deviceTrialPath, undefined), save: (v) => atomic(deviceTrialPath, v) },
        now: Date.now,
        send: push.sendDevice,
      })
    : undefined
// BOXP-1304: スマホ中継の依頼箱（保存先がある時だけ）。30 秒ごとの見回りで期限切れと「5 分で消す」を進める。
const phoneRelayPath = config.dataDir ? join(config.dataDir, 'phone-relay.json') : undefined
const phoneRelay = phoneRelayPath
  ? await createPhoneRelay({
      store: { load: () => load<unknown>(phoneRelayPath, undefined), save: (v) => atomic(phoneRelayPath, v) },
      now: Date.now,
      sweepMs: 30_000,
    })
  : undefined
// BOXP-1557: 登録した端末の登録簿。入口の設定がある時だけ開く。
const cliDevicesPath = config.dataDir && config.cliDeviceAccess ? join(config.dataDir, 'cli-devices.json') : undefined
const cliDevices = cliDevicesPath
  ? await createCliDevices({
      store: { load: () => load<unknown>(cliDevicesPath, undefined), save: (v) => atomic(cliDevicesPath, v) },
      now: Date.now,
    })
  : undefined
const geocode = createGeocoder({ fetcher: fetch })
// BOXP-706: 家の会話（owner）にだけ渡す。検証用の会話には渡さない。
const modelTrial =
  hermes && config.modelTrial && config.dataDir
    ? createModelTrial({ config: config.modelTrial, now: Date.now, store: config.dataDir })
    : undefined
await modelTrial?.restore()
// BOXP-1074 決まり 7: 会話をまたぐ一度だけ許可の排他と Even の受付が見る台帳（会話の記録とは別の保存ファイル 1 つ）。
const ledger = hermes ? createGateLedger({ store: config.dataDir, now: Date.now, hermes }) : undefined
// 台帳が無い・壊れている時の変換は、会話を戻す（件数で切る・掃除する）前に、保存ファイルの全件と通知の記録から行う。
if (ledger) await openLedger(ledger, { store: config.dataDir, now: Date.now, replies: notifications?.replyRuns })
const conversations = hermes
  ? {
      owner: createConversation({
        now: Date.now,
        hermes,
        prefix: 'kohako-web',
        store: config.dataDir,
        geocode,
        modelTrial,
        recover: true,
        // BOXP-1074: 分ける前に家の会話へ入った Even 発の依頼は追跡だけ続け、家の送信待ち・進行中には数えない。
        ignoreOrigin: 'evenai',
        ledger,
        telopIsolation: true,
      }),
      verifier: createConversation({ now: Date.now, hermes, prefix: 'kohako-verify', store: config.dataDir, geocode }),
      // BOXP-1074: Even AI 専用の会話（session kohako-web-evenai-<開始時刻>）。家の通常会話・送信待ち・履歴と分ける。
      evenai: createConversation({ now: Date.now, hermes, prefix: 'kohako-web-evenai', store: config.dataDir, ledger }),
      // BOXP-1218: 検証用のモデル別の会話（session kohako-verify-<開始時刻>m<n>、保存も別）。設定が無ければ空。
      verifierModels: new Map(
        config.verifyModels.map((route, i) => [
          route.model,
          createConversation({
            now: Date.now,
            hermes,
            prefix: 'kohako-verify',
            store: config.dataDir,
            geocode,
            route,
            sessionTag: verifyModelTag(i),
          }),
        ]),
      ),
    }
  : undefined
await Promise.all([
  conversations?.owner.restore(),
  conversations?.verifier.restore(),
  conversations?.evenai.restore(),
  ...[...(conversations?.verifierModels.values() ?? [])].map((c) => c.restore()),
])
// BOXP-1326: 家のコハコが自分から話しかける試行。開始の設定が無くても、控えの 30 日削除と「話しかけないで」は続ける。
const talkPath = config.dataDir ? join(config.dataDir, 'talk.json') : undefined
const talk =
  talkPath && conversations
    ? await createTalk({
        store: {
          // 無ければ初回。読めない時は null（talk.ts が止まった状態から始める）。
          load: () =>
            readFile(talkPath, 'utf8').then(
              (s) => {
                try {
                  return JSON.parse(s) as unknown
                } catch {
                  return null
                }
              },
              (e: NodeJS.ErrnoException) => (e.code === 'ENOENT' ? undefined : null),
            ),
          save: (v) => atomic(talkPath, v),
        },
        now: Date.now,
        startAt: config.talkStartAt,
        source: conversations.owner.talkSource,
        lastUse: () => Math.max(conversations.owner.lastUse, conversations.evenai.lastUse),
        busy: () => conversations.owner.busy() || conversations.evenai.busy(),
        notices: () =>
          (notifications?.list().items ?? [])
            .filter((i) => Date.now() - Date.parse(i.receivedAt) < 86_400_000)
            .map((i) => `${i.title}\n${i.body}`),
      })
    : undefined
// BOXP-1568: 頼まれた時刻の声かけの試行。開始の設定が無くても、残っている約束を消すために作る。
const koekakePath = config.dataDir ? join(config.dataDir, 'koekake.json') : undefined
const koekake =
  koekakePath && conversations
    ? await createKoekake({
        store: {
          // 無ければ初回。読めない時は null（koekake.ts が止まった状態から始める）。
          load: () =>
            readFile(koekakePath, 'utf8').then(
              (s) => {
                try {
                  return JSON.parse(s) as unknown
                } catch {
                  return null
                }
              },
              (e: NodeJS.ErrnoException) => (e.code === 'ENOENT' ? undefined : null),
            ),
          save: (v) => atomic(koekakePath, v),
        },
        now: Date.now,
        startAt: config.koekakeStartAt,
        busy: () => conversations.owner.busy() || conversations.evenai.busy(),
        notices: () =>
          (notifications?.list().items ?? []).map((i) => ({
            at: Date.parse(i.receivedAt),
            text: `${i.title}\n${i.body}`,
            ...(i.source === 'hermes-cron' ? { job: i.jobId ?? '' } : {}),
          })),
        reply: (id) => {
          const e = conversations.owner.get(id)
          return !e || e.status === 'pending' ? undefined : (e.reply?.text ?? null)
        },
      })
    : undefined
// 会話が追っている依頼は会話が終了を確かめる。それ以外の台帳の行（結果不明・旧版から変換・通知返信）は台帳が裏で照会する。
ledger?.track(
  ({ conv, requestId }) =>
    (conv === 'kohako-web'
      ? conversations?.owner
      : conv === 'kohako-web-evenai'
        ? conversations?.evenai
        : undefined
    )?.get(requestId)?.status === 'pending',
)
ledger?.probe()
// BOXP-1198: 「最後に分かっている位置」（本人用・検証用）。家の BFF の保存領域にだけ置く（vault・git・バックアップの外）。
const locationStore = (slot: 'owner' | 'verifier') =>
  config.dataDir
    ? createLocationStore({
        slot,
        file: fileText(join(config.dataDir, 'location', `${slot}.json`)),
        now: Date.now,
        push: hermes ? (body) => hermes.location(body) : undefined,
      })
    : undefined
const location = { owner: await locationStore('owner'), verifier: await locationStore('verifier') }
void location.owner?.sync()
void location.verifier?.sync()
const notes = createNotes({ base: config.noteBase, fetch, now: Date.now })
// BOXP-1046: ノートの相談。いつもの会話とは別の session（kohako-note-…）・別の数え方。やりとりはメモリにだけ置く。
const noteChat =
  hermes && config.noteChat
    ? {
        owner: notes
          ? createNoteChat({ hermes, readNote: notes.note, now: Date.now, prefix: 'kohako-note' })
          : undefined,
        verifier: createNoteChat({
          hermes,
          now: Date.now,
          prefix: 'kohako-verify-note',
          readNote: async (path) => {
            const note = syntheticNote(path)
            return note
              ? { state: 'ok' as const, fetchedAt: new Date().toISOString(), note }
              : { state: 'not_found' as const }
          },
        }),
      }
    : undefined
// BOXP-1403: VRChat の部屋の試用。何も保存しない（再起動で全部 OFF）。
const vrchatRoom = createVrchatRoom({ port: config.vrchatOscPort, now: Date.now })
const server = createServer(
  createApp({
    attachments: createAttachments(config.dataDir),
    ...(config.hermesKey ? { attachmentReadKey: config.hermesKey, phoneRelayHermesKey: config.hermesKey } : {}),
    authenticate,
    g2Mode: config.g2Mode,
    g2Reference,
    hermes,
    conversations,
    ledger,
    push,
    notifications,
    deviceTrial,
    phoneRelay,
    phoneRelayAccess: {
      jwks,
      issuer: config.team,
      audience: config.phoneRelayAudience,
      clientId: config.phoneRelayClientId,
    },
    cliDevices,
    ...(config.cliDeviceAccess ? { cliDeviceAccess: { jwks, issuer: config.team, ...config.cliDeviceAccess } } : {}),
    telop: config.telopEnabled,
    talk,
    koekake,
    vrchatRoom,
    location,
    kanban: createKanban({ base: config.kanbanBase, fetch, now: Date.now }),
    kanbanApply: createKanbanApply({ url: config.kanbanApplyUrl, token: config.kanbanApplyToken, fetch }),
    notes,
    pdf: createPdfReader({ base: config.noteBase, fetch }),
    media: createMediaReader({ base: config.noteBase, fetch }),
    files: createFilesReader({ base: config.noteBase, fetch }),
    noteChat,
    // 試聴ページの保存領域が使えなくても、家の起動は止めない（ページは 404）。
    voiceG: await createVoiceLab(config.dataDir, VOICE_G_SHA256, 'voice-g').catch((e: NodeJS.ErrnoException) => {
      console.error(`kohako voice G disabled: ${e.code ?? e.name}`)
      return undefined
    }),
    avatar: await createAvatarFiles(config.dataDir).catch((e: NodeJS.ErrnoException) => {
      console.error(`kohako avatar files disabled: ${e.code ?? e.name}`)
      return undefined
    }),
    voiceLab: await createVoiceLab(config.dataDir, config.voiceLabSha256).catch((e: NodeJS.ErrnoException) => {
      console.error(`kohako voice lab disabled: ${e.code ?? e.name}`)
      return undefined
    }),
    status: createStatus({ fetch, now: Date.now, quotaUrl: config.quotaUrl, boardUrl: config.boardUrl }),
    sttUrl: config.sttUrl,
    haasUrl: config.haasUrl,
    tts: config.ttsUrl
      ? createTts({ url: config.ttsUrl, fetcher: fetch, now: Date.now, concurrency: config.ttsConcurrency })
      : undefined,
  }),
)
server.listen(config.port, config.host)
const shutdown = createShutdown({
  server,
  drain: () => {
    console.log('kohako bff shutting down')
    vrchatRoom.stop()
    phoneRelay?.drain()
  },
  flush: [
    () => deviceTrial?.flush(),
    () => phoneRelay?.flush(),
    () => cliDevices?.flush(),
    () => talk?.flush(),
    () => koekake?.flush(),
    () => notifications?.flush(),
    () => conversations?.owner.flush(),
    () => conversations?.verifier.flush(),
    // BOXP-1074: Even 専用の会話と台帳も保存を待ってから終える。
    () => conversations?.evenai.flush(),
    ...[...(conversations?.verifierModels.values() ?? [])].map((c) => () => c.flush()),
    () => ledger?.flush(),
  ],
  // 保存の間に出た送信の控えまで書き出す。
  flushLast: () => push?.flush(),
  exit: () => process.exit(0),
  onError: (message) => console.error(`kohako bff: ${message}`),
})
process.on('SIGTERM', shutdown)
process.on('SIGINT', shutdown)
