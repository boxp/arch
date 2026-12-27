---
name: obsidian-task-board
description: Claude / Codex / Pi Agent / hermes-agent workflow for safely listing, showing, creating, updating, deleting, and requesting Codex work for the Obsidian Task Board. Use when the user asks to operate BOXP tickets, Boards/Task Board.md, or Tickets/BOXP-*.md.
---

# Obsidian Task Board

Use this skill only through the bundled helper script. Do not manually edit `Boards/Task Board.md` or `Tickets/BOXP-*.md` unless the helper reports an unrecoverable format problem.

Default vault:

```bash
/home/boxp/Documents/obsidian-headless/BOXP
```

Helper:

```bash
if [ -x "$HOME/skills/note-taking/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/skills/note-taking/obsidian-task-board/bin/task-board.bb"
elif [ -x "$HOME/.claude/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.claude/skills/obsidian-task-board/bin/task-board.bb"
elif [ -x "$HOME/.codex/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.codex/skills/obsidian-task-board/bin/task-board.bb"
elif [ -x "$HOME/.pi/agent/skills/obsidian-task-board/bin/task-board.bb" ]; then
  TASK_BOARD_HELPER="$HOME/.pi/agent/skills/obsidian-task-board/bin/task-board.bb"
else
  TASK_BOARD_HELPER="$HOME/ghq/github.com/boxp/dotfiles/.claude/skills/obsidian-task-board/bin/task-board.bb"
fi
```

## Safety Rules

- Treat the Task Board lane as the source of truth for ticket status.
- Keep ticket frontmatter `status` and board card `status::` synchronized with the lane.
- Preserve unspecified ticket fields and existing `## Notes` content.
- Use `--dry-run` before destructive or broad changes.
- `delete` requires `--dry-run` or `--confirm`; prefer dry-run first and report the affected ticket file and board card.
- Do not move Codex requests to `In Progress`. The runner owns that transition.

## 担当変更と同期後の確認

票の frontmatter `assignee` が担当・着手判定の正本、カードの lane が status の正本です。カードの `assignee::` は表示用の写しです。

担当変更と依頼は append-note の後に update するのではなく、`update BOXP-55 --assignee codex-sol --lane Ready --note "依頼内容"` の一回で行い、出力された `rev` を記録してください。helper の成功は hermes のローカル replica の更新を示すだけで、runner への到達を意味しません。後で `verify-dispatch BOXP-55 --expected-rev <rev> --assignee codex-sol --json` で確認します。

新しい `rev` は lane か assignee が変わる update でだけ発行されます。Notes や本文だけの update は現在の `rev` を保ちます。実行中の run に新しい `rev` が届くと、その run は完了時に lane / assignee を上書きせず、新しい指示が次の tick で拾われます。票とカードの `rev` が食い違っている間、runner はもう一方のファイルの到着を待ちます。`CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS`（既定 300 秒）を過ぎても一致しなければ WARN を出し、新しい `rev` の側に合わせて古い側を直します（票が新しければカードを、カードが新しければ票の frontmatter を直します）。

`awaiting-pickup` は同期済みで着手待ち、`started` は着手済み、`pending-sync` は同期途中、`reverted` は別の更新で置き換わった状態です。`duplicate-cards` はカード重複、`unknown` は判定不能です。`pending-sync` は数回の同期間隔までは通常の状態です。`reverted` または長時間続く `pending-sync` は、繰り返し盲目的に更新したり sleep したりせず、`show --json` の consistency を添えて親または owner に報告してください。ロックを強制解除したり並列 run を起動したりしないでください。

## Commands

List tickets:

```bash
"$TASK_BOARD_HELPER" list --vault /home/boxp/Documents/obsidian-headless/BOXP --json
"$TASK_BOARD_HELPER" list --vault /home/boxp/Documents/obsidian-headless/BOXP --lane Ready --json
```

Show a ticket:

```bash
"$TASK_BOARD_HELPER" show BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --json
```

Create a ticket:

```bash
"$TASK_BOARD_HELPER" create \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "Short title" \
  --summary "What should be achieved." \
  --lane Backlog \
  --priority medium \
  --assignee boxp \
  --dry-run
```

### 委任済み作業の残課題を起票する（BOXP-1448）

仕様: vault `Projects/task-board-follow-up/spec.md`。委任された票の作業で見つかり、その票では終わらせない作業は、起票だけして Backlog に置かない。担当をつけて Ready に置く。

```bash
"$TASK_BOARD_HELPER" create --follow-up --parent BOXP-55 --assignee claude-opus \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "..." --summary-file /tmp/summary.md --repo boxp/arch --json
```

- 親票を `--parent` で指定する。親票の担当が `boxp`（完了後など）なら `--assignee` も要る。
- 対象は、本人が委任した票から分かれた残課題だけ。本人用 Backlog にある既存の票をまとめて担当へ渡さない。
- `--s1-trial` とは併用しない（残課題は S1 試行の判断の対象外）。
- 他の票の完了を待つ、または同時に進めてはいけないなら `--wait-for BOXP-N[,BOXP-M]` をつける。
- 本人の判断がないと最初の一歩も進められないときだけ `--hold "理由"` をつける（Backlog・`boxp`）。途中の実機操作や書込みにだけ承認が要る作業は保留にせず、どこから承認が要るかを summary に書く。
- 親票の【制約】は子票に写るが、【承認】は引き継がれない。
- 同じ親票・同じ題名（または `--follow-up-key`）なら、新しく作らず既存の票を返す（`existing: true`）。
- 出力の `verified: true` を確かめる。終了コード 5 は、書いた票と盤が一致しなかったことを示す。`show` で確かめる。

### S1 限定試行（Sonnet）の起票（BOXP-585 / BOXP-849）

仕様: vault `Projects/model-usage-attribution/s1-intake-spec.md`。対象条件と台帳は `Projects/model-usage-attribution/trial-s1.md`。

担当付きで新しい票を起票するときは毎回、次の 1〜5 を**すべて**満たすか判断する。満たし、迷いがなければ `--assignee claude-opus` に `--s1-trial "<適合の理由（1行）>"` を足して create する。

1. 設計を含まない小型の手順票（CI・lint 導入、テスト移管、設定値の変更、読み取りだけの実測調査など。手順を票に書ける）
2. 削除・権限変更・PVC/ストレージ操作・障害復旧・秘密の扱いの変更など、本番を壊す操作を含まない
3. UI・表示・文言の設計、創作、方式選び、安全境界・権限の設計、停滞レビュー・最終判断ではない
4. 小型（Opus なら 15M token 以下・数 run で終わる見込み。どちらか一方でも超えそうなら対象外）
5. Owner が担当モデルを指定していない（「Opus で」「Fable で」などがあれば付けない）

- 迷う票（規模が 15M token を超えるか分からない票を含む）・Owner 指定の票・Fable や codex が担当の票には `--s1-trial` を付けない（今までどおり）。迷った理由は BOXP-585 の Notes に 1 行残す。
- 枠の空き確認・二重使用の防止・台帳と BOXP-585 への記録は helper が lock の中で行う（`--s1-trial` がない起票は台帳にも台帳 lock にも触れない。台帳 lock が取れないときは `kept:ledger-unavailable`）。Hermes が台帳を手で書き換えたり、既存の票を後から Sonnet に変えたりしない。
- 出力の `s1` を見る: `assigned`（`claude-sonnet` に割り当て、`s1-slot` が枠番号）、`kept:slots-full`（枠が埋まった・閉じた）、`kept:not-default`、`kept:lane`、`kept:ledger-unavailable`、`kept:ledger-unwritable`（台帳が書けず枠を取れなかった）。`kept:*` のときは指定した担当のまま起票されている。 `assigned` のときは `s1-origin-note` も見る（`appended`＝BOXP-585 へ記録済み、`failed`＝585 が無い・書けないなどで未記録）。`failed` なら起票と枠は済んでいるので create を再実行せず、BOXP-585 の Notes へ割り当てを手で追記する。
- 試行のためだけの票は作らない。

```bash
"$TASK_BOARD_HELPER" create \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "Renovate PR の型チェック修正" \
  --summary "..." \
  --lane Ready \
  --priority medium \
  --assignee claude-opus \
  --s1-trial "既存の CI 追従と同じ手順で直せる小型の修正" \
  --json
```

### Claude の effort を票ごとに指定する（BOXP-1391）

仕様: vault `Projects/task-board-claude-effort/spec.md`。Owner が effort を指定した Claude 担当の票にだけ付ける。指定しない票は今までどおり。

```bash
# 起票時に指定
"$TASK_BOARD_HELPER" create --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --title "..." --summary "..." --lane Ready --priority medium \
  --assignee claude-opus --claude-effort max --json
# 既存の票に指定・変更（担当・レーン・rev は変わらず、実行中の run は止まらない。次の起動から効く）
"$TASK_BOARD_HELPER" update BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --claude-effort max --json
# 解除
"$TASK_BOARD_HELPER" update BOXP-55 --vault /home/boxp/Documents/obsidian-headless/BOXP --claude-effort none --json
```

- 値は `low` `medium` `high` `xhigh` `max`。Codex 担当には使えない（`codex-sol-high` のような担当名で指定する）。
- 効いたかどうかは、run 終了後に票の Notes の `Claude effort: 要求=max / 実効=max×57 … / 判定=match` で確かめる。`match` 以外や、この行が無いうちは「適用済み」と報告しない。
- 不正な値や、モデルが対応しない値の票は起動せず Blocked になる。別の値に置き換えない。

Update only explicit fields:

```bash
"$TASK_BOARD_HELPER" update BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --priority high \
  --assignee boxp \
  --summary-file /tmp/summary.md \
  --dry-run
```

Append a timestamped note without deleting existing Notes:

```bash
"$TASK_BOARD_HELPER" append-note BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --source hermes-agent \
  --note "追加調査条件を確認した。"
```

Request Codex work while preserving the stop lane:

```bash
"$TASK_BOARD_HELPER" request-codex BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --lane Ready \
  --note "レビュー指摘に対応して。CI と codex-review も確認する。" \
  --dry-run
```

Delete dry-run:

```bash
"$TASK_BOARD_HELPER" delete BOXP-55 \
  --vault /home/boxp/Documents/obsidian-headless/BOXP \
  --dry-run
```

Preview a control request (dry-run only):

```bash
"$TASK_BOARD_HELPER" control-intent BOXP-55 --intent run --expected-revision 3 --dry-run
"$TASK_BOARD_HELPER" control-intent BOXP-55 --intent pause --actor runner --writer-generation 1 --expected-revision 3 --dry-run
```

`control-intent` only prints the request that an authenticated control API would receive and the single actor allowed to send it. `--actor owner` (the default) previews `:update-control` and may set any intent. `--actor runner` previews `:restrict-intent`, requires `--writer-generation`, and can only tighten to `pause`, `cancel`, or `wait-human`. The command never writes to the vault and refuses to run without `--dry-run`: editing a ticket, Notes, or frontmatter is not an authorization for autonomy v2 intent, decisions, or retries. Decision answers and retry changes have no control operation yet, so the helper has no preview for them.

## 承認済み433重複の専用修復（BOXP-455）

`reconcile-done BOXP-433` は、sourceの最新runがsucceeded/doneでclaimがなく、票がdone/boxpである場合だけ使えます。既存Doneカードと日付を保持し、同じtitle/repo/rev/priorityのIn Progress/claude-opusカードを1枚だけ除きます。通常のupdateの重複拒否は維持します。他のIDや一般的な状態変更には使えません。

**配備条件**: source runnerと同じUID・実source volume・同じvaultで実行します。root、symlink、異なるUIDのpathを拒否し、source-rootはvault外に置きます。`TASK_BOARD_VAULT_WRITER_LOCK_DIR`設定時は共有writer lockも取得し、未設定時は取得しません。source guard、Boardとticketのファイルロック、各ハッシュ期待値の検証は両モードで維持します。atomic move直前にBoardがプレビュー時と同一であることを再確認し、変更前の正確なBoardをsource-rootの`repair-backups`に0600で保存・fsync・ハッシュ検証します。置換は`mv --exchange`(renameat2 RENAME_EXCHANGE)で行い、置き換えられた実ファイルを保持して既定1秒(`CODEX_TASK_BOARD_RECONCILE_SETTLE_MS`)後にプレビュー時の内容と照合します。最終確認後にrunnerやSyncが書き込んでいた場合はその内容をBoardへ戻し、各版を`repair-backups`へ保存してconflictを監査記録し非0で停止します（並行書き込みを黙って上書きしません）。置換後も読み戻して照合します。置換用ファイルは最初からvault内`.task-board-repair-retained/`に作り、交換の前に監査へ`:retain-pending`（パスと許容ハッシュ=置換後/置換前）を記録するため、交換で外れた旧Board inodeは削除されず常に追跡済みのパスに残ります（交換直後にプロセスが強制終了しても未追跡になりません）。完了時は`:retained`で最終ハッシュを、交換しなかった場合は`:retain-cancelled`を記録します。交換を中断したpending記録は以後の実行で許容ハッシュとの一致と書込みfd保持者が無いことを確認し、不一致なら`interrupted repair`で非0終了します。交換前に旧Boardを開いていたwriterへの対策として、成功を返す前に保持inodeへ書込み用fdを持つプロセスが無くなるまで最大30秒(`CODEX_TASK_BOARD_RECONCILE_HOLDER_WAIT_MS`)待ってから内容を再照合します。判定はカーネルのread lease(`fcntl F_SETLEASE F_RDLCK`、`python3`で取得)で行い、UIDやnon-dumpableで`/proc`からfd表を隠されたプロセスの書込みfdも検出します。leaseが使えない環境（python3無し・非対応FS等）では`/proc`走査（同一UIDとroot(UID 0は権限に関係なく書込可能なため常に対象)、旧inodeがgroup/other書込可能なら全UID）で判定し、fd表を検査できないプロセスは保持中とみなします(fail-closed)。保持中プロセスはpid(comm)で報告します。待機後も開かれている、または遅延書込みがあった場合は、旧inodeを交換で再びBoardへ戻し（writerの更新・以後の書込みが実Boardへ届く）、各版を保存してconflictを監査記録し非0終了します。この戻し交換の直前にBoardが別writerに更新されていた場合も、交換で外れたその内容を`repair-backups`の`*-restore-raced.md`へ保存しconflictメッセージにパスを含めます（黙って失いません）。同一ホストから見えないwriter（別pod等）向けの残余対策として、以後のreconcile-done実行（dry-run含む）は保持ファイルを全件照合し、変化や欠落があれば`late concurrent write detected`等で非0終了するため、apply後は時間を置いてdry-runで読み戻し、検出時は保持ファイルの内容を手動でBoardへ統合してください。共有writer lock未設定時は、交換前に旧Boardを開いた別pod/別ホストのwriterも検出できることを前提条件として確認し、満たさなければBoardに触れず拒否します：Boardのファイルシステムが単一カーネルからのみ到達できるローカル種別（ext2/ext3・ext4・xfs・btrfs・tmpfs・overlayfs・zfs・f2fs・ramfs。RWOブロックボリュームは単一ノードにしか接続されず、同一ノードの別podは同じカーネルのleaseで検出可能）であり、かつカーネルleaseが利用可能であること。nfs・cifs・ceph・fuse等の共有/ネットワークFSや未知の種別（`may be shared with other hosts`）、lease不可（`kernel write lease unavailable`、/proc走査は自PID名前空間しか見えないため）は共有writer lockを必須とします。`mv --exchange`が使えない環境では、共有writer lock設定時のみ通常のatomic moveを使い、未設定なら拒否します。pod間の原子的書き込みは保証せず、検出・正本保全・回復で扱います。結果の`writer-lock`でモードを確認できます。

```bash
# 全writerと同一の既存lock domainを継承した環境で実行する。
bb "$TASK_BOARD_HELPER" reconcile-done BOXP-433 \
  --vault "$CODEX_TASK_BOARD_VAULT" --source-root /home/boxp/.codex-task-board \
  --dry-run --json > /tmp/BOXP-433-repair-preview.json
```

dry-runは候補行・保持/除去理由となる属性、source-run、rev、ticket/board/after-board/source/helperのSHA-256を出します。vault/sourceにファイルを作らず、既存source guardと、設定されていればwriter lockを取得します。applyは`--dry-run`を外し、`--confirm`と、プレビュー値をそのまま渡す次の全引数が必要です。

- `--expected-rev`
- `--expected-ticket-sha256`
- `--expected-board-sha256`
- `--expected-after-board-sha256`
- `--expected-source-sha256`
- `--expected-helper-sha256`

競合時は拒否して再調査します。票本文/担当/rev/完了日付は変更しません。Boardの古い1行だけをatomic renameで除き、`.task-board-repair-audit.edn`へprepared/appliedのhashを保存します。preparedだけならbefore/after hashを読戻して実状態を判断し、台帳を直接編集しません。同じプレビューの再適用はBoardがafter hashと一致するときだけno-opです。applyの結果だけで他replicaへの到達を判断せず、実利用入口のhashと433/432/425/active票を読戻します。

## Codex Request Workflow

- Backlog: requirements grooming request. Keep the card in `Backlog`, set `assignee: codex`, and append the request to Notes.
- Ready: implementation start request. Keep the card in `Ready`, set `assignee: codex`, and append the request to Notes.
- Blocked: retry or blocker re-check request. Keep the card in `Blocked`, set `assignee: codex`, and append the new condition to Notes.

Lane contract (BOXP-395): there is no Review lane. PR code review and the runner's gates remain.

- Ready: approved and runnable, with an assignee and a next action.
- In Progress: actual work, including code review, fixes, merge, and approved deployment and verification. A run ending does not end the work.
- Blocked: cannot continue alone (new Owner decision, owner-only acceptance, missing permission, external dependency, unrecoverable failure or retry limit). Notes must give the reason, required input, who resolves it, and the next action. `PR created`, `reported`, or fixable review findings are not blockers.
- Done: the original goal is demonstrated. A merge alone is not deployment or acceptance. Work closed as obsolete or moved to a successor says so with the reason and successor.
- Waiting (BOXP-883, on since 2026-12-01): the card waits for a machine-checkable condition (a time `wait::until=` or other tickets reaching Done `wait::for=`) with exactly one wait record. The assignee stays the agent that resumes. The runner moves it back to Ready once when every condition holds; nobody is notified on entering Waiting or on the automatic resume. Only when a dependency is still open at the deadline (or the record is broken) does the runner move it to Blocked (assignee boxp) and send one notification. Waiting is not "the Owner must act": do not count Waiting cards as tickets needing the Owner, and do not relay them.
- This helper never moves a card into Waiting itself (`--lane Waiting` is refused). To put a ticket into Waiting from a conversation, use `request-wait` below: the runner registers the wait with its own `wait-reserve`. Editing a Waiting ticket without `--lane` keeps the lane, `rev::` and `wait::`; `--lane Ready|Blocked|...` moves it out and the runner cancels the record on its next sweep. Use `list --lane Waiting` to see them. Cards moved by the migration carry a `[BOXP-883 移行]` Note and produce no event.

### 会話からの待機登録（request-wait、BOXP-996）

本人が会話で「BOXP-N は 12/5 9時まで待って claude-opus で再開」「BOXP-N は BOXP-M が終わったら再開」のように頼んだら、Codex への中継票を作らずに `request-wait` で票に待機登録依頼を書きます（仕様: vault `Projects/task-board-waiting-lane/spec.md` 15 章）。

```bash
"$TASK_BOARD_HELPER" request-wait BOXP-55 --vault "$OBSIDIAN_VAULT_PATH" \
  --until 2026-12-05T09:00:00+09:00 --assignee claude-opus --by hermes-agent --reply-id <本人返信 id> --json
"$TASK_BOARD_HELPER" request-wait BOXP-55 --vault "$OBSIDIAN_VAULT_PATH" \
  --for BOXP-60,BOXP-61 [--deadline 2026-12-10T00:00:00Z] --assignee claude-opus --by hermes-agent --json
```

- 受け付ける票: カードが Ready、または Blocked で担当 boxp（票とカードが同じ rev）。In Progress・Waiting・Backlog・担当がエージェントの Blocked は拒否します。Waiting の条件を変えたいときは、先に本人の判断で Ready/Blocked へ戻してから依頼します。
- `--until`（ISO-8601、オフセット付き）と `--for`（最大 5 票）の少なくとも一方。`--deadline` は `--for` のときだけ。`--assignee` は再開担当（runner が対応するエージェント名）。`--by`・`--reply-id` は空白なし。
- helper は盤・rev・レーン・担当を変えず、frontmatter `wait_request` と Notes `待機登録依頼: id=wr-…` だけを書きます。runner が次の tick（通常 1〜2 分、同期を含む）で正規の `wait-reserve` として適用し、Waiting へ移します。runner が依頼を読んだ後の Ready 票は run を始めません。ただし Hermes の vault は runner の vault と同期でつながるだけなので、依頼が runner に届く前に run が始まることがあります（そのときは `refused`・`run-started` で閉じ、run の後にも適用されません）。
- helper の成功（`state=pending`）は**未確定**です。本人には「依頼しました（未確定）」とだけ伝え、「Waiting に登録しました」とは言いません。
- 依頼の後は `show BOXP-55 --json` の `wait-request` を読み戻して本人に伝えます: `state=pending`（まだ runner が読んでいない、または run 中・同期の途中など一時的な理由で runner が次の tick に回した、未確定。1 時間以内に決まらなければ `expired`）、`applied`（ここで初めて登録済み。Waiting、`wait` が待機記録 id）、`refused`（`reason` が理由。`stale`=依頼の後に票が動いた、`expired`=1 時間以内に処理されなかった、`run-started`=依頼が届く前に run が始まった、`invalid-at`=依頼時刻が不正、他は runner の条件検査の理由）。拒否・適用とも本人通知は出ません。
- 同じ依頼は一度だけ適用されます。`pending` の間は新しい依頼を書けません。拒否されたら理由を直して新しく依頼します。待機の取消は runner の `wait-cancel`、または本人の判断でカードを動かす（runner が次の sweep で記録を取り消す）。
- 自分の run の票（`CODEX_TASK_BOARD_RUN_ID` の票）からは依頼できません（run は結果マーカー `TASK_BOARD_RESULT: waiting` で待ちます）。

The Task Board runner specification is the operational source for lane behavior:

```text
Projects/codex-task-board-runner/spec.md
```

### Codex assignee と reasoning level

既存の `codex`、`codex-sol`、`codex-full`、`codex-terra`、`codex-mini`、`codex-astra` はそのまま使用できます。割当先モデルは次のとおりです。

- `codex` / `codex-terra`: `gpt-5.6-terra`（既定、コスト重視）
- `codex-sol` / `codex-full`: `gpt-6.1-sol`（高難度タスク向け）
- `codex-mini`: `gpt-5.6-luna`（軽量）
- `codex-astra`: `gpt-6.3-astra`（最高性能・最高コスト）

これらには必要に応じて `-minimal`、`-low`、`-medium`、`-high`、`-xhigh` を付加できます。ただし `codex-sol` / `codex-full` は `-low`、`-medium`、`-high`、`-xhigh` のみ、`codex-astra` は `-low`、`-medium`、`-high` のみ有効です。例えば `assignee: codex-sol-high` は `gpt-6.1-sol` を選び、Codex CLI に `model_reasoning_effort=high` を明示します。

サフィックスなしの既存名は runner から reasoning を強制せず、Codex の既存設定を使います。未知のベース名または許容外の suffix は実行対象になりません。`fable` は reasoning suffix を受け付けず、従来どおり `fable` のみが有効です。

### localllm assignee（文書更新専用、BOXP-277）

`assignee: localllm` は lolice の local-llm（llama-server, Gemma 4 `gemma4-26b`）で **vault 内ノートの限定更新だけ** を行う経路です。コード変更・PR・shell 実行は行いません。次の条件を満たす票だけが実行されます。

- frontmatter に `docs-target: <vault 相対 path.md>`（カンマ区切りで最大 3 件）を明示する。未設定の票は `Blocked` に理由付きで停止します。
- `docs-target` は runner の許可 root（既定 `Projects/task-board-localllm-docs/pilot`、env `CODEX_TASK_BOARD_LOCALLLM_DOCS_ROOTS`）配下の Markdown で、`..`・symlink・vault 外は拒否されます。
- 多数の資料を参照して別ノートを更新する依頼は、frontmatter に `docs-sources: <参照フォルダ or ノート（vault 相対、カンマ区切り）>` を書く。runner は資料群の index（path / タイトル / 見出し）だけを model に渡し、model の search（語句一致）と節単位の read を有限回（既定 6 回・根拠 14,000 字）中継してから編集させる。資料は読み取り専用で、参照許可 root（既定 `Projects/task-board-localllm-docs` 配下、env `CODEX_TASK_BOARD_LOCALLLM_READ_ROOTS`）外・symlink は拒否。採用した事実の出典（読んだノートの path）が無い提案は適用されず、結果の Notes に出典と調査量（回数・読んだ資料）が記録される。
- 対象レーンは Ready / In Progress / Blocked。Backlog の groom は行いません。適用済みの票を Blocked または Ready のまま再割当すると Notes 末尾の指示で改稿します。
- 結果は常に `Blocked` で、変更を適用済みなら本人確認待ち（担当 `boxp`）、未適用ならその理由を Notes に記します。`Done` にはなりません。model に到達できない場合も cloud agent へは切り替えません。
- 変更は構造化差分（節の差替え / 追記 / 一意テキスト置換）だけで、frontmatter 不変・編集範囲外のリンク保持・コードフェンス整合・競合（base hash）検査・原子的保存を runner が強制します。
- 変更は対象ノートへ **通常の Markdown として直接反映** されます（BOXP-306。HTML コメントの review マーカー・`localllm-unreviewed` の未確認印・専用の採用 / 取消コマンドはありません）。内容は Owner が Obsidian で確認し、戻したい場合は Obsidian の履歴機能で戻します。`localllm-accept` / `localllm-rollback` は廃止済みで、実行しても案内を出すだけで何も書きません。
- 証拠は run ディレクトリの `localllm-audit.edn` / `llm-evidence.edn`（非秘密メタのみ）。run ディレクトリの `backup/` は書込途中の失敗・中断 run を runner 自身が元に戻すための一時保全で、操作用ではありません。
- モデル選択（BOXP-294）: 既定は runner 設定のモデル（`gemma4-26b`）。lolice の local-llm が `models.ini` で配信している別の model id を使う票は frontmatter に `docs-model: <model id>` を書く（例 `docs-model: qwen38-27b`）。runner は実行前に llama-server の `GET /v1/models` 一覧と照合し、無い id・許可外の id（env `CODEX_TASK_BOARD_LOCALLLM_MODELS` を設定した場合）はモデルを呼ばずに `Blocked` にする（既定モデルへ黙って切り替えない）。使った model id は結果の Notes（`model=`）・`localllm-audit.edn`（`:model-resolution :declared|:default`）・`llm-evidence.edn`（サーバーが返した model も記録）に残る。同じ票の提案ノートを改稿する再実行は、ノートを生成した model と違う既定モデルに黙って変わることはない（`docs-model` が読めず既定になる場合はモデルを呼ばず `Blocked`。意図的に変えるなら `docs-model: <別の id>` を明記する）。llama-server は `--models-max 1` のため、別 model を選んだ票の実行中は既定モデルがアンロードされ、次に既定モデルの要求が来たときに再ロードされる（数十秒〜2 分の追加待ち）。

依頼例（Ready レーン）:

```text
assignee: localllm
docs-target: Projects/task-board-localllm-docs/pilot/runbook.md
docs-sources: Projects/task-board-localllm-docs/refs   # 任意: 多数資料から更新するとき
docs-model: qwen38-27b                                 # 任意: 既定（gemma4-26b）以外の配信 model を使うとき
```

Summary / Context に「どの節を、どの事実で、どう変えるか」を具体的に書きます。曖昧な依頼は model が `needs-human` を返し `Blocked` になります。設計・評価・採否は vault `Projects/task-board-localllm-docs/README.md` を参照。

#### 設定提案 mode（`docs-mode: propose`、創作設定の加筆案）

既存の設定資料（世界観・人物・年表・決定記録）を参照して **新しい設定の案** を別ノートへ書き足す用途は、frontmatter に `docs-mode: propose` を加えます（既定の `transcribe` は資料にある事実の転記専用で、資料に無いことは書きません）。

- model は資料を調査したうえで「参照した既存設定（読んだ資料の出典付き）」「新規提案」「矛盾・要確認」「人への質問」を返し、runner が対象ノートの末尾に **`## 提案（未承認）BOXP-N` 節を 1 つだけ** 追加します。既存本文（canon）は構造上変更されず、未承認の案が自動で canon になることはありません。採用するときは人が本文へ反映して節を削除します。
- 同じ票を Blocked または Ready のまま再割当すると、Notes 末尾の指示で案を改稿し、同じ節を置き換えます（節が増えない）。
- 「資料に無い」は停止理由になりません。`needs-human` になるのは対象の人物・事物が判別できない依頼、設定提案でない依頼（ファイル操作・チケット操作・秘密情報）、canon 本文そのものの書き換え・削除だけを求める依頼です。
- 案と根拠を照合する自動検査を 1 回行い、見つかった食い違いは「（自動検査）」付きで矛盾・要確認に入ります（人の確認を置き換えるものではありません）。
- 出典は runner が実際に読んだ資料の path だけ、架空ノートへの wikilink は平文化されます。`docs-target` は 1 ノートだけ（未存在なら提案節だけの新規ノート）。`docs-sources` を省略した票は runner 設定の既定 corpus（env `CODEX_TASK_BOARD_LOCALLLM_DEFAULT_SOURCES`、未設定なら調査なし）を使うので、毎回資料を列挙する必要はありません。

依頼例:

```text
assignee: localllm
docs-mode: propose
docs-target: Projects/task-board-localllm-docs/pilot/setting/characters/yui.md
docs-sources: Projects/task-board-localllm-docs/refs/setting, Projects/task-board-localllm-docs/pilot/setting   # 省略時は既定 corpus
```

Summary には「誰の・何の設定案を・どのノートへ」を自然文で書けば足ります（例: 「ユイの冬祭り用の新しい衣装の設定を考えて、ユイのノートに加筆案として書いてほしい。普段の色遣いを引き継ぐこと」）。

## Failure Handling

If the helper refuses a change, report the exact command and error. Common causes are missing ticket files, malformed frontmatter delimiters, missing board lanes, or multiple board cards for one ticket. Prefer `show` and `list --json` to inspect state before retrying.


## Hermes での実行

Hermes への `kubectl exec` は root で動くため、書き込み系コマンドは `--dry-run` を含め拒否されます。root が lock や vault のファイルを作ると gateway が書き込めなくなるためです。次のように Hermes ユーザーに切り替えて実行してください。

```sh
kubectl -n hermes-agent exec deploy/hermes-agent -c hermes-agent -- /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb <command> ...
```

`--vault "$OBSIDIAN_VAULT_PATH"` を指定する場合は、変数をコンテナ内のシェルで展開します（例: `kubectl ... -- sh -c 'exec /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb list --vault "$OBSIDIAN_VAULT_PATH"'`）。

## 動的TODO

追加要件は Notes への append-note ではなく `bb bin/task_board_todos.bb add ID --vault VAULT --required --text 本文 --source 発信元` で登録する。任意なら `--optional` を使う。Plan の行頭に `- [ ] TD-01【必須】本文` を置き、字下げの `AC:`・`優先度:` と、実施時の `証拠:` を添える。`【任意】` と `【取消】` も使える。TODO は権限を与えない。`--id` は `TD-数字` のみ受け付ける。`--id` なしの `add` は、同じタグ・同じ本文の項目が指定した `AC`/`優先度` をすべて持つ場合だけ再送として何もしない。それ以外の条件を指定すると新しい ID の項目として保存する。既存項目の条件は書き換えないので、古い条件を外すときは元の項目を `cancel` する。

`status ID --vault VAULT` で版と差分を確認し、frontmatter の `todo_state` でも件数を確認できる。変更は `change ID TD-01 --vault VAULT --source 発信元`、取消は `cancel ID TD-01 --vault VAULT --reason 理由 --source 発信元` を使う。受領は `ack --rev 版`、完了は `done ... --evidence 証拠` で記録する。内容を変更した項目のチェックと証拠は外れるので、新しい内容で実施し直す。必須を見送る場合は Owner の判断を求める。

通知は即時ではなく、開始時、次のツール境界、終了判断時、または次の run で届く。Done や Blocked の票に追加した場合は `update --lane Ready` でカードを移動して再開する。

## Conditions（作業中ずっと有効な条件）

承認の範囲、してはいけないこと、他票との取決めなど「後の run にも守らせること」は、Notes に書くだけにせず、票の `## Conditions` 節に項目として登録する（BOXP-588）。Notes は経緯の記録で、条件の置き場所ではない。Summary は目的、Acceptance Criteria は完了の条件、実装すれば終わる要件は TODO（TD）に書く。

| 種別 | 意味 | 登録できる発信元 |
|---|---|---|
| `承認` | Owner が許した範囲。Owner の返答（`--reply-id` か `--event`）に結び付くものだけ | `--source` が Owner の経路（`hermes-agent`・`owner`・`boxp`）のとき。runner が起動した担当の process（環境変数 `CODEX_TASK_BOARD_RUN_ID` がある）からは命令が拒否する |
| `制約` | してはいけないこと、範囲の限定、他票との取決め、止める条件 | 誰でも |
| `要確認` | 今も有効か判断できないもの。制約として扱われる | 誰でも |
| `取消` | 無効になった項目。行は消えず、理由と取り消した発信元が残る | 登録した発信元か Owner の経路。Owner 由来の項目は Owner の経路から（担当の process からは命令が拒否する） |

- 登録: `bb bin/task_board_todos.bb conditions add ID --vault VAULT --kind 制約 --text 本文 --source 発信元 [--reply-id R | --event E] [--note-at "Notes の日時"]`
- 取消: `bb bin/task_board_todos.bb conditions cancel ID CD-01 --vault VAULT --reason 理由 --source 発信元 [--reason-kind 取消|置換|履行済み] [--replaced-by CD-02] [--reply-id R]`
- 一覧: `bb bin/task_board_todos.bb conditions list ID --vault VAULT`
- 現状の受入れ: `bb bin/task_board_todos.bb conditions accept ID --vault VAULT --reason 理由 --source hermes-agent [--reply-id R | --event E]`

Owner の返答を票へ記録するときは、今までどおり Summary の更新と Notes への追記を行ったうえで、返答のうち承認に当たる部分を `承認`（`--reply-id` 付き）、取次ぎの際に足した注意（「これは停止の承認ではない」など）を `制約` として登録する。迷うものは `要確認` にする。内容を変えるときは書き換えず、新しい項目を登録してから古い項目を `--reason-kind 置換 --replaced-by 新しい ID` で取り消す。行を手で消したり書き換えたりしない。

項目は新しい権限を与えない。Conditions と他の節が食い違うときは狭い方に従う。登録や取消は TODO と同じ版（`status` の rev）を変えるので、作業中の担当には次のツール境界で届き、受領（`ack`）されるまで done / blocked の結果は保留になる。Hermes は担当の run が動いている間でも登録・取消してよい（命令が拒否するのは担当の process からの実行で、run の時間帯ではない）。

読めない行（形が違う、本文が空、ID の重複、ID が無い・数字でない、箇条書きでない文や code fence。Conditions 節には項目行とその子の行だけを書く。ID の無い行は `LINE-n` と表示される）や、Owner の返答（`reply_id` / `event`）が無い `承認` が票にある間は、担当の done は保留になり、merge・配備の命令は拒否される。担当は blocked を返してくるので、Owner の経路で直す: 読めない行は本文を保ったまま形を直し、返答のない `承認` は `conditions cancel` で取り消して、必要なら Owner の返答を付けて登録し直す。

`conditions add` と `conditions cancel` は、書いた項目の hash を票の front matter `conditions_seal` に記録する。Conditions 節がこの記録と違う間（命令を通さずに項目が消された `CD-NN:removed-outside-commands`、書き換えられた・手書きで `取消` にされた・由来を変えられた `CD-NN:changed-outside-commands`、足された `CD-NN:added-outside-commands`）、担当の done は保留になり、merge・配備の命令は拒否される。担当は blocked を返してくるので、Owner の経路で次のどれかを行う。

- 元に戻す: 項目を命令が書いたとおりの行に戻す（Notes の `Conditions add CD-NN…` / `Conditions cancel CD-NN…` の行に登録時の本文がある）。戻れば報告は消える。
- 取り消す: 手書きの項目を `conditions cancel` で取り消す（Owner の経路からは、記録と違う行もそのまま取り消せる）。
- 受け入れる: Owner に確かめたうえで `conditions accept` を実行する。Conditions 節は変えず、今の節を新しい記録にする。受け入れた違いは Notes に 1 行残る。読めない行の形を手で直した後もこれを実行する。

`conditions accept` は Owner の経路（`--source` が `hermes-agent`・`owner`・`boxp`）で、`CODEX_TASK_BOARD_RUN_ID` の無い process からだけ動く。`conditions_seal` を手で編集しない。

この検査が見つけるのは誤りと Conditions 節だけの手編集で、`conditions_seal` も一緒に書き換えた・消した変更は見つけない。`conditions_seal` がまだ無い票（この検査より前に登録した票）は、次に `add`・`cancel` が項目を書いた時点、または `accept` を実行した時点の節が最初の記録になり（同じ内容の `add` の再実行は何も書かず記録も作らない）、それまでは検査されない。Owner の返答は今までどおり Notes にも残す。発信元は `--source` に書かれた名前で判定するので、命令の拒否は誤りを止めるもので、偽った発信元までは防がない。

古い Notes が担当の prompt から省かれるのは、移行が済んで runner の一覧（`CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS`、既定は BOXP-241 だけ）に入っている票の、front matter `conditions_through` までに書かれたエントリだけである。それ以外の票は全文のまま渡る。省かれる票でも、Conditions が命令の書いたとおりでない間（上の報告がある間）は全文に戻る。したがって、そういう票で Owner の返答を記録するときは、承認と注意を必ず Conditions に登録する（Notes への追記も今までどおり行う。`conditions_through` より後の Notes は全文で渡る）。`conditions_through` は `bb bin/task_board_todos.bb conditions checkpoint ID --vault VAULT --through UTC時刻 --reason 確かめた内容 --source 発信元` で進め、手で編集しない。票を一覧に足すのは、その票の移行（抽出と別担当の独立確認）と Owner の承認の後である。

## ゲート失敗予算

累積失敗による停止は ticket pool（実 PR 数×10、未登録時は10、および ticket grant）で判定する。PR の失敗回数・旧上限・旧 grant は監査用であり、PR 単独の上限到達では停止しない。`gate-budget-status BOXP-N` の PR `:legacy-limit-reached?` は旧上限到達、`:exhausted? false` は停止条件でないことを示す。再開時の追加枠は ticket に付与する。CI・レビュー gate、同一 PR の別 ticket 同時実行排他は維持する。
