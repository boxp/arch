# BOXP-906: Crystal701 のホスト配備を IaC でべき等に復元する

## 目的
golyat-4 の Crystal701 更新サービス（BOXP-888、`apps/kohako-studio/crystal701`）は `deploy.sh` による手配備だった。
OS 再イメージ後も同じ構成を IaC で戻せ、同じ設定の再適用で差分が出ないようにする。

## 方式
- Ansible role `ansible/roles/crystal701_clock` を新設し、`ansible/playbooks/node-golyat-4.yml` から呼ぶ。
  既存の Apply Ansible の対象解決で golyat-4 だけに適用される（node-golyat-4.yml・role とも `["golyat-4"]`）。
- ツール（bb 1.13.230 / resvg 0.47.0 / ffmpeg 7.0.2）とフォント 4 本は固定 URL＋sha256（現物と一致を確認済み）。
- アプリと systemd unit はこのリポジトリから。`deploy.sh` は削除。
- 下地動画（非公開）はリポジトリに入れない。ホストに写しが無い時だけ制御側の正本パスから写す。CI の Apply では写せないので素材なし扱い。
- timer の有効/停止: IaC 変数・停止印・素材・前回記録から決める（仕様 §6.2）。停止中は勝手に有効化しない。role は更新サービスを起動しない。
- 退避原本 `~/crystal701-backup/` には触れない。

## 検証
1. 判定の表テスト（`ansible/tests/test_crystal701_clock_decide.py`、仕様の例から期待値、実装前に失敗を確認）。
2. Molecule（docker・クリーン Ubuntu 24.04）: 初回適用 → idempotence（changed=0）→ verify（固定 sha256・退避原本不変・更新サービス未実行・外での停止を保持）。
3. golyat-4 へ check モード: 変わるのはディレクトリ権限と記録ファイルだけ。
4. merge 後の Apply Ansible（golyat-4 のみ）→ 状態確認と timer の回での更新動作確認。

## 仕様
Obsidian `Projects/kohako-home/crystal701-clock-spec.md` §6（Lean・TLA+ は不使用、理由は §6.3）。
