# BOXP-851: Task Board runner に Poteto 公式 pstack の AI スキルを限定導入する

## 目的

Owner 確認済みの正本 https://github.com/cursor/plugins/tree/main/pstack を、Task Board runner の Claude Code run で、票ごとの指定があるときだけ使えるようにする。Linux のスタック採取ツール pstack(gdb/gstack) は対象外。

## 正本・固定版・導入範囲

- 使う物: 同じリポジトリが Claude Code 向けに公式生成している `harness/pstack/claude-code`（cursor-plugins marketplace の pstack の source と同じ）。第三者ミラー（backnotprop/pstack）や独自の互換層は使わない。
- 固定版: cursor/plugins `4d5593ed7f5d978ab643800443aad3d8c131d289`（pstack 0.15.49）。Dockerfile でこの commit を取得し、HEAD が一致しなければ build 失敗。
- 置き場所: `/opt/codex-workspace/plugins/pstack`（root 所有）。`~/.claude` の marketplace・installed plugins・rules は変えない。
- 有効化: 票 frontmatter `agent-plugins: pstack` があり、担当が Claude Code route（claude-opus / claude-sonnet / claude-fable / fable）のときだけ `--plugin-dir` で session 限りに読み込む。Codex・Antigravity・Pi・localllm には渡さない（公式配布物が Claude Code 向けのみのため）。
- 許可一覧は `pstack` のみ。パス・URL は受け付けない。置き場所が無ければ読み込まずに run を続ける。
- 読み込んだ run の prompt に「runner 契約・Conditions・承認範囲・PR gate が pstack の playbook より優先。setup-pstack・fast mode・他社モデル panel・追加課金はしない」を足す。
- summary.edn に `:agent-plugins {:requested :loaded :skipped}` を残す。

## 固定版の中身の確認（4d5593ed）

- hooks・MCP server・settings・LSP は無い。runner の `--settings`（TODO hooks）、権限モード、`--add-dir` は変わらない。
- 自動呼び出し可能な skill は `setup-pstack` のみ（他 58 個は `disable-model-invocation: true`）。prompt で実行を禁止。
- 実行ビットのあるファイル: statechart / watch-pr / worktree-audit.sh / log.sh / test/java.ts。skill が指示したときだけ agent が実行する。

## 隔離試行（run workspace 内）

1. `claude --print --plugin-dir <harness tree> --model sonnet "/pstack:unslop ..."`: init で pstack 0.15.49・59 slash commands・2 agents を読み込み、unslop の規則で書き直しを返した。
2. runner と同じ形（`--dangerously-skip-permissions --settings <PreToolUse hook> --plugin-dir`）: pstack を読み込んだまま PreToolUse hook が Bash 呼び出しで発火した（ガードを迂回しない）。
3. どちらの後も `~/.claude/rules` は作られず、known marketplaces も変わらなかった。

## 仕様・テスト

- 仕様: vault `Projects/task-board-agent-plugins/spec.md`（spec_feature: task-board-agent-plugins）。
- テスト: `tests/codex-workspace/task-board-agent-plugins-test.bb`（期待値は仕様の例から。実装前に失敗を確認）。
- Lean・TLA+ は使わない: frontmatter・担当・置き場所の有無から起動引数を決める純粋な入出力関数で、状態遷移・順序・並行性が無いため。

## 配備後

- merge → codex-workspace イメージ build → 稼働 Pod で `/opt/codex-workspace/plugins/pstack/.source-commit` を確認。
- `agent-plugins: pstack` を付けた票の run で summary の `:agent-plugins` と init の plugins を確認。
- 指定票と未指定票で、品質・手戻り、処理/待ち時間、使用量、失敗/中断、runner 負荷を比べ、観測期間・件数・同時変更・未確認を Obsidian に記録する。
