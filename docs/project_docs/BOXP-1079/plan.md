# BOXP-1079: shellcheck 0.12 の新警告への対応

## 背景
#16310 で shellcheck を v0.12.0 に上げてから、必須チェック lint-shell と actionlint が
新しい警告 SC2337 / SC2336 / SC2115 で失敗している（main a900e192d）。

## 方針
- SC2337（pipefail 下で `cmd | grep -q` の終了コードが競合する）:
  `cmd | grep -q PAT` を `grep -q PAT < <(cmd)` に書き換える。
  - `grep -q` が先に終わると前段が SIGPIPE で落ち、pipefail で一致していてもパイプライン全体が失敗し得る。
    プロセス置換なら前段の終了コードは判定に入らないため競合が消える。
  - `cmd | grep PAT >/dev/null` は採らない。GNU grep は出力先が /dev/null だと `-q` と同じく
    最初の一致で終了するため、lint は通るが競合が残る（`seq 1000000 | grep 5 >/dev/null` が pipefail 下で 20/20 失敗、
    `grep -q 5 < <(seq 1000000)` は 0/20 失敗を確認）。
  - 判定の意味: 一致すれば真・しなければ偽は変わらない。前段のコマンド自体の失敗は判定に使わなくなる
    （否定形 `! cmd | grep -q` は従来も前段失敗で真になっていたので変わらない）。
- SC2336: `cp -r` を `cp -R` に（GNU coreutils では同じ動作）。
- SC2115: `rm -rf "$tmp_in/root"` を `"${tmp_in:?}/root"` に（`$tmp_in` は mktemp -d 済みで空にならない）。
- disable や shellcheck 0.11 への戻しはしない。

## 確認
- shellcheck v0.12.0 + shfmt v3.15.0 で `scripts/lint-shell.sh` が成功。
- actionlint v1.7.12 + shellcheck v0.12.0 で `actionlint -config-file .github/actionlint.yaml` が成功。
- 変更したシェルは `bash -n` で構文確認。テストスクリプト本体は PR の CI で実行。

Spec-first / Lean / TLA+: lint 警告への機械的な書き換えで新しい挙動規則がないため不要。
