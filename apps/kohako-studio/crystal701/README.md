# crystal701 — Crystal701 に時計・runner の状態・残り枠を焼き込む（BOXP-888）

Crystal701（480×480 の丸い動画再生機、golyat-4 の `usb3-port5`）に、待機動画 `kohako-idle-home.mp4` を下地として
時計（JST・分まで）・日付・Opus／Fable／Codex の作業中件数と残り枠を重ねた動画を、10 分ごとに差し替えます。

- 仕様（現行）: Obsidian vault `Projects/kohako-home/crystal701-clock-spec.md`（spec index `crystal701-clock`）
- 設計の経緯: vault `Projects/kohako-home/crystal701-status-clock-design-888.md`
- 通常の家（`apps/kohako-studio` の web・bff）は変えません。データは家の BFF と同じ正本 2 つ（利用枠の計測値・Task Board 投影）を読み取りだけで使います。

## 構成

| ファイル | 役割 |
|---|---|
| `src/crystal701/view.clj` | 値 → 表示（家の BFF `status.ts` と同じ判定）と重ね絵の SVG。副作用なし |
| `src/crystal701/update.clj` | 1 回の差し替え手順。端末の操作は渡された関数だけで行う |
| `src/crystal701/main.clj` | golyat-4 での入口（取得・resvg・ffmpeg・sysfs/sudo の本物の端末操作） |
| `test/` | 仕様の例の表から取った期待値のテストと、偽の端末で各段の失敗を列挙するテスト |
| `systemd/` | 10 分ごとの timer（T0 の 2 分前に起動） |
| `deploy.sh` | golyat-4 の `/home/boxp/crystal701/` へ配る |

## テスト

```sh
cd apps/kohako-studio/crystal701 && bb test
```

## golyat-4 での動かし方

```sh
DIST=/path/to/dist ./deploy.sh                    # bin・fonts・base・src を置く（timer は入れない）
ssh boxp@golyat-4 'CRYSTAL701_HOME=~/crystal701 ~/crystal701/bin/bb -cp ~/crystal701/app/src -m crystal701.main prepare-wait'
ssh boxp@golyat-4 'CRYSTAL701_HOME=~/crystal701 ~/crystal701/bin/bb -cp ~/crystal701/app/src -m crystal701.main run'   # 単発
DIST=/path/to/dist ./deploy.sh --enable-timer     # 常設（BOXP-888 CD-04 の承認の範囲）
```

- `run --no-device` は生成までで 701 に触れません。`run --seconds` は秒まで出す校正用です（開始遅れ δ の確認）。
- 設定は `~/crystal701/config.edn`（`:quota-url` `:board-url` `:delta` など。既定は `main.clj` の `defaults`）。
- 記録: `journalctl -u crystal701-clock`、`~/crystal701/state/last.edn`・`history.edn`（各段の時刻、`ready-sec` = 接続〜入替完了の秒）。

## 使う実行形式（golyat-4 の `~/crystal701/bin/`）

- `bb` 1.13.230（linux-amd64-static）、`ffmpeg` 7.0.2（johnvansickle static）、`resvg` **0.47.0**（0.50.0 は GLIBC 2.43 を要し Ubuntu 24.04 で動かない。0.47.0 は 2.34）。
- フォント: Rajdhani SemiBold/Bold、BIZ UDPGothic Regular/Bold（いずれも OFL）。

## 守ること

- 書くのは 10d6:1101・ActDisk・UUID 30B3-0FEA の機器だけ。切り替えるのは `usb3-port5` だけ。カードリーダ（05e3:0749）ほか他の USB には触れない。
- 端末で触るのは `kohako-clock-*`・`kohako-wait.*`・`kohako-idle-home.mp4`（golyat-4 の `~/crystal701/base/` に同じ sha256 の写しがある時だけ外す）だけ。
- 退避済み原本 `~/crystal701-backup/20261201-BOXP-878/` には触れない。

## 戻し方

```sh
sudo systemctl disable --now crystal701-clock.timer
sudo rm /etc/systemd/system/crystal701-clock.{service,timer} && sudo systemctl daemon-reload
```

その後、port5 切替 → 701 をマウント → `kohako-clock-*`・`kohako-wait.mp4` を消して `~/crystal701/base/kohako-idle-home.mp4`
（sha256 f8247d38…）を書き戻し、読み戻しで照合 → eject。最後に `~/crystal701/` を消します。
