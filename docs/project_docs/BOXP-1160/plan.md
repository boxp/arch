# BOXP-1160: Crystal701 を毎日 0:00〜8:30 に夜の背景・暗めの表示にする

仕様: Obsidian `Projects/kohako-home/crystal701-clock-spec.md` §7.12（spec index `crystal701-clock`）。

## 方針

- 701 の輝度はホストから変えられない（USB マス・ストレージのみ）ので、映像側だけで暗くする。
- 判定: JST 00:00:00 ≤ t < 08:30:00 を夜。T0 だけで決める（状態ファイルなし）。
  - 時計区間: `night?(T0)`、動画の中の更新待ち: `night?(T0+760)`、単独の更新待ち: `night?(T0)`。
  - T0 = 08:30（`night?(T0−600)` かつ昼）の動画は先頭 30 秒で夜の色から昼へ線形に戻す。
- 夜の下地: 昼の下地（sha256 f8247d38…、不変）に固定の色調整
  `colorchannelmixer=rr=0.50:gg=0.52:bb=0.70:gb=0.04,eq=gamma=0.8:saturation=0.85,vignette=angle=0.75`
  を書き出し時にかける（判断点 D-1: 案 A の再撮影は撮影用サーバーが停止中で再現できないため案 B）。新しい非公開素材なし。
- 重ね絵: 夜は静止の星・濃い上の暗がり・抑えた文字色（spec §7.12.2 の色の表）。昼の SVG と ffmpeg の指定は改訂前と同じ。
- 便りの札の出す条件は不変。07:00〜08:20 の札は夜の配色。
- 更新待ちの夜版は `wait-night/`（印 = 夜の SVG + 色調整の sha256）。role `crystal701_clock` でも 1 度作る。
- 検証の入口 `run --no-device --at YYYY-MM-DDTHH:MM`（state を書かない）。

## 手順

1. 仕様ノートに §7.12 を追記（例の表・色の表・失敗時の表）。
2. テストを先に（`test/crystal701/night_test.clj`、昼は改訂前の SVG sha256・ffmpeg 指定を正解値に固定）→ 失敗確認 → 実装。
3. ローカル（同じ版の ffmpeg・resvg・フォント）で 00:00 / 08:30 の動画を作り、YAVG・隣接コマ差・コントラストを実測。
4. PR → CI・codex review → merge → Apply Ansible（golyat-4、`workflow_dispatch`）。
5. golyat-4 で別の `CRYSTAL701_HOME` から `--at` の生成物を確認、実際の 00:00・08:30 の回の結果を確認、本人の実機確認。

## Lean・TLA+

使わない: 夜か昼かは T0 だけから決まる純関数で、状態・積み重ね・並行が無い。テストは仕様の例の表から。
