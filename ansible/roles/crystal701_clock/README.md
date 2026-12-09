# crystal701_clock

BOXP-906: golyat-4 の Crystal701 時計・状態の更新（BOXP-888, `apps/kohako-studio/crystal701`）をクリーンな OS から同じ構成に戻す role。
仕様は Obsidian `Projects/kohako-home/crystal701-clock-spec.md` §6。

- 置くもの: `~/crystal701/{bin,fonts,app/src,base}` と `/etc/systemd/system/crystal701-clock.{service,timer}`。
  ツールとフォントは固定 URL＋sha256、アプリと unit はこのリポジトリから。
- 下地動画 `kohako-idle-home.mp4`（sha256 f8247d38…）は非公開素材なのでリポジトリに無い。ホストに写しが無い時だけ、
  制御側のパス `crystal701_clock_base_video_src`（正本: codex-workspace `/home/boxp/verification-artifacts/BOXP-878/t6-home-idle/`）から写す。
  sha256 の違うファイルがホストにあれば触らない。
- timer: `crystal701_clock_timer`（enabled/stopped）、停止印 `~/crystal701/STOPPED`、素材の有無、前回の記録 `state/ansible-timer` から決める
  （§6.2）。停止中に勝手に有効化しない。停止印と記録はホストの `/home` にあり再イメージで消えるので、クリーン OS（記録も unit も無い）
  と記録 `pending` の間は、再イメージ前にホストの外へ退避した状態 `crystal701_clock_restore_state_src`（`enabled`/`stopped`）が
  `enabled` の時だけ有効にする（渡されなければ停止・`pending`、`stopped` なら停止印を戻す）。role は `crystal701-clock.service` を起動も停止もしない（701 に触れない）。
- 更新の回が `sudo -n` で使う `eject`・`mount`/`umount`/`blkid`（util-linux）・`sudo` を apt で入れ、コマンドの有無を確かめる。
  NOPASSWD の sudoers は先に流れる `worker-image.yml`（`user_management`）が置く。
- 夜の区間（BOXP-1160, spec §7.12）: 昼の下地に決まった色調整をかけて作るので新しい素材は無い。夜の更新待ち `~/crystal701/wait-night/` を昼の `wait/` と同じく 1 度だけ作る（以後は 10 分ごとの回が絵の印を見て作り直す）。昼と夜が混ざる回の更新待ちは 10 分の切れ `seg10m.mp4` を並べるので、`wait/`・`wait-night/` とも切れを残し、切れが無ければ 1 度作り直す。
- 触らないもの: `~/crystal701-backup/`（退避原本）、`state/` の履歴、`work/`・`mnt/`・`telop/`（コハコの便り、BOXP-944。codex-workspace の中継から呼ばれた crystal701 が書く）。

テスト: `cd ansible && uv run python -m unittest tests/test_crystal701_clock_decide.py`（判定の表）、
`cd ansible/roles/crystal701_clock && uv run molecule test`（クリーン Ubuntu 24.04 → 2 回目 changed=0、外での停止の保持、再イメージ模擬で退避状態なし→停止・`pending`／`stopped`→停止印の復元）。
CI の molecule は arm64 なので、amd64 のツールを使う更新待ち動画の生成は省かれ、timer は「素材なし」で停止のままになることを確かめる。
