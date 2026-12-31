# kohako-cui — 端末でコハコと話す

IS01・PC など、手元の端末だけで動く日本語 CUI。家（`https://kohako-home.b0xp.io`）へ直接つなぎ、家の画面と同じ本人の会話の続きを読み書きする。SSH・tmux・codex-workspace は要らない。コハコの姿、盤（タスク盤・障害盤）、コハコ G の声での読み上げも入っている。決まりの正本は vault `Projects/is01/kohako-cui-spec.md`（BOXP-1406・BOXP-1440）、端末の登録は `Projects/is01/kohako-cui-trusted-device.md`（BOXP-1557）。

## 入れる

要る物は Node.js 18 以上だけ（IS01 の Debian で無ければ `sudo apt install nodejs`）。

```sh
mkdir -p ~/.local/bin
curl -fsSL https://raw.githubusercontent.com/boxp/arch/main/docker/codex-workspace/kohako-cui/dist/kohako -o ~/.local/bin/kohako
chmod +x ~/.local/bin/kohako
~/.local/bin/kohako
```

IS01 で声を使うなら、IS01 の CPU 用の合成も同じ場所に置く（無くても会話はできる）。

```sh
curl -fsSL https://raw.githubusercontent.com/boxp/arch/main/docker/codex-workspace/kohako-cui/dist/kohako-voice -o ~/.local/bin/kohako-voice
chmod +x ~/.local/bin/kohako-voice
```

Windows は同じファイルを置いて `node kohako`。更新は同じ手順で上書き、やめる時は置いたファイルを消すだけ。設定ファイルは無い。端末を登録していたら（下の「次から QR なしで開く」）、先に `^G` → `x` 2 回で登録を消す。

## ログイン

開くと QR と URL が出る（PC では既定のブラウザも開く）。スマホか PC のブラウザで開くと、自動で会話に進む（家にログインしていないブラウザでは、いつもの本人ログインが先に出る）。家の画面が開いただけなら通っていないので、`^L` で新しい QR を出して開き直す。進まない時は、理由（時間切れ・別のアプリ・期限切れ・読めない応答）か「切断中」が画面に出る。Cloudflare Access の端末用ログインで、`cloudflared access login` と同じ仕組み。URL は家の案内口 `/kohako/cli`（`apps/kohako-studio/nginx.conf`）で、そこから Access の端末用入口へ送る。

- 証明は 24 時間。この端末のメモリだけに置くので、終了すると消え、次に開く時はまたログインする。
- 無線が切れると 20 秒ほどで「切断中」が出て、自動でつなぎ直す（操作は要らない）。
- ログインが途中で切れたら `^L`。書きかけと送りかけの発言は残り、入り直すと同じ番号で送り直す（二重にならない）。
- QR は 26 行 × 53 桁以上で出る。小さい画面では URL だけ。
- 自分で開いていない時に届いた、この形の URL は開かない。開いて通すと、URL を作った側に 24 時間の証明が渡る。

## 次から QR なしで開く（端末の登録）

QR を通した後に `^G`、名前を決めて Enter。次からは、終了しても端末を再起動しても QR は出ない。登録しなければ、これまでどおり毎回 QR でログインする。

- 残る物は鍵のファイル 1 つ（`~/.local/state/kohako/device.json`、本人だけが読める 0600。Windows は `%LOCALAPPDATA%\kohako\`）。会話・下書き・24 時間の証明は残さない。登録の途中で電源が切れると、隣に書きかけの `device.json.new` が残ることがある（次に登録する時か、登録を消す時に片付ける）。Windows では、ほかの人が読めるかを確かめない（フォルダの既定の設定に任せる）。
- 90 日で切れる。30 日使わないと、それより早く切れる。延ばすには `^L` で QR を通してから `^G` → Enter。
- 登録で入っている間は、1 行目の右に「登録端末」と出る。会話を読む・話す、盤、声が使える。使える道具は眼鏡（Even G2）と同じ範囲で、操作の許可はできない。家と同じ範囲が要る時は `^L` で QR を通す（24 時間）。
- 失効や期限切れで QR に戻った時は、PC でもブラウザを自動では開かない（ブラウザに残ったログインで、勝手に入り直さないため）。開く時は `^L`。
- **失くしたら、すぐ家の画面の 設定 →「登録した端末」で失効する。** それまでは、ファイルを持つ人が会話を読み、あなたとして話せる。写しを取られたかは見分けられない。失効で止まるのはこの登録だけで、PC のブラウザに残った本人のログインは別に切る。
- 登録を消すには `^G` → `x` を 2 回。家につながらない時は鍵だけが消えるので、家の画面でも失効する。
- 5 台まで。新しく登録すると、家の受信箱に知らせが届く。

## 操作

| キー | 動き |
|---|---|
| Enter | 送信。かなの確定から 0.4 秒以内と、押し続けた時の連打では送らない |
| ^J | 改行 |
| ↑↓（トラックボール） | 会話を読み返す。入力が 2 行以上なら先にカーソルが動く |
| ^B / ^F、Esc | 1 画面ずつ読み返す、最新へ戻る |
| Tab | 返事の選択肢を入力欄へ（送信は Enter） |
| ^C 2 回 | 返事を待つ間は停止、それ以外は終了 |
| ^D 2 回 | 終了（盤では半画面送り） |
| ^L | ログイン（切れた時・やり直す時） |
| ^G | この端末の登録（次から QR なしで開く・期限を延ばす・登録を消す） |
| ^R | 届いたか分からずに終わった発言を、同じ番号のまま確かめ直す |
| ^O | 盤を開く・会話へ戻る |
| ^T | 声を入れる・切る（読み上げ中に Esc で、その返事だけ止める） |
| ^P | コハコの絵を消す・出す |

- 許可はここではできない。家の画面で選ぶ。
- 会話・下書き・証明はプロセスのメモリだけに置く。ログは書かない。ファイルは、`^G` で登録した時の鍵 1 つだけ。終わると端末の履歴にも残らない。
- 途中で終了すると下書きは消える。送った発言は家に残り、開き直すと続きが出る。

IS01 で日本語を打つのは、いつもの Ctrl+空白（uim-fep + anthy）。変換した語は anthy の学習として端末に残る（この CUI に限らない）。

## 姿・盤・声

- 絵は 96 桁 × 24 行・256 色以上の端末で出る（150 桁 × 42 行以上なら大きい絵）。小さい画面では 1 行目の顔文字だけになり、会話の広さは変わらない。`--no-face` で初めから消せる。
- 盤は読むだけ。↑↓ で選び、Enter で開き、←→ で列や節を飛び、Tab でタスク盤と障害盤を替え、Esc で戻る。書きかけの文は残る。
- 盤では vim と同じキーも使える: j k（上下）、h l（列・節）、gg G（先頭・末尾）、^D ^U（半画面）、^F ^B（1 画面）。日本語入力は切っておく。
- 声は初めは切れている。^T か、起動時の `kohako --voice` で入る。入れるたびに声と読みのモデル（約 10 MB）を家からメモリへ取り、この端末の中で合成する。返事の文は外へ送らず、ファイルにも書かない。
- 読むのは、ここから送った発言の返事だけ。
- 音は端末の再生コマンドで出す。Linux は `paplay`（pulseaudio-utils）・`aplay`（alsa-utils）・`play`（sox）・`ffplay` のどれか、Windows と WSL は標準の PowerShell（WSL ではこれを先に試す）、mac は `brew install sox`。無ければ理由を出して、会話だけ続ける。
- **IS01 の実機ではまだ音を確かめていない。** 今のカーネルには音のドライバが入っておらず、^T で「音を出せません」と出る。試すための再生モジュールは boxp/is01-linux の README「音を出すモジュール」、再生コマンドは `sudo apt install alsa-utils`。Windows・WSL・mac の実機での音も未確認。

## codex-workspace の中で

`kohako --verify` は検証用の会話につながる。本人の会話とは混ざらない。IS01 の旧い経路（`is01-term` から SSH で開く）も `IS01_TERM_POD_CMD='kohako --verify --then-shell' is01-term kohako` のまま残してある。

## 直す

`src/` を直したら `npm ci && npm run build` で `dist/kohako` を作り直し、一緒に commit する（CI が一致を確かめる）。絵は `apps/kohako-studio/web/public/kohako/studio/`、名前の読みと声の照合値は `apps/kohako-studio/web/src/home/` の `chibi.ts`・`voice-g.ts` を取り込むので、そちらを直した時も作り直す。声の重みと非公開の絵は入れない。同梱する chibi-runtime の許諾は `chibi-runtime-LICENSE.txt`（Apache-2.0）。

`dist/kohako-voice` は `voice-arm/build.sh`（docker だけ要る）で作る。chibi-runtime と、その NEON 版 [chibi-runtime-armv7](https://github.com/shige0501/chibi-runtime-armv7)（どちらも Apache-2.0、固定した版。ほかに静的に入るのは musl（MIT、Copyright © 2005-2020 Rich Felker, et al.）と、Apache-2.0 でも配れる Rust の部品だけ）に、重みをファイルではなくメモリから読む変更（`models-from-memory.patch`）を足したもの。CI が作り直して一致を確かめる。

試験は `node --test tests/codex-workspace/kohako-cui/*.test.mjs`、送信の順序と、端末の登録・失効のモデルは `tests/codex-workspace/tla-kohako-cui-model/`。
