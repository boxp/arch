# BOXP-787: Daily Hitohako Novel の本文を Gemini 4 Hydrogen Medium へ切替

## 目的

Owner 判断（試作比較で Hydrogen の方が読みやすく自然）に従い、codex cron の
`daily-hitohako-news-novel` の本文担当を Sonnet から、既存の Antigravity 定額契約の
`gemini-4-hydrogen-medium` に切り替える。挿絵経路（`generate-image.bb`）・時刻（05/12/20 時 JST）・
保存先（`小説草案/AI執筆/`）・他ジョブは変えない。従量 API・追加契約・別モデルへの自動代替はしない。

## 仕様: codex cron の `agy` runner

`jobs.edn` の job に `:runner "agy"` を書くと、`run-codex-cron.sh` は Antigravity CLI を次の形で起動する。

```
cd <workdir> && env -u <従量・API キー系の環境変数...> \
  agy --output-format text --settings '{"useG1Credits":false}' --disable-slash-commands \
      --print-timeout <CODEX_CRON_AGY_PRINT_TIMEOUT|45m> --add-dir <workdir> \
      [--dangerously-skip-permissions] [--model <model>] --print "<prompt 全文>"
```

- `--dangerously-skip-permissions` は `:bypass-approvals` が true（既定）のときだけ付ける。
- `--model` は `:model` があるときだけ付ける。
- 外す環境変数は task_board_runner.bb の `antigravity-stripped-env-keys` と同じ
  （`GEMINI_API_KEY` `GOOGLE_API_KEY` `GOOGLE_GENAI_USE_VERTEXAI` `GOOGLE_APPLICATION_CREDENTIALS`
  `AGY_ADC_AUTH` `AGY_ACCOUNT` `AGY_LLM_GATEWAY_URL` `AGY_LLM_GATEWAY_MODELS` `AGY_BUSINESS_PAYGO_TIER`）。
  そのほかの環境変数はそのまま渡す。
- `useG1Credits=false` はこのセッションだけの設定で、枠を使い切った後に AI クレジットを使わない。
- stdout は `stdout.log` に書き、`last-message.md` にも写す。`metadata.env` / `summary.edn` の runner は `agy`。
- agy の exit code はそのまま job の exit code になり、0 以外なら `:status :error`。
- `:profile`（`CODEX_CRON_PROFILE`）を指定すると exit 2（codex runner 専用）。

例:

| 入力 | 期待 |
|---|---|
| bypass=true, model=gemini-4-hydrogen-medium, `GEMINI_API_KEY` あり | `--dangerously-skip-permissions --model gemini-4-hydrogen-medium` 付きで起動、`GEMINI_API_KEY` は agy に渡らない、`:status :ok` |
| bypass=false, model なし, `CODEX_CRON_AGY_PRINT_TIMEOUT=10m` | 自動承認なし、`--model` なし、`--print-timeout 10m` |
| agy が exit 3 | job も exit 3、`:status :error` |
| `CODEX_CRON_PROFILE=p` | exit 2 |

Lean モデル: 対象外（状態や順序の規則がない、入力から引数を決める1回きりの処理で、直接のテストで十分）。

## 作業

1. `docker/codex-workspace/cron/run-codex-cron.sh` に `agy` runner を追加（本 PR）。
2. テスト `tests/codex-workspace/codex-cron-agy-runner-test.sh`（偽 agy で引数・環境・記録を検査）を CI に追加。
3. merge → codex-workspace image 再ビルド → lolice の digest 更新 → Pod 反映を待つ。
4. 反映を確認してから vault の `Infrastructure/Codex Cron/jobs.edn` の当該 job を
   `:runner "agy" :model "gemini-4-hydrogen-medium"` に変える（反映前に変えると未対応 runner で exit 2 になり小説が出ないため）。
5. 初回の定期実行で、`metadata.env` の runner/model、agy の CLI ログの `label="Gemini 4 Hydrogen (Medium)"`、
   小説・挿絵・リンクの出力を確認する。

## 設定誤りの対処（プロンプト側、vault）

試作で見つかった誤り（話者の取り違え・紗那の髪色・着想元 URL がトップページ）に対し、
`Infrastructure/Codex Cron/prompts/daily-hitohako-news-novel.md` に以下を足した（モデルに依らず有効）。

- 書く前に、登場する既存キャラの一人称・語尾・呼び方・髪・目・衣装をキャラ設定から確かめる。
- 保存前に全文を読み返し、台詞の話者と口調の一致、外見描写と設定の一致を確認して直す。
- 着想元 URL は個別記事のものにする。

## ロールバック

`jobs.edn` の当該 job を `:runner "claude" :model "sonnet"` に戻す（runner 追加はそのまま残してよい）。
