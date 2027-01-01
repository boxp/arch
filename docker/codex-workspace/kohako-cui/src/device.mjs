// 登録した端末（BOXP-1557）。鍵のファイル 1 つと、要求への署名。CLI が端末に書く物はこのファイルだけ。
// 決まりは vault Projects/is01/kohako-cui-trusted-device.md、順序の性質は tests/codex-workspace/tla-kohako-cui-model/KohakoCliDevice.tla。
import { createHash, createPrivateKey, createPublicKey, generateKeyPairSync, randomBytes, sign } from 'node:crypto'
import nodeFs from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join } from 'node:path'

export function deviceFile({ env = process.env, platform = process.platform, home = homedir() } = {}) {
  const base = platform === 'win32' ? env.LOCALAPPDATA || join(home, 'AppData', 'Local') : env.XDG_STATE_HOME?.startsWith('/') ? env.XDG_STATE_HOME : join(home, '.local', 'state')
  return join(base, 'kohako', 'device.json')
}

/** 署名する文。家の BFF と同じ約束（apps/kohako-studio/bff/contract/cli-device-v1.json）。 */
export const signedText = (method, path, time, nonce, body) => [method, path, time, nonce, createHash('sha256').update(body).digest('hex')].join('\n')

/** これより古い書きかけは、途中で落ちた kohako の残り物とみなす（登録の通信は 1 分以内に終わるか、時間切れになる）。 */
const STALE_MS = 2 * 60_000

const isText = (v) => typeof v === 'string' && v !== ''
const FAILED = {
  too_many: '登録できるのは 5 台までです。家の画面の 設定 →「登録した端末」で、使わない端末を失効してください。',
  cli_devices_disabled: 'この家では、まだ登録できません。',
  invalid: 'この名前は使えません（32 文字まで）。',
}

export function createDevice({ origin, file = deviceFile(), fs = nodeFs, now = Date.now, uid = process.getuid?.(), onGone = () => {} }) {
  /** 今の登録 {id, name, key, access}。鍵はここの外へ出さない。 */
  let saved = null
  /** 登録の途中の鍵。応答が届かなかった時に、同じ鍵で頼み直すために持つ。 */
  let asking = null
  // 家の起動の印と、家との時刻の差。初めの要求で家が教える。
  let epoch = '', offset = 0
  let expiresAt = null, problem = null
  /** 書きかけ。登録の途中の印も兼ねる。 */
  const temp = `${file}.new`
  /** やめた登録の番号。鍵のファイルを消せなくても、二度と使わない。 */
  const gone = new Set()

  // Windows は権限の数字が無いので、利用者ごとのフォルダの決まりに任せる。
  const onlyMine = (stat) => stat.isFile() && (uid === undefined || (stat.uid === uid && (stat.mode & 0o077) === 0))

  /** 鍵のファイルを読む。無い・使えない時は null（使えない理由は problem）。 */
  function read() {
    problem = null
    let fd
    try {
      fd = fs.openSync(file, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW ?? 0))
    } catch (e) {
      if (e.code !== 'ENOENT') problem = 'open'
      return null
    }
    try {
      if (!onlyMine(fs.fstatSync(fd))) {
        problem = 'open'
        return null
      }
      const { id, name, key, access, origin: home } = JSON.parse(fs.readFileSync(fd, 'utf8'))
      if (home !== origin) {
        problem = 'other'
        return null
      }
      if (![id, name, access.id, access.secret].every(isText)) throw new Error('形が違う')
      return { id, name, access, key: createPrivateKey({ key: Buffer.from(key, 'base64url'), format: 'der', type: 'pkcs8' }) }
    } catch {
      problem = 'broken'
      return null
    } finally {
      fs.closeSync(fd)
    }
  }

  /**
   * 書く場所を先に取る。名前は 1 つだけなので、同じ端末のほかの kohako と同時には登録しない（取られていれば null）。
   * 自分だけが読める形で置けなければ例外。
   */
  function reserve() {
    fs.mkdirSync(dirname(file), { recursive: true, mode: 0o700 })
    // ほかの人も書けるフォルダでは、鍵を消されたり替えられたりする。別の場所を指すリンクかもしれないので、権限は直さない。
    const folder = fs.statSync(dirname(file))
    if (uid !== undefined && (folder.uid !== uid || folder.mode & 0o022)) throw new Error('ほかの人も書ける')
    const create = () => {
      try {
        return fs.openSync(temp, 'wx', 0o600)
      } catch (e) {
        if (e.code !== 'EEXIST') throw e
      }
    }
    let fd = create()
    if (fd === undefined) {
      if (Math.abs(now() - fs.statSync(temp, { throwIfNoEntry: false })?.mtimeMs) < STALE_MS) return null
      fs.rmSync(temp, { force: true })
      fd = create()
      if (fd === undefined) return null
    }
    const { ino } = fs.fstatSync(fd)
    /** 古い書きかけとみなされて、ほかの kohako の物に替わっていないか。閉じる前に見る。 */
    const mine = () => fs.statSync(temp, { throwIfNoEntry: false })?.ino === ino
    let open = true
    const close = () => {
      if (open) fs.closeSync(fd)
      open = false
    }
    /** 消せなければ false。後片付けの失敗で、登録の取り消しや案内を止めない。 */
    const discard = () => {
      try {
        const left = mine()
        close()
        if (left) fs.rmSync(temp)
        return true
      } catch {
        return false
      }
    }
    if (!onlyMine(fs.fstatSync(fd))) {
      discard()
      throw new Error('ほかの人も読める')
    }
    return {
      temp,
      discard,
      /**
       * 書き終えてから名前を替えるので、途中で電源が切れても半端な鍵は残らない。
       * still（まだ替えてよいか）は、書き終えた後に見る。登録を消す側は書きかけも消すので、見た直後に消されたら、名前を替えられずに終わる。
       */
      commit({ id, name, key, access }, still) {
        fs.writeFileSync(fd, JSON.stringify({ origin, id, name, key: key.export({ format: 'der', type: 'pkcs8' }).toString('base64url'), access }))
        fs.fsyncSync(fd)
        if (!mine() || !still()) throw new Error('ほかの kohako が取った')
        close()
        fs.renameSync(temp, file)
      },
    }
  }

  function load() {
    const found = read()
    saved = found && !gone.has(found.id) ? found : null
    return found
  }
  /** この登録をやめる。ほかの kohako が登録し直していたら、その鍵は消さずに替える。 */
  function drop(id) {
    gone.add(id)
    expiresAt = null
    try {
      if (load()?.id === id) fs.rmSync(file, { force: true })
      if (halfWritten(id)) fs.rmSync(temp, { force: true })
    } catch {
      // 消せなくても、この登録はもう使わない。残った場所は left() で伝える。
    }
  }
  /** この登録が消されたか、ほかの kohako の登録に替わったか。ファイルはあるが使えない時は、そうとは言えない。 */
  function replaced(id) {
    const found = read()
    return gone.has(id) || (found ? found.id !== id : problem !== 'open' && problem !== 'broken')
  }
  /** 今のファイルの登録へ替えて、もう一度確かめてもらう。 */
  function changed(left = '') {
    load()
    expiresAt = null
    return { ok: false, message: (saved ? 'ほかの kohako が登録し直していました。もう一度 Enter で、今の登録の期限を延ばします。' : 'この端末の登録が消されていました。もう一度 Enter で、新しく登録します。') + left }
  }
  /** 書きかけに、この登録の鍵があるか（延ばす途中で電源が切れた時など）。見られない時は、あるとみなす。 */
  function halfWritten(id) {
    try {
      return fs.readFileSync(temp, 'utf8').includes(`"id":"${id}"`)
    } catch (e) {
      return e.code !== 'ENOENT'
    }
  }
  /** この登録の鍵が残っている場所。どこにも無いと確かめられた時だけ ''。 */
  function left(id) {
    try {
      if (fs.lstatSync(file, { throwIfNoEntry: false })) return file
    } catch {
      return file
    }
    return halfWritten(id) ? temp : ''
  }

  const device = {
    file,
    get ready() {
      return !!saved
    },
    get id() {
      return saved?.id
    },
    get name() {
      return saved?.name
    },
    get expiresAt() {
      return expiresAt
    },
    /** ファイルはあったが使わなかった理由: 'open'（ほかの人も読める）| 'broken' | 'other'（別の家の鍵） */
    get problem() {
      return problem
    },
    load,
    /** 要求 1 つ分の URL と見出し。番号は毎回新しい。 */
    sign(method, path, body = '') {
      const url = new URL(path, `${origin}/kohako/cli-device/api/v1/`)
      const time = String(Math.round(now() + offset)), nonce = `${epoch}.${randomBytes(12).toString('base64url')}`
      const signature = sign('sha256', Buffer.from(signedText(method, url.pathname + url.search, time, nonce, body)), saved.key)
      return {
        id: saved.id,
        url: url.href,
        headers: {
          'cf-access-client-id': saved.access.id,
          'cf-access-client-secret': saved.access.secret,
          'x-kohako-device': saved.id,
          'x-kohako-device-time': time,
          'x-kohako-device-nonce': nonce,
          'x-kohako-device-signature': signature.toString('base64url'),
        },
      }
    },
    /** 家が「時刻か番号が合わない」と答えた時に、家の値へ合わせる。 */
    sync(home) {
      if (Number.isFinite(home.now)) offset = home.now - now()
      if (/^[0-9a-f]{16}$/.test(home.epoch)) epoch = home.epoch
    },
    /** 家が「この登録は無い」と答えた（失効・期限切れ）。onGone には、消せなかった鍵の場所を渡す（消せたら ''）。 */
    refused(id) {
      if (saved?.id !== id) return
      drop(id)
      if (!saved) onGone(left(id))
    },
    /** 期限を家に聞く。待つ間に登録を延ばした・替えた時の答えは使わない。 */
    async look(api) {
      const asked = saved
      const { status, body } = await api.me()
      if (saved === asked && status === 200 && body.device) expiresAt = Date.parse(body.device.expiresAt) || null
    },
    /** 登録する・延ばす。{ok, message}。 */
    async enroll(api, name) {
      let place
      try {
        place = reserve()
      } catch {
        return { ok: false, message: 'ここには、鍵をあなただけが読める形で置けません。登録していません。' }
      }
      if (!place) return { ok: false, message: 'ほかの kohako が登録の途中です。少し待ってから、もう一度 Enter を押してください。' }
      // 待つ間に、ほかの kohako が登録を済ませたり、消したりしていることがある。
      if (!saved) load()
      else if (replaced(saved.id)) {
        place.discard()
        return changed()
      }
      if (problem === 'other') {
        place.discard()
        return { ok: false, message: `別の家の登録の鍵があるので、登録していません。要らなければ手で消してください: ${file}` }
      }
      const renew = saved
      if (!renew) asking ??= generateKeyPairSync('ec', { namedCurve: 'P-256' }).privateKey
      const key = renew?.key ?? asking
      const publicKey = createPublicKey(key).export({ format: 'der', type: 'spki' }).toString('base64url')
      const { status, body } = await api.enroll({ name: renew?.name ?? name, publicKey, ...(renew ? { renew: renew.id } : {}) })
      if (status !== 200 && status !== 201) {
        place.discard()
        if (renew && body.error === 'unknown_device') {
          // もう消えていた。前の鍵は捨てる（登録し直すと、抜き取られた写しも生き返る）。登録し直すかは、本人が決める。
          if (saved?.id === renew.id) drop(renew.id)
          const kept = saved ? '' : left(renew.id)
          return changed(kept && ` 鍵のファイルを消せませんでした。手で消してください: ${kept}`)
        }
        return { ok: false, message: FAILED[body.error] ?? '登録が届いたか分かりません。もう一度 Enter で続けられます（2 台にはなりません）。' }
      }
      const next = { id: body.id, name: body.name, key, access: body.access }
      try {
        place.commit(next, () => !renew || !replaced(renew.id))
      } catch {
        const left = place.discard() ? '' : `書きかけの鍵を消せませんでした。手で消してください: ${place.temp}`
        if (renew) {
          if (replaced(renew.id)) return changed(left)
          // 前の鍵のファイルが、そのまま使える。
          return { ok: false, message: `期限は延びましたが、鍵のファイルを書き直せませんでした。${left}` }
        }
        const undone = (await api.revoke(body.id)).status === 200
        asking = null
        return { ok: false, message: `鍵のファイルを書けないので、登録できませんでした。${undone ? '' : `家の画面の 設定 →「登録した端末」で「${body.name}」を失効してください。`}${left}` }
      }
      saved = next
      asking = null
      problem = null
      expiresAt = Date.parse(body.expiresAt) || null
      return { ok: true, message: renew ? '登録の期限を延ばしました。' : `「${next.name}」として登録しました。次からは QR なしで開けます。` }
    },
    /**
     * この端末の側で、今の登録を消す。told: 家が、登録を消したか、もう無いと答えた。left: 消せなかった鍵の場所（消せたら ''）。
     * 待つ間にほかの kohako が登録し直していたら、その登録は残る（ready のまま）。
     */
    async remove(api) {
      const { id } = saved
      const { status, body } = await api.revoke(id)
      // 待つ間に、ほかの要求への答えで手放していることがある。その後でほかの kohako が登録し直していれば、そちらへ替える。
      if (!saved || saved.id === id) drop(id)
      // 断られただけでは、家が失効を保存できていないことがある。家がこの機能を止めている時の 404 も同じ。
      return { told: status === 200 || body.error === 'unknown_device', left: left(id) }
    },
  }
  device.load()
  return device
}
