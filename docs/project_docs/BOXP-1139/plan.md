# BOXP-1139: ghq 配下の票専用 worktree を必要時に使い、完了後に回収する

仕様: Obsidian `Projects/codex-workspace-cleanup/spec.md` §7（BOXP-1139）。出発点: BOXP-1138 の調査結果ノート `Projects/codex-workspace-disk-growth/worktree-skill-routes-BOXP-1138`。

## 本人決定（家経由、2026-12-08）

- ghq 配下の票専用 worktree を必要時に既存の worktree スキル（gwq）で使い、同じ票で再利用し、完了後に回収する方式を正とする。
- 汎用 worktree スキル（boxp/dotfiles）は変えない。BOXP-1138 の D1/D2 は採らない。差分は runner 側だけ。
- 共有元・本人や他用途の worktree・既存の未登録分は移動・削除しない。

## 変更（docker/codex-workspace/task-board/task_board_runner.bb）

1. `run-agent!` の Claude 系・Codex 系（承認省略モード）では `repo` 欄から run 作業領域の worktree を先行作成しない（`*ghq-worktree-route?*`）。
   - 直前の run の作業領域に checkout が残る repo は従来どおり引き継ぐ（移行中の run の保護）。
   - antigravity・localllm-coder・localllm・承認モード・relief run・`CODEX_TASK_BOARD_GHQ_WORKTREE=off` は従来どおり。
   - git/台帳が読めず案内を作れないときも従来どおりに倒す。
2. 案内文: 名前と場所（ブランチ `codex-task-board/<票>`、`~/ghq/github.com/<owner>/<repo>=codex-task-board-<票>`）と gwq の手順、登録済みの再利用、外来（起動時点からある未登録）を触らない旨。
3. 登録: agent 終了時（失敗・中断も）に、起動時点に無かった名前どおりの worktree だけを `<root>/ghq-worktrees/<票>.edn` に登録。
4. 回収: `prune-workspaces!` の中で、台帳がある票を既存の `prune-ticket-status`（Done/Archive・保持日数・lock）で判定し、票の guard の中で、名前・場所・git の一覧が一致し、`inspect-checkout`（未 commit・stash・GitHub に無い commit は保留）とプロセス検査を通り、削除直前の再判定も通ったものだけ `git worktree remove` し、ブランチは既存 `prune-run-branch!` の規則（先端と reflog が GitHub にある時だけ）で消す。
5. `local-repo-path` の ghq ルートを `CODEX_TASK_BOARD_GHQ_ROOT`（既定 `/home/boxp/ghq`）で差し替え可能に（テスト用）。

## テスト

- `tests/codex-workspace/task-board-runner-test.sh` の `test_ghq_ticket_worktree`（期待値は仕様 §7 の表から）: 先行作成しない／従来経路と off／登録（別名・外来は登録しない）／移行保護／再利用の案内／未完了・未 commit・lock・dry-run は残す／完了で worktree とブランチを消し台帳を外す／未登録・共有元・他ブランチは無傷／不一致は保留。実装前に失敗することを確認済み。

## Lean / TLA+

- Lean: 使わない（登録・再利用・回収はそれぞれ台帳と git の状態に対する述語で、表の例を直接テストにした）。
- TLA+: 使わない（台帳を書くのは lock を持つ run の終わりと、lock の無い票を guard の中で回収する定期回収だけで、既存の lock／guard（tla-lock-model の範囲）で排他される。新しい並行の段は足さない。実際の並行実行は網羅していない）。

## 反映と確認

通常 CI・必須レビューの後にマージし、codex-workspace の通常配備で反映。反映後、実 run で (a) 先行作成されない (b) 票専用 worktree の登録 (c) 次 run の案内 (d) 完了票の回収と非対象（既存 115 個・共有元）の無傷を確認する。問題があれば `CODEX_TASK_BOARD_GHQ_WORKTREE=off`。
