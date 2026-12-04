# BOXP-978: plan ファイルを公開 Artifacts に置かず非公開 S3 で受け渡す

正本の仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §10（R16〜R27、例 Q1〜Q19）と §2・§3（特権 plan の base 制限、例 E10〜E14）。
旧方針（全 target の plan 一律停止、PR #16064）は本人が撤回しクローズ済み。再開・再作成はしない。

## 目的

tfaction（v2.3.5）は `plan_file_s3` 未設定のため、plan のたびに tfplan.json / tfplan.binary を公開 Artifacts に上げている。
どちらも prior_state 由来で SSM 値などの秘密を含みうる。plan/apply・drift を止めずに、plan ファイルを公開遮断した S3 で受け渡す。

## 仕組み

- plan: `plan.out` を `s3://boxp-arch-tfaction-plan-file/tfaction_plan/<run id>/<attempt>/<target>/plan.out` へ PutObject。
  公開 Artifacts には非秘密のメタ（bucket・key・SHA-256・summary・plan_hash）だけ。JSON はどこにも上げない。
- apply: 既存の照合（plan run の head SHA = PR head SHA）で選んだ run のメタを読み、S3 から取得して SHA-256 を照合（不一致なら停止）。

## 段階（2026-12-03 改訂: レビュー S1/S2 対応、仕様 R21・R23）

公開 Artifacts に秘密入り plan が新たに出る移行期間を作らないため、設定（PR-B）を先に入れ、バケット（PR-A）を後に apply する。
PR-A を先に入れると、PR-B までの間に `terraform/aws/longhorn`（SSM SecureString を管理）などの plan が従来どおり json/binary を公開しうるため。

1. PR-B（CI 定義変更 = 特権 plan が走らず、本人確認後にマージ）: `tfaction-root.yaml` の各 target group に `plan_file_s3`（bucket・`tfaction_plan/`）を設定（root には置かない。tfaction は wd → group → root の順に解決するため、root に置くと tfaction target にも効く）。
   `terraform/aws/tfaction` だけは `terraform/aws/**` より前の専用 target group に置き `plan_file_s3` を付けない（tfaction は最初に一致した group を使う。この target の state は IAM・S3 設定だけで秘密を含まない）。
   設定のテスト `tests/plan-file-s3/test-root-config.bb`（Q12/Q12b、tfaction.yaml を持つ全 target の実効値を確認）を同梱。
2. 切替（仕様 R24、レビュー S1 対応）: PR の plan は event 時点のマージコミットの設定で最後まで走るので、PR-B の直前に始まった run はマージ後も旧設定で json/binary を公開しうる。そこで旧設定の run が走っていない・始まらない状態を作ってからマージする。
   1. `gh workflow disable test.yaml` と `gh workflow disable schedule-detect-drifts.yaml`（新しい plan run を起こさない。apply は `apply.yaml` で止まらない）。
   2. 両 workflow について `gh api --paginate repos/boxp/arch/actions/workflows/<file>/runs` で全ページを取得し、`status` が `completed` 以外（`requested`・`queued`・`pending`・`waiting`・`in_progress` を含む）の run をすべて `gh run cancel`、同じ取得をやり直して 0 件を確認（待って完了させると旧設定で公開されるので待たない）。cancel した run は Re-run しない（旧設定で走る）。
   3. PR-B をマージ → 続けて PR-A（本 PR）をマージ → `apply.yaml` の apply 成功を確認。無効化中なので、PR-B 後に他 target の plan が fail-closed で失敗し続ける期間も生じない。
   4. 再有効化の前に、base が `main` 以外の open PR が 0 件であることを確認する（下記「旧ブランチを base にした PR」、R27 (b)）。両 workflow を `gh workflow enable`。無効化中に event があった PR は一覧にし、新しい push で plan し直す。
   - 開始条件: 手順 1 の前に base が `main` 以外の open PR が 0 件であることを確認する（R27、本人決定 CD-10）。旧 run の再実行（R28）は本人方針 CD-09 により後続対応とし、切替の前提にしない（旧 run は Re-run しない）。
   - 中止条件: 手順 2 で 0 件にできない／手順 3 の apply が失敗 → 無効のまま止めて本人に報告（公開に戻して迂回しない）。
   - 無効化は本人了承（CD-06）のうえ切替の数分〜十数分だけで、撤回済みの一律停止ではない。
3. PR-A（本 PR）: `terraform/aws/tfaction` に
   - バケット（Block Public Access 4 項目、ACL 無効、SSE-S3、バージョニング有効、`tfaction_plan/` の現行版・非現行版とも 30 日失効）
   - バケットポリシー: 非 TLS 拒否／object 読み取りは apply ロール以外を明示 Deny（plan ロールは ReadOnlyAccess を持つため）／`s3:PutObject*` は plan ロール以外を明示 Deny（Delete 系は Deny しない。既存の AdministratorAccess を持つ apply ロールは TLS 経由で object と版を削除できる）
   - plan ロールに `tfaction_plan/*` への `s3:PutObject` だけの inline policy（apply ロールは既存の Administrator のまま変更なし）。読み取り Deny のバケットポリシーとバージョニングに `depends_on` し、それらより先に書き込み権限が付かないようにする（R26）
   - CI 定義（`.github/**`、`tfaction-root.yaml`）には触れない（触れると特権 plan が走らず apply できない）。
   - この PR の tfaction target の plan だけは公開 Artifacts に出る（IAM・S3 設定のみで秘密を含まない）。
4. PR-A の apply 成功を確認（以後、他 target の plan は S3 に保存される）。
5. 合成データ確認: 実秘密でない canary 値を state に持つ確認用 target の PR で、公開 Artifacts に `terraform_plan_json_*`・`terraform_plan_file_*` が無い（判定用の `tfaction-plan-result-*` などメタ以外の既存成果物は許容）・全公開成果物に canary が含まれない・マージ後 apply が S3 取得と hash 照合に通ることを確かめる。
6. 結果と残る公開経路を BOXP-937 へ報告。

## 書き込み権限の範囲（レビュー S2 対応、仕様 R23・R25）

- 上書き禁止をバケットポリシーで強制できない: tfaction v2.3.5 の `uploadPlanToS3` は `PutObjectCommand` に `IfNoneMatch` を付けない（最新 main も同じ）ので、`s3:if-none-match` を必須にすると全 plan の保存が失敗する。plan ロールは全 PR branch で共有で、IAM で run 単位の key に絞る主体（session tag 等）もない。
- よって残るのは「push 権限を持つ者が自分の branch の run から別 run の key を上書きし、その PR の apply を hash 不一致で止める」可用性への影響だけ。
  - 機密性・完全性は守られる: apply は head SHA 照合で選んだ run のメタの key だけを読み SHA-256 を照合するので、上書きされた plan は apply されない。plan ロールは GetObject を拒否される。
  - 新しい能力ではない: 同じ主体は既に state バケットの `*.tflock` への PutObject/DeleteObject（terraform-aws-tfaction v0.2.5 `lock_terraform_state`）で lock を置き任意 target の apply を止められ、ReadOnlyAccess と terraform plan で SSM 値も読める。
  - 回復: 影響を受けた PR の plan を新しい attempt で実行し直し（key に attempt 番号が入るので別 key）、apply を再実行する。上書き前の版はバージョンとして 30 日残り調査に使える。
- 本人了承済み（2026-12-03、チケット BOXP-978 Conditions CD-06「案A」）: この可用性の残余（照合不一致時に apply が安全側に停止し、新しい attempt で再 plan が必要になりうる）を受容し、R24 の切替手順の範囲で進める。代替案（tfaction に If-None-Match 送信を追加して上書き禁止）は方式変更のため本チケットでは採らない。tfaction が If-None-Match を送るようになれば、バケットポリシーで上書きを禁止して閉じる。

## 対象外

一般権限の拡大、無関係な apply、既存成果物の削除、鍵操作、tailscale/lolice 個別停止（BOXP-937 §8）の解除。

## 残る経路（コードでは閉じない、報告対象）

- 旧 run の Re-run: 下記「後続対応: 旧 run の再実行」（R28、CD-09 で後続対応）。
- tfcmt の PR コメントの plan 出力（sensitive はマスクされる）は本対応の対象外。
- S3 の plan は 30 日で失効するが、Artifacts のメタは約 90 日残り、tfaction の apply は鮮度を見ない。30 日を超えて放置した PR をマージすると apply は S3 取得で安全側に停止する（公開には戻らない）。回復は再 plan。

## 旧ブランチを base にした PR（レビュー S1、仕様 R27、2026-12-03 本人決定 CD-10）

- `pull_request` の plan は PR のマージコミット（head と base の合成）の workflow と `tfaction-root.yaml` で走る。切替前に切られた同一リポジトリのブランチ（`plan_file_s3` なし）を base にした Terraform PR を push 権限者が作ると、旧設定で Longhorn などの json/binary が公開 Artifacts に上がりうる。
- 本人決定（CD-10）による扱い:
  - (a) 新しい設定では特権 plan を main 向けに限る。#16069 で `.github/scripts/ci-trust-decision.sh` に入力 `BASE_MAIN`（`github.event.pull_request.base.ref == 'main'`）を追加し、base が main 以外の Terraform PR は特権 plan を走らせず status-check を失敗させる（仕様 §2・§3 例 E10〜E14）。切替後に main から切られたブランチを base にした PR はこの判定を持つので閉じる。
  - (b) 運用: 切替前の旧ブランチを base にした Terraform PR は作らない。切替の前（段階 2 開始条件）と後（手順 4）に base が `main` 以外の open PR が 0 件であることを確認する。2026-12-03 時点で 0 件。
  - (c) 残余（後続対策、BOXP-937 へ返す）: 切替前に切られた既存の旧ブランチは旧 workflow を持つので (a) は効かない。旧ブランチ削除・plan ロールの OIDC 信頼条件変更・旧 run の再実行は今回しない（CD-10）。

## 後続対応: 旧 run の再実行（レビュー S1、仕様 R28、本人方針 CD-09 により今回の切替の前提にしない）

- 切替前の test.yaml の run（例: run 46935640697 attempt 1、2026-12-02、Longhorn の json/binary 成果物あり。2026-11-03 以降の test.yaml run は 1000 件以上）は再実行可能期間内にある。再実行は元の SHA・ref・設定（plan_file_s3 なし）で走るため、手順 2-4 の再有効化後に書込権限者が Re-run すると、秘密を含みうる plan が新たに公開 Artifacts に上がる。
- 無効化中の workflow の run は再実行できないが、再有効化で再び可能になる。main 側の設定変更では元 run の設定を変えられない。
- 本人方針（2026-12-03、Conditions CD-09）: 既に公開された成果物と旧 run 再実行による再公開の恒久対処は、今回の非公開化の後の別対応とし、その完了を今回の切替の前提にしない。今回は旧 run を再実行しない。旧 run・成果物の削除、SSM 値の rotate（鍵操作）、OIDC 信頼条件の変更は今回実施しない。
- 後続対応の選択肢（本チケット外で本人が決める）: (a) 旧 run・成果物の削除、(b) 公開済みでありうる SSM 値の rotate、(c) plan ロールの OIDC 信頼条件変更で旧設定 run の AWS 認証を拒否、(d) 旧 run を Re-run しない運用の継続。
## 検証

- `tests/plan-file-s3/test-policy.sh`（本 PR）: 仕様の Q1〜Q11・Q13・Q14 と R26 を簡略化した評価器で確認（実装前は失敗、実装後は全件成功。読み取り Deny を消すと Q1/Q2、バージョニングを `Suspended` にすると Q13、失効ルールの prefix を変えると Q14、`depends_on` を消すと R26 が失敗することも確認。Q13/Q14 は対象リソースのブロック内だけを検査）。
- `tests/plan-file-s3/test-root-config.bb`（#16069）: Q12/Q12b。
- `terraform fmt -check` / `terraform validate` 成功。
- Lean/TLA+: 不要（固定のポリシー文書と設定値の評価で、状態機械・並行の規則ではない。受け渡しの順序は tfaction 既存の head SHA 照合と hash 照合に依存し、本変更はそこを変えない）。
- 切替手順（R24）は run と merge の並行を扱うが、無効化＋cancel で 0 件を確認してからマージする順序で並行自体をなくす一回限りの手作業なので TLA+ は使わず、各段で `gh run list` の結果を記録して確認する。

## 反映後の確認（2026-12-03）

- #16069（bf6655d）→ #16068（8381dce）の順にマージ済み（本人）。`apply` run 47188827914 の `apply (terraform/aws/tfaction)` が成功（8 added, 0 changed, 0 destroyed）。
- 実 PR の plan（run 47189138929、`terraform/cloudflare/b0xp.io/video-rotator`）: 公開 Artifacts は `terraform_plan_meta_*` と `tfaction-plan-result-*` のみ。meta は `storage: s3`・key `tfaction_plan/<run>/<attempt>/<target>/plan.out`・SHA-256 を持つ。匿名の GET と一覧は 403。
- 合成データ確認（手順 5）: `terraform/aws/boxp-978-plan-canary` は `terraform_data` だけを使う確認用 target（provider・クラウド資源なし）。sensitive な canary 値は実秘密ではない。確認すること:
  1. この PR の plan run の公開 Artifacts に `terraform_plan_json_*`・`terraform_plan_file_*` が無く、全公開 Artifacts と PR コメントに canary 文字列が無い。
  2. マージ後の apply が meta の key で S3 から plan を取得し hash 照合に通って成功する。
  3. 確認後、この target は `destroy: true` の別 PR で片付ける。
- Lean・TLA+ は使わない: 外部（GitHub Actions・S3）の応答で決まる確認手順で、状態機械として述べる規則がないため。

## 合成データ確認の結果（2026-12-03）

- #16078 の plan run 47190176539: 公開 Artifacts は `terraform_plan_meta_*` と `tfaction-plan-result-*` のみ、canary 文字列は全公開 Artifacts・PR コメント・run ログで 0 件。
- マージ後の apply run 47190991726: 公開 Artifact からは meta（378 bytes）だけを取得し、S3 から取得した `plan.out` を hash 照合のうえ `terraform apply`（1 added）。apply のログ・Artifacts（0 件）にも canary は 0 件。
- 片付け: #16079 で `destroy: true` にし、マージ後の apply run 47192879933 が S3 の plan を hash 照合して destroy（0 added, 0 changed, 1 destroyed）に成功。その後ディレクトリを削除（本 PR、削除のみで plan・apply は走らない）。
- 残る別経路（本対応の範囲外・BOXP-937 へ後続として返す）: destroy plan では `terraform_data` の state 値が sensitive 扱いされず、tfcmt の PR コメントと run ログに平文で出た（#16079 の run 47192087363）。plan_file_s3 は planファイル（json・binary）の公開を閉じるが、plan 本文の PR コメント・ログ経由で sensitive 扱いされない値が出る経路は残る。

## ルート集約・全展開（TD-03、2026-12-04、本人承認 CD-12、仕様 R29・R30）

- 変更: `tfaction-root.yaml` の root に `plan_file_s3`（bucket `boxp-arch-tfaction-plan-file`・key_prefix `tfaction_plan/`）を 1 か所だけ置き、各 target group の個別設定と `terraform/aws/tfaction` 専用 group（Artifacts 保存の除外）を削除した。`terraform/aws/tfaction` は `terraform/aws/**` に含まれ、自身の plan も S3 に保存する。tfaction v2.3.5 の解決順は `tfaction.yaml` → 最初に一致した group → root（`src/actions/get-target-config/index.ts`）。
- 前提（成立済み）: バケットと最小 IAM は apply 済み（run 47188827914）、他 target で非公開保存と受け渡しを合成 canary で確認済み（上記）。
- 自己依存と最悪時: バケット・バケットポリシー・plan ロールの PutObject・apply ロールの GetObject が壊れると、全 target（tfaction 自身を含む）の plan / apply が S3 で失敗して止まる（fail-closed、json/binary は公開しない）。直す PR の plan も同じく失敗するので CI だけでは直せない。この場合は次の手動復旧を行う（公開 Artifacts には戻さない）。

### 最悪時の手動復旧手順（R30）

1. 迂回しない: `plan_file_s3` を外す PR、公開 Artifacts への保存、plan なし apply、旧 run の Re-run はしない。失敗している PR は止めたままでよい（公開は起きない）。
2. 原因の確認: 失敗した run のログで、plan の PutObject か apply の GetObject のどちらが、AccessDenied / NoSuchBucket などで失敗したかを見分ける。
3. 本人の手元から復旧: AWS アカウント 839695154978 の管理者権限（本人の手元の認証情報。CI のロールは使わない）で main（修正が要るなら修正 PR の branch）を checkout し、
   `cd terraform/aws/tfaction && terraform init && terraform plan -out=<手元の一時ファイル>` で差分を確認してから `terraform apply <その一時ファイル>`。state は CI と同じ `tfaction-state` の `terraform/aws/tfaction/v1/terraform.tfstate`。plan ファイルは手元だけに置き、終わったら消す。
4. 確認: 修正 PR があれば新しい push で CI の plan を取り直し、plan が S3 に保存され `No changes` になること、マージ後の apply が S3 取得と hash 照合で成功することを見る。修正 PR がなければ、`terraform/aws/tfaction` へのコメントだけの変更 PR で同じことを見る。
5. 記録: 何が壊れ、何を手で適用したかをチケット Notes に残す。

### 検証と未実地

- `tests/plan-file-s3/test-root-config.bb`: 仕様の Q19〜Q22（root にあること・root 以外のどこにもないこと・tfaction target が除外されず `terraform/aws/**` を使うこと・tfaction.yaml を持つ全 target の実効値）。変更前の設定で 9 件失敗、変更後に全件成功。group に `plan_file_s3` を戻す変異で Q20 が失敗することも確認。
- この PR は CI 定義変更なので特権 plan は走らない。反映後に `terraform/aws/tfaction` のコメントだけの変更 PR で、plan が S3 に保存され（公開 Artifacts は meta と plan-result のみ）、マージ後の apply が S3 取得と hash 照合で成功する（No changes）ことを確かめる。
- 未実地: 手動復旧手順（R30）は本番のバケットや IAM を壊さないと再現できないため実地確認していない。本人の手元の管理者権限の有無も本 workspace からは確かめられない。
- Lean/TLA+: 不要（R29 は固定の設定値の解決で全 target を数え上げる直接テストで確かめる。R30 は人が一度だけ行う手順で状態機械・並行の規則がない）。
