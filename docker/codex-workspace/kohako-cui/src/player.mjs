// 音を端末の再生コマンドへ流す。音はパイプで渡し、ファイルに書かない。
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { readFileSync } from 'node:fs'

const PROBE_MS = 8000

/** 16 bit モノラルの WAV。 */
export function wav(pcm, rate) {
  const head = Buffer.alloc(44)
  head.write('RIFF', 0, 'latin1')
  head.writeUInt32LE(36 + pcm.length, 4)
  head.write('WAVEfmt ', 8, 'latin1')
  head.writeUInt32LE(16, 16)
  head.writeUInt16LE(1, 20)
  head.writeUInt16LE(1, 22)
  head.writeUInt32LE(rate, 24)
  head.writeUInt32LE(rate * 2, 28)
  head.writeUInt16LE(2, 32)
  head.writeUInt16LE(16, 34)
  head.write('data', 36, 'latin1')
  head.writeUInt32LE(pcm.length, 40)
  return Buffer.concat([head, pcm])
}

// Windows に標準である再生の仕組みを使う。[長さ 4 バイト][WAV] の列を読み、長さ 0 で「鳴らし終えたら終わる」、入力が閉じたらすぐ止まる。
// WSL から起動した時は命令を止めても Windows 側が残ることがあるので、止める合図は入力を閉じることで伝える。
export const POWERSHELL = `
$ErrorActionPreference='Stop'
$in=[Console]::OpenStandardInput();$b=New-Object byte[] 65536;$a=New-Object IO.MemoryStream
$need=4;$head=$true;$q=New-Object Collections.Queue;$done=$false;$until=[DateTime]::UtcNow
$t=$in.ReadAsync($b,0,4)
while($true){
  if($t.IsCompleted){
    $n=$t.Result
    if($n -le 0 -or $done){exit 3}
    $a.Write($b,0,$n);$need-=$n
    if($need -eq 0){
      $d=$a.ToArray();$a.SetLength(0)
      if($head){$need=[BitConverter]::ToInt32($d,0);if($need -eq 0){$done=$true;$need=1}else{$head=$false}}
      else{$q.Enqueue($d);$need=4;$head=$true}
    }
    $t=$in.ReadAsync($b,0,[Math]::Min($need,65536))
    continue
  }
  if([DateTime]::UtcNow -ge $until){
    if($q.Count){
      $d=$q.Dequeue()
      $p=New-Object Media.SoundPlayer (New-Object IO.MemoryStream (,$d))
      $p.Load();$p.Play()
      $until=[DateTime]::UtcNow.AddSeconds(($d.Length-44)/[BitConverter]::ToInt32($d,28))
    }elseif($done){exit 0}
  }
  Start-Sleep -Milliseconds 10
}`
const frame = (data) => {
  const head = Buffer.alloc(4)
  head.writeInt32LE(data.length)
  return Buffer.concat([head, data])
}

const raw = (command, args) => ({ command, args, data: (pcm) => pcm })
const powershell = {
  command: 'powershell.exe',
  args: () => ['-NoProfile', '-NonInteractive', '-EncodedCommand', Buffer.from(POWERSHELL, 'utf16le').toString('base64')],
  data: (pcm, rate) => frame(wav(pcm, rate)),
  last: Buffer.alloc(4),
}
const PAPLAY = raw('paplay', (r) => ['--raw', '--format=s16le', `--rate=${r}`, '--channels=1', '--client-name=kohako'])
const APLAY = raw('aplay', (r) => ['-q', '-t', 'raw', '-f', 'S16_LE', '-r', `${r}`, '-c', '1', '-'])
const SOX = raw('play', (r) => ['-q', '-t', 'raw', '-e', 'signed', '-b', '16', '-c', '1', '-r', `${r}`, '-'])
const FFPLAY = raw('ffplay', (r) => ['-nodisp', '-autoexit', '-loglevel', 'quiet', '-f', 's16le', '-ar', `${r}`, '-i', '-'])

function isWsl() {
  try {
    return /microsoft/i.test(readFileSync('/proc/version', 'utf8'))
  } catch {
    return false
  }
}
// tmux などから起動すると、WSL の PATH に Windows の場所が入っていないことがある。
const POWERSHELL_PATH = '/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe'
// WSL では Windows 側を先に試す。WSL の ffplay は、音の装置を開けなくても終了コード 0 を返し、鳴ったように見えるので使わない。
export const candidates = (platform = process.platform, wsl = platform === 'linux' && isWsl()) =>
  platform === 'win32' ? [powershell] : platform === 'darwin' ? [SOX, FFPLAY] : wsl ? [powershell, { ...powershell, command: POWERSHELL_PATH }, PAPLAY, APLAY, SOX] : [PAPLAY, APLAY, SOX, FFPLAY]

/** 再生を 1 本始める。done は、最後まで鳴らせたら true になる約束。 */
export function start(player, rate) {
  const child = spawn(player.command, player.args(rate), { stdio: ['pipe', 'ignore', 'ignore'], windowsHide: true })
  let over = false
  const done = new Promise((resolve) => {
    child.on('error', () => resolve(false))
    child.on('exit', (code) => resolve(code === 0))
  }).then((ok) => {
    over = true
    child.stdin.destroy()
    return ok
  })
  child.stdin.on('error', () => {})
  return {
    done,
    /** 受け取られるまで待つ。鳴らす速さより先に合成しすぎない。 */
    async write(pcm) {
      if (!over && !child.stdin.write(player.data(pcm, rate))) await Promise.race([once(child.stdin, 'drain').catch(() => {}), done])
      return !over
    },
    end() {
      if (over) return
      if (player.last) child.stdin.write(player.last)
      else child.stdin.end()
    },
    stop() {
      child.stdin.destroy()
      child.kill()
    },
  }
}

/** 短い無音を鳴らせた最初の命令を返す。どれも駄目なら null。 */
export async function findPlayer(rate = 24_000, list = candidates()) {
  for (const player of list) {
    const sound = start(player, rate)
    const timer = setTimeout(() => sound.stop(), PROBE_MS)
    void sound.write(Buffer.alloc(rate / 10))
    sound.end()
    const ok = await sound.done
    clearTimeout(timer)
    if (ok) return { name: player.command, start: (r) => start(player, r) }
  }
  return null
}
