# crystal701 — Crystal701 に時計とニュースの札を焼き込む（BOXP-888）

Crystal701（480×480 の丸い動画再生機、golyat-4 の `usb3-port5`）に、待機動画 `kohako-idle-home.mp4` を下地として
時計（JST・分まで）・日付と、ニュースの札（ある時だけ）を重ねた動画を、10 分ごとに差し替えます。

2026-12-06 BOXP-1069 TD-01（本人の方針、spec §7.10）: Crystal701 に出すのは時計とニュースの札だけです。残り枠・作業件数・返事待ちは出しません（家の画面 kohako-home で見ます）。
golyat-4 は利用枠の計測値も Task Board の投影も読みません。ニュースが無い・夜・古い時は時計だけです。

2026-12-09 BOXP-1160（spec §7.12）: 毎日 JST 0:00〜8:30 の T0 の動画は夜の見た目（昼の下地に決まった色調整をかけた夜空・静止の星・抑えた文字色）にします。
08:30 の動画は先頭 30 秒で夜の色から昼へ戻します。昼（08:30〜23:59 の T0）の出力は改訂前と同じです。701 本体の明るさはホストから変えられません。

- 仕様（現行）: Obsidian vault `Projects/kohako-home/crystal701-clock-spec.md`（spec index `crystal701-clock`）
- 設計の経緯: vault `Projects/kohako-home/crystal701-status-clock-design-888.md`
- 通常の家（`apps/kohako-studio` の web・bff）の枠表示・通知・承認は変えません。

## 構成

| ファイル | 役割 |
|---|---|
| `src/crystal701/view.clj` | 日付・時計・時刻割りと、時計だけの面・更新待ちの面の重ね絵の SVG。副作用なし |
| `src/crystal701/telop.clj` | コハコの便り（BOXP-944、spec §7）: 候補の点数付け・材料・Sol の返事の検査・棚・めくりの面と時刻表（BOXP-1082、spec §7.11）。副作用なし |
| `src/crystal701/interest.clj` | 関心の語・出さない語の表（spec §7.11.4）。**下書き。本人が直す**。候補の点数付けにだけ使い、画面・紙・外には出さない |
| `src/crystal701/update.clj` | 1 回の差し替え手順。端末の操作は渡された関数だけで行う |
| `src/crystal701/main.clj` | golyat-4 での入口（resvg・ffmpeg・sysfs/sudo の本物の端末操作） |
| `test/` | 仕様の例の表から取った期待値のテストと、偽の端末で各段の失敗を列挙するテスト |
| `systemd/` | 10 分ごとの timer（T0 の 2 分前に起動） |
| 配備 | Ansible role `ansible/roles/crystal701_clock`（`ansible/playbooks/node-golyat-4.yml`、BOXP-906） |

## テスト

```sh
cd apps/kohako-studio/crystal701 && bb test
```

## golyat-4 での動かし方

配備は Ansible で行います（BOXP-906、仕様 §6）。`ansible/**` の変更が main に入ると既存の Apply Ansible が golyat-4 にだけ
`node-golyat-4.yml` を適用します。**このディレクトリ（`src/`・`systemd/`）だけの変更では Apply が起動しない**ので、
merge 後に Apply Ansible を `workflow_dispatch`（nodes=`golyat-4`）で実行します。

```sh
# 手元（codex-workspace）から。下地動画の正本を渡すのは再イメージ後など、golyat-4 に写しが無い時だけ。
cd ansible && uv run ansible-playbook -i inventories/production/hosts.yml playbooks/node-golyat-4.yml \
  --limit golyat-4 -e node_name=golyat-4 -e ansible_ssh_common_args='' \
  -e crystal701_clock_base_video_src=/home/boxp/verification-artifacts/BOXP-878/t6-home-idle/kohako-idle-home.mp4
# 単発（701 に触れる）
ssh boxp@golyat-4 'CRYSTAL701_HOME=~/crystal701 ~/crystal701/bin/bb -cp ~/crystal701/app/src -m crystal701.main run'
```

- `run --no-device` は生成までで 701 に触れません。`run --seconds` は秒まで出す校正用です（開始遅れ δ の確認）。
- 設定は `~/crystal701/config.edn`（`:delta` など。既定は `main.clj` の `defaults`。`:quota-url`・`:board-url` はもう使いません）。
- 更新待ちの動画（`wait/wait.mp4`）は、絵の印 `wait/overlay.sha256` が今の絵と違う時に `run` が 1 度だけ作り直します（spec §7.10.3）。夜の更新待ちは `wait-night/`（`prepare-wait --night`、spec §7.12.3）。動画の中の更新待ちは 10 分ずつ開始時刻で昼・夜を選び、混ざる時は両方の切れ `seg10m.mp4` を並べます（切れが無ければ 1 度作り直す、spec §7.12.1）。
- `run --no-device --at 2026-12-10T00:00` は指定の T0（JST、10 分ちょうど）の動画を 701 に触れずに作ります（記録 `state/` は書きません。spec §7.12.4）。timer の回とロックを取り合わないよう、検証は `CRYSTAL701_HOME` を別の場所（`bin`・`fonts`・`base` を参照）にして行います。
- 記録: `journalctl -u crystal701-clock`、`~/crystal701/state/last.edn`・`history.edn`（各段の時刻、`ready-sec` = 接続〜入替完了の秒）。

## コハコの便り（BOXP-944、spec §7）

- 2026-12-06 BOXP-1082 改訂（spec §7.11、家経由の本人承認「BOXP-1080 の案をまず試す」）: 記事の本文の要約を 8 秒ごとにめくる。
  - 中継（`relay.bb`）は 7 つのフィード（今の 5 つ＋はてなブックマーク IT・Zenn）を取り、`telop-plan --news` が関心の語の表で点を付けて
    12 本まで選ぶ（出さない語・同じ話・4Gamer 2 本・1 情報源 4 本・48 時間。合う記事が無ければ `:no-news`）。
  - 中継は候補の記事のページを GET して本文を抜き出し（https・同じホストの転送だけ）、`telop-paper` が材料（本文 1,200 字／冒頭 400 字／題だけ）を付けた紙を返す。
  - Sol は `番号・種類・名前・1〜5 の文` を返し、`telop-accept` が 1 文ずつ検査（外れた文の 1 枚だけ外す。1 文目が外れたら出さない）。
  - 合格した便りは棚（`current.edn` の `:shelf`、新しい順に 3 本、S から 6 時間）に足す。なし・失敗では棚を変えない。
  - 画面は上 2 行（種類・出典・日付・何枚目／名前）を固定し、下 3 行に 1 文。棚の全部の文を 8 秒ずつ順にめくる。`history.edn` の `:telop` は `{:label :items :pages}`。
  以下の札（§7.9・§7.10）の記述は改訂前の記録。

- 2026-12-06 BOXP-1069 TD-01 改訂（spec §7.10）: 画面は「時計だけ」か「時計と札」の 2 種類。札は時計区間（0〜760 秒）のあいだ出したままの静止で、返事待ちの面・残り枠の面・面の切り替え・締切 510 秒は無くした。
  札を出す条件は 夜でない・`current.edn` が札の形の成功・作成から 90 分以内（確認があれば 3 時間まで灰）。記録 `history.edn` の `:telop` は `{:label :grey}` か `nil`。
  以下の「札 20 秒 → 返事待ち → 残り枠」「交互」の記述は改訂前の記録。

- 2026-12-06 BOXP-1069 改訂（spec §7.9、本人承認の案 B）: 便りは流さず、静止の札 1 枚にした。Sol の返事は `番号`・`種類`・`名前`・`出来事`・`補足`（任意）。
  札は 1 行目「種類 ・ 出典 M月D日」（出典と日付はここで決まった表から出す）、2 行目 名前（題にある名前をそのまま。11 字ぶんまで 24px、13 字ぶんまで 20px）、3 行目 出来事（11 字ぶん）、4 行目 補足（13 字ぶん。合わなければ補足だけ外す）。
  字ぶんは端末のフォントの送り幅の表（`telop.clj` の `adv`）で数える。返事待ちは札に混ぜず、件数だけの別の面。
  旧形式（見出し・1・2）の返事と旧形式の `current.edn` は「出さない」に倒れる（家の BFF と配備の順がずれても、混ざった画面は出ない）。
  以下の「見出し・文・出典の文を流す」記述は改訂前の記録。

- 2026-12-04 BOXP-1023 改訂（spec §7.8）: 話題は Task Board の進展・Langfuse・Grafana から、決まった公開ニュースフィード（パブリッキー・アイティメディア・ギガジン・フォーゲーマー・技術評論社）の記事に替えた。
  中継は記事の題・URL・公開時刻だけを `telop-plan --news` の標準入力に渡し、ここで出典（フィードごとのホスト）と日付（36 時間以内）を確かめ、既紹介（72 時間）を除いて番号つきの候補にする。
  家の会話の Sol が関心に合う 1 件を `番号:` で選ぶか `番号: なし` と答え、`telop-accept` が検査して出典の文「出典は…、M月D日の記事です。」を足す。`log.edn` の plan に候補（題・URL・時刻）が残る。
- 2026-12-03 TD-02 改訂（spec §7.7）: 書き手は家の会話の Codex Sol。codex-workspace Pod の専用コンテナ `kohako-telop-relay`（`relay.bb loop`）が
  毎時 50 分に `telop-plan --obs --writer sol`（BOXP-1023 以後は `telop-plan --news`）を呼び、`:write` の時だけ紙を家の BFF の `POST /kohako/api/v1/telop/generate` に送って、
  返った文面を `telop-accept` に渡す。以下の Hydrogen 経路の記述は改訂前の記録。
- codex-workspace の定期ジョブ `kohako-telop`（毎時 50 分、JST 6〜22 時）が `docker/codex-workspace/kohako-telop/relay.bb tick` で
  ここの `telop-plan` を ssh で呼び、`:write` の時だけ既存の cron 経路 `run-codex-cron.sh kohako-telop-write`（agy・Hydrogen）で
  書かせて `telop-accept`（標準入力に出力）に渡す。失敗は `telop-fail 理由`。
- 置き場所: `~/crystal701/telop/current.edn`（いまの便り。rename で差し替え）・`pending.edn`・`log.edn`（plan・accept・fail の記録、
  Hydrogen の生の出力と Gemini 窓の使用率つき）。
- 10 分ごとの `run` は動画を作る時（T0 の約 90 秒以上前）に `current.edn` を読み（便りの鮮度は T0 で判定）、交互する時だけ「札 20 秒 →（返事待ちの面 6 秒）→ 残り枠の面 10 秒」を 0 秒から焼き込む（BOXP-1069、spec §7.9。どの面も静止で、流れる文字は無い）。1 周は 510 秒（次の差し替え 600 秒 − 端末が「接続中」に変わり始める最大 90 秒前）までに終わる時だけ始め、その後は 760 秒まで残り枠（BOXP-1049）。
  交互しない時・便りの書き出しに失敗した時は残り枠だけの動画。記録 `history.edn` の `:telop` に札の 1 行目と面の数。
- 便りを止める: `printf '{:status :failed :reason :manual}' > ~/crystal701/telop/current.edn`（次の 50 分の plan で上書きされるので、
  ずっと止めるなら codex-workspace の `kohako-telop` job を disable）。

## 使う実行形式（golyat-4 の `~/crystal701/bin/`）

取得元と sha256 は role の `defaults/main.yml` に固定（違えば置かずに止まる）。

- `bb` 1.13.231（linux-amd64-static）、`ffmpeg` 7.0.2（johnvansickle static、版なし URL を sha256 で固定）、`resvg` **0.49.0**（0.50.0 は GLIBC 2.43 を要し Ubuntu 24.04 で動かない。0.49.0 は 2.35 まで）。
- フォント: Rajdhani SemiBold/Bold、BIZ UDPGothic Regular/Bold（いずれも OFL、google/fonts の commit 固定）。

## 守ること

- 書くのは 10d6:1101・ActDisk・UUID 30B3-0FEA の機器だけ。切り替えるのは `usb3-port5` だけ。カードリーダ（05e3:0749）ほか他の USB には触れない。
- 端末で触るのは `kohako-clock-*`・`kohako-wait.*`・`kohako-idle-home.mp4`（golyat-4 の `~/crystal701/base/` に同じ sha256 の写しがある時だけ外す）だけ。
- 退避済み原本 `~/crystal701-backup/20261201-BOXP-878/` には触れない。

## 止め方・戻し方

- 止める: `touch ~/crystal701/STOPPED && sudo systemctl disable --now crystal701-clock.timer`。停止印がある間は Ansible を再適用しても timer を有効にしません（印を付けずに止めた場合も、次の適用が「外で止められた」と判断して印を作ります）。再開は本人判断で印を消してから再適用。ずっと止めておくなら `node-golyat-4.yml` の `crystal701_clock_timer` を `stopped` にします（再イメージ後も止まったまま）。
- 701 を元の待機動画に戻す: port5 切替 → 701 をマウント → `kohako-clock-*`・`kohako-wait.mp4` を消して `~/crystal701/base/kohako-idle-home.mp4`
  （sha256 f8247d38…）を書き戻し、読み戻しで照合 → eject。
- 配備ごと外す: 上で止めたうえで `/etc/systemd/system/crystal701-clock.{service,timer}` を消して daemon-reload、`node-golyat-4.yml` から role を外す。`~/crystal701-backup/` は消さない。
