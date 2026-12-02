# BOXP-908: 実装を担う Codex 経路に公式 pstack を導入する

## 目的

BOXP-851（Claude Code 限定の pstack 試行）とは分けて、実際にコードを書く Codex（直接 Codex 担当の run と、Claude などから `delegate.py` で委譲された Codex 子）にだけ、票で指定したときに Poteto 公式 pstack の固定版を読み込ませる。

## 調査結果

- 正本 cursor/plugins（固定 4d5593ed、pstack 0.15.49）に Codex 専用の配布物は無い（`harness/pstack/claude-code` だけ）。
- Codex CLI 0.172.0 は `.claude-plugin/plugin.json` 形式のプラグインを自前で読む。`$CODEX_HOME/plugins/cache/<ns>/<plugin>/<ver>` に置いた公式 claude-code ツリーの無改変コピーを `-c plugins.pstack@<ns>.enabled=true` でその session だけ有効化できる（`codex debug prompt-input` で 59 skill / 未指定 0 を確認）。
- 差: Codex は `disable-model-invocation` を読まない（全 skill が暗黙呼出し候補）、`agents/` は読まない、prompt が約 17KB 増える。
- 不可だった方法: cache の symlink、`skills.config`、git でない cwd の `.agents/skills`。

## 方針

- 票 frontmatter の新キー `codex-plugins: pstack`（`agent-plugins` は Claude 用のまま変えない）。
- 実装系 action（implement / review-fix / blocked-retry）だけ。PR の codex review gate は変えない。
- 直接 Codex: runner が固定版を runner 専用名前空間 `codex-task-board` の cache に複製し、`codex exec` に `-c plugins.pstack@codex-task-board.enabled=true`。
- 委譲先 Codex: 親プロセスに `TASK_BOARD_DELEGATION_CODEX_PLUGINS`、`delegate.py` が許可一覧だけ子に `-c` を足し、証跡に `plugins` を残す。
- summary.edn に `:codex-plugins` を残し、書き直しでも消さない。
- 仕様: vault `Projects/task-board-agent-plugins/spec.md` の「Codex 経路（BOXP-908）」。

## 確認

1. 仕様の例からテスト（`tests/codex-workspace/task-board-codex-plugins-test.bb`、`delegation-test.py` 追加分）を先に失敗させ、実装で通す。
2. 実物の固定版と Codex CLI で、runner の関数が作った cache と引数で 59 skill が載ることを確認。
3. 配備後、`codex-plugins: pstack` の直接 Codex 票と委譲 run の実 run で、session ログに pstack skill が載り、SKILL.md を読んで使ったことを証跡で確認する。

## 形式検証

Lean・TLA+ は使わない（純粋な入出力関数で例を直接テスト。並行は cache 複製の付け替え 1 手だけ）。
