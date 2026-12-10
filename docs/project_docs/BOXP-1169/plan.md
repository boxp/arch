# BOXP-1169: lolice の SSH 認証を公開鍵のみに統一する — 計画

正本: Obsidian `Projects/BOXP-1165/os-kernel-update-policy.md` §12（方針）、`Projects/arch-ansible-plan/spec.md` §7（仕様と例）。

## 目的

7 台（golyat-1〜4、shanghai-1〜3）の sshd の実効値を「公開鍵だけ」に揃え、file ではなく `sshd -T` の実効値で合否を決める。
いまは golyat-1〜3 だけ、2024 年の cloud-init が置いた `sshd_config.d/50-cloud-init.conf`（`PasswordAuthentication yes`）が先に読まれてパスワード認証が有効。

## この PR（段階 0）

- 共通 role `ssh_auth` を追加し、worker（`worker-image.yml`）と CP（`control-plane.yml`）の同じ task 2 つを置き換える。
  - `sshd_config.d/00-lolice-auth.conf` に 5 項目（Pubkey yes / Password no / KbdInteractive no / PermitRootLogin no / PermitEmptyPasswords no）。
  - 本体に Include が無い・00 より前に並ぶ drop-in がある・drop-in を置いても期待どおりにならない（Match 等）→ 何も変えずに失敗。
  - 本体 `sshd_config` の従来 4 行は `enforce` だけで書き、事前検査の後・live では退避と timer の保護下で書く（`observe` は差を表示するだけ）。
  - timer を外す前に `SubState=waiting`（未発火）を確かめ、発火済みなら成功にせず戻して失敗。
  - 予測は `sshd -T -f /dev/stdin`（drop-in + `Include 本体`）で、台に file を書かずに Plan でも出す。
  - 適用は 退避 → 10 分後に戻す timer → 書く → `sshd -t` → reload → 接続を張り直して確認（sudo -n、実効値、鍵なし接続が publickey だけで拒否）→ `50-cloud-init.conf` を消して再確認 → timer を外す。確認失敗時は退避からすぐ戻す。
- 台ごとの段階 `ssh_auth`（`vars/worker_nodes.yml`）: golyat-1〜3 は `observe`（書かない・警告のみ）、golyat-4 は `enforce`。CP は常に `enforce`。
  - merge 後の自動 Apply で変わるのは golyat-4・shanghai-1〜3 に drop-in が増えることだけ（実効値は前後とも公開鍵だけ）。
- image の検査に drop-in の確認を追加。

## 次の段階（別 PR、1 台ずつ）

golyat-2 → golyat-3 → golyat-1 の順に `observe` → `enforce`。各台は本人が現地 console で boxp のローカルパスワードで入れることを確認してから（方針書 §12.4 の 3）。golyat-1 は直前に journal でパスワードログイン 0 件を確認。

## 変えないもの

sudo（NOPASSWD）、boxp のローカルパスワード、`authorized_keys`、cloud-init 設定、再起動・drain・権限。

## 検証

- `ansible/tests/test_ssh_auth.py`: 実 sshd の `sshd -T` で一時 tree を評価（spec §7.2 の例。systemd/ssh/sudo は stub）。
- `ansible/tests/test_verify_gpu_worker_image.py`: drop-in の検査。
- 実機の check mode（ssh tag、読み取りのみ）: golyat-1〜3 observe で現状 password=yes の警告・予測 no、golyat-4 は pending・予測一致、CP 3 台は予測一致。
- Lean / TLA+: 使わない（1 本道の手順と外部応答による分岐。並行は既存 Apply の直列と CP lock の前提のまま）。

## golyat-2 の切替（2026-12-10）

- 前提: 本人が golyat-2 の現地コンソールで boxp のローカルパスワードでログインできることを確認（2026-12-09 23:58 UTC 受領、CD-01）。直近 30 日の journal で ssh のパスワードログイン 0 件（公開鍵 144 件）。
- 同じ PR で残る P2 を塞ぐ（spec §7.1/7.2 を先に更新）:
  - 戻し timer の `SubState=waiting` 確認と stop の間の発火: rollback.sh が最初に印 `fired` を書き、stop 後に印が無く戻し service の `ActiveState` が `inactive` であることを要求。
  - `sshd -T -C` の addr が実際の接続元と違う: 本体・drop-in に `Match` 行があれば冒頭で失敗（7 台とも現在は無し）。
  - bastion / LAN 両経路の新規接続: Apply の張り直しが bastion 経由。LAN 直結は反映後に作業者が確かめて Notes に残す。
- golyat-3・golyat-1 は変えない（本人の現地確認後に別 PR）。
