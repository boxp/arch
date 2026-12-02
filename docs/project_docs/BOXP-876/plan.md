# BOXP-876: b0xp.io / hitohako.b0xp.io を Pages から Workers Static Assets へ移す計画

作成: 2026-12-01 claude-fable（調査と計画のみ。TD-01 により実装・PR・配備は行っていない）
引き継ぎ先: claude-opus（同じ票）
基準: boxp/arch `origin/main` fb4992960

## 1. 現状（調査で確かめた事実）

| サイト | 公開 URL | Pages project | 配備 | 保護 |
|---|---|---|---|---|
| portfolio 本番 | b0xp.io / www.b0xp.io | `shanghai`（手動作成、Terraform 管理外。`shanghai-4t4.pages.dev`） | `deploy-portfolio.yml` の `deploy-production`（main push） | なし（公開） |
| portfolio stage | portfolio-stage.b0xp.io | `boxp-portfolio-stage` | `deploy-portfolio.yml` の `deploy-stage`、`deploy-portfolio-stage.yml`（手動、任意ブランチ、stage だけ） | Access 本人限定（custom domain と `*.pages.dev`） |
| hitohako 本番 | hitohako.b0xp.io | `boxp-hitohako` | `deploy-hitohako.yml` の `deploy-production`（main push） | なし（公開） |
| hitohako stage | hitohako-stage.b0xp.io | `boxp-hitohako-stage` | `deploy-hitohako.yml` の `deploy`（main push / 任意ブランチの workflow_dispatch） | Access 本人限定（custom domain と `*.pages.dev`） |

- Terraform: `terraform/cloudflare/b0xp.io/portfolio/`（dns.tf / pages.tf / access.tf）、`terraform/cloudflare/b0xp.io/hitohako/`（同）。DNS は全て proxied CNAME → `*.pages.dev`。
  - 同じ hitohako ディレクトリの `gbc_play.tf`（hitohako-gbc.b0xp.io）と、portfolio ディレクトリの `lolice_architecture` レコード、`cloudflare_pages_project.portfolio`（`boxp-portfolio`、未使用の Pages project）は**対象外**。触らない。
- 本番の戻しと照合: `scripts/pages-production.sh`（record / verify。Pages API の rollback を使う）。手動の inspect / rollback は `promote-portfolio-production.yml` と `promote-hitohako-production.yml`（どちらも Pages API）。
- 非公開サムネイル: `dist/diagrams/lolice-architecture.webp` は repo に無く、環境 `portfolio-stage-private`（main 限定）の secret `LOLICE_ARCHITECTURE_THUMBNAIL_B64` / `_2` から配備 job の中でだけ復元する。サムネイル入りの dist は artifact に上げない。
- CI の資格情報: `CLOUDFLARE_API_TOKEN` / `CLOUDFLARE_ACCOUNT_ID` は repo secret 1 組だけ（環境ごとの上書きは無い）。同じ token で `deploy-lolice-architecture.yml` が `wrangler deploy`（Worker + zone route）を実行済みなので、Workers Scripts と Routes の編集は既存権限で足りる見込み。**workspace には Cloudflare の資格情報が無い**ので、配備と API 読み返しは全て CI 経由になる。
- 先例: `apps/lolice-architecture/`（`wrangler.jsonc` で `workers_dev: false` / `preview_urls: false` / zone route、DNS は proxied `AAAA 100::`、`scripts/readback.sh` が別 URL の無効を API で読み返す）。BOXP-430 で、既存 hostname に Worker route を足すと全リクエストを Worker が受けることを実確認している（origin は tunnel。Pages custom domain では未確認）。
- 現在の実 URL の挙動（2026-12-01 匿名 curl）:
  - `b0xp.io/` `www.b0xp.io/` `hitohako.b0xp.io/` は 200。`www` は転送せず同じ内容を返す。
  - `b0xp.io/index.html` は 308 → `/`。
  - **存在しないパスは両本番とも 200 で index を返す**（404.html が無いときの Pages の SPA fallback）。
  - Pages が自動で付けるヘッダー: `access-control-allow-origin: *`、`referrer-policy: strict-origin-when-cross-origin`、`x-content-type-options: nosniff`、`cache-control: public, max-age=0, must-revalidate`。
  - 両 stage は 302 → `boxp.cloudflareaccess.com`。
- hitohako は `public/_headers` を持つ（stage の `X-Robots-Tag` と cache 設定）。本番 build はその noindex 行を sed で消す。portfolio は `_headers` を持たない。
- `apps/hitohako` は wrangler を依存に持たず `npx wrangler` で最新を引いている。portfolio は `wrangler 4.169.0` 固定。

## 2. 方針

1. Worker は 4 本（資産だけ、コード無し）: `boxp-portfolio-stage` / `boxp-portfolio` / `boxp-hitohako-stage` / `boxp-hitohako`。Free plan の Workers Static Assets の範囲で、新しい課金は無い。Workers の名前空間は Pages project と別なので `boxp-portfolio` の重複は起きないはずだが、初回配備で確かめる。
2. 設定は各 app の `wrangler.jsonc` に置き、`env.stage` と `env.production` で名前と route を分ける。最上位には route を書かず、`--env` 無しの配備が本番 hostname を取らないようにする。
   - 共通: `workers_dev: false`、`preview_urls: false`、`assets.directory: ./dist`、`assets.html_handling: auto-trailing-slash`（Pages と同じく `/index.html` → `/`）、`assets.not_found_handling: single-page-application`（現状の「未知のパスは index を 200」を保つ。404 にしたい場合は Owner の内容変更になるので今回は変えない）。
   - route は lolice-architecture と同じ `{"pattern": "<host>/*", "zone_name": "b0xp.io"}`。Custom Domain 方式（DNS を Workers が持つ）は Terraform の DNS レコードと衝突し、戻しが重くなるので使わない。
   - portfolio の既存 `wrangler.toml`（`pages_build_output_dir`）は Pages 用。本番切替の PR で `wrangler.jsonc` に置き換える（stage 段階では Pages 本番配備がまだ `--project-name` 明示で動くので、両立できるかを dry-run で確かめる。両立しなければ stage 用を `--config` で別ファイルにする）。
   - hitohako に `wrangler 4.169.0` を devDependency として追加する（理由: 版の固定。portfolio と同じ版）。
3. **切替は「route を足す」だけにし、DNS と Pages の custom domain は残す**。route は origin より前で動くので、Worker を route 付きで配備した時点で Worker が応答し、route を消せば Pages に戻る。これで「旧 Pages を消さず切り戻し可能」を満たす。
   - 未確認の前提: Pages custom domain の hostname でも zone の Worker route が先に動くこと。**stage で最初に確かめる**（5.1 の判別方法）。動かなかった場合の代替は 7 章。
4. 二重配備を残さない: 各サイトの切替 PR で、その環境の `wrangler pages deploy` を `wrangler deploy --env ...` に**置き換える**（併記しない）。Pages project は最後の配備のまま凍結して残る。
5. Access は変えない。stage の Access application は zone の hostname に付いており、Access は Worker より前で評価されるので、route を足しても本人限定のまま。`*.pages.dev` 用の Access application も Pages project が残る間は残す。Worker 側は `workers.dev` と preview URL を無効にするので、別 URL が増えない。
6. Terraform は切替時には変えない（コメントの更新だけ）。DNS を `100::` に替える・Pages の domain と project を外す作業は、安定確認後の後片付けとして別票にする（旧 Pages を即削除しない条件のため）。

## 3. 変える物

| 物 | 変更 |
|---|---|
| `apps/portfolio/wrangler.jsonc`（新）、`apps/hitohako/wrangler.jsonc`（新） | 上記の設定 |
| `apps/hitohako/package.json` / lock | wrangler 固定 |
| `scripts/workers-site.sh`（新、`scripts/lint-shell.sh` を通す） | `record SCRIPT`: 配信中の Worker deployment の version id を記録（無ければ空）。`verify SCRIPT URL DIST PREVIOUS [ROUTE...]`: 実 URL の HTML が `dist/index.html` と一致するまで待ち、不一致なら前の version へ戻す（`POST /accounts/{id}/workers/scripts/{name}/deployments` に 100%）。前の version が無い初回は、渡された route を消して Pages へ戻す。`private SCRIPT HOST`: `subdomain` API で `enabled=false` / `previews_enabled=false`、zone route が SCRIPT を指すことを読み返す（`apps/lolice-architecture/scripts/readback.sh` と同じ API） |
| `deploy-portfolio.yml` | `deploy-stage` と `deploy-production` の配備・記録・照合を Workers へ。サムネイル復元と dist 検査はそのまま |
| `deploy-portfolio-stage.yml` | 配備を `wrangler deploy --env stage --assets "$STAGE_DIST"` へ。deployment URL（`*.pages.dev`）の Access 確認を、`private` の読み返しに置き換える。2 job 分離と「未信頼 dist に `_headers` 等が無い」検査は維持 |
| `deploy-hitohako.yml` | 同上（stage / 本番） |
| `promote-portfolio-production.yml` / `promote-hitohako-production.yml` | inspect / rollback を Workers の version へ。`pages-fallback`（route を消して Pages へ戻す）操作を足す |
| `scripts/pages-production.sh` | 両本番が移ったら参照が無くなるので削除（gbc-play と video-rotator は使っていないことを grep で確認済み） |
| `apps/portfolio/AGENTS.md` / README、`apps/hitohako/README.md`、terraform のコメント、`docker/codex-workspace/site-refresh/README.md` の該当記述 | 配備先の記述を更新 |
| `docs/project_docs/BOXP-876/plan.md` | この計画の公開できる部分を PR に含める |

`deploy-portfolio.yml` と `deploy-hitohako.yml` は `on.push.paths` に自分自身を含むので、**編集を main に入れると stage → 本番の自動配備が走る**。段階を分けるため、PR は下の順にする。

## 4. 順序

各 PR は通常の CI・codex review・ゲートを通してから merge する。前の段階の確認が済むまで次へ進まない。

1. **PR-A（道具だけ、配備は変えない）**: `scripts/workers-site.sh`、両 app の `wrangler.jsonc`（`env.stage` だけ。`env.production` はまだ書かない）、hitohako の wrangler 固定。
   - `apps/**` を触るので main merge で現行の Pages 配備が 1 回走る（内容は同じ）。それを「切替前の正常な基準」として記録する。
2. **PR-B（portfolio stage）**: `deploy-portfolio-stage.yml` だけを Workers へ。このファイルは `deploy-portfolio.yml` を発火させない。merge 後、main から `source_branch=main` で手動実行 → 5.1 の確認。
3. **PR-C（hitohako stage）**: `deploy-hitohako.yml` の stage job だけを Workers へ（本番 job は Pages のまま）。merge で stage は Workers、本番は Pages へ同じ内容が再配備される。5.1 の確認。
   - ここで `deploy-portfolio.yml` の `deploy-stage` も同時に替えてよい（本番 job は Pages のまま）。
4. **PR-D（portfolio 本番）**: `env.production`（route `b0xp.io/*` と `www.b0xp.io/*`）を足し、`deploy-portfolio.yml` の `deploy-production` と `promote-portfolio-production.yml` を Workers へ。merge = 切替。5.2 の確認。
5. **PR-E（hitohako 本番）**: 同様に `hitohako.b0xp.io/*`。PR-D の確認が済んでから。5.2 の確認。
6. **PR-F（片付け）**: `scripts/pages-production.sh` の削除、文書の更新。Pages project・DNS・`pages_domain`・`*.pages.dev` の Access は残す。
7. 後片付けの別票を起票する（Pages project と domain の撤去、DNS を `100::` へ。安定確認と Owner の判断の後）。

## 5. 検証

### 5.1 stage（各サイト）

- 配備 run の中で: `private` の読み返し（workers.dev 無効、preview 無効、route が Worker を指す）。
- 匿名 curl（workspace から）:
  - `https://<stage>/`、`/index.html`、存在しないパス、`/diagrams/lolice-architecture.webp`（portfolio）、`/_astro/` の実ファイル、`/illust/` の実ファイル（hitohako）が全て 302 → `boxp.cloudflareaccess.com` で、本文に内容が無い。
  - `https://boxp-<site>-stage.<account>.workers.dev/` と version preview URL が 404（account subdomain は CI の中で読み、ログでは mask する。lolice-architecture の `verify-live.sh` と同じ）。
  - 旧 `boxp-<site>-stage.pages.dev` と旧 deployment URL が引き続き 302 → Access。
- **Worker が実際に応答していることの判別**（Access の内側なので匿名では見えない）: 次のどれか 1 つで示す。
  1. stage 用の dist にだけ、配備 job（main の信頼できるコード）が `_headers` で `X-Served-By: workers-static-assets` を足し、本人の認証済みブラウザで見る。
  2. Worker だけに新しい commit を出し（Pages stage は凍結）、stage の表示がその commit になることを本人が見る。
  3. Cloudflare の Workers 指標（script ごとの request 数）を CI から読む（token に Analytics 読み取りが無ければ使えない。権限は足さない）。
  - 認証後の表示確認は担当ができないので、本人に最小の確認（stage を開いて表示と 1 か所のリンクを見る）を頼む。**これは既存の受入の一部で、新しい Owner 待ちは作らない**: 2 が成立する形（stage 専用配備で Worker だけ更新）にしておけば、既存の本人確認の流れで足りる。
- stage 単独配備: `deploy-portfolio-stage.yml` の実行で本番（`b0xp.io` の HTML sha256 と Worker / Pages の deployment id）が変わらないこと。hitohako は任意ブランチの workflow_dispatch で `deploy-production` が skip になること。

### 5.2 本番（各サイト、順に）

切替前に記録: 実 URL の HTML sha256、Pages の canonical deployment id、応答ヘッダー一式。

- 配備 run の `verify` が通る（実 URL の HTML が build と一致）。
- 匿名 curl で 200、HTML sha256 が build と一致。`www.b0xp.io` も同じ。`/index.html` → 308 `/`。存在しないパスが 200 で index。`sitemap-index.xml`、`robots.txt`、`og.png`、サムネイル、`_astro` の資産が 200 で content-type が切替前と同じ。
- **Worker が応答していること**: 応答ヘッダーで判別する。Pages は `access-control-allow-origin: *` と `referrer-policy` を自動で付け、Workers Static Assets は付けない。ブラウザ相当の `Accept` でも HTML が一致すること（BOXP-430 で、Cloudflare がブラウザ向け応答にだけ Web Analytics script を注入して hash がずれた例がある）。
- ヘッダーの差を表にして、内容・表示に効く差が無いことを確かめる。hitohako は `_headers` の cache 設定が同じに効いていること（`/_astro/*` が immutable）。Pages の既定ヘッダーのうち保つべきもの（`x-content-type-options: nosniff`、`referrer-policy`）は `_headers` に明示して揃える。portfolio は `_headers` が無いので、本番用に同じ 2 行を足すかを PR-D で決める（stage 専用 workflow の「未信頼 dist に `_headers` が無い」検査と両立させるため、足すなら配備 job の側で入れる）。
- 実ブラウザ（Chromium、PC とスマホ幅）で表示、console error 無し、Lighthouse の PR 検査が従来どおり通る。
- 自動配備の正常性: 切替後に通常の main push（内容の小さな変更か workflow_dispatch）で stage → 本番が Workers へ出て、Pages の deployment が増えないこと（Pages API の最新 deployment id が切替前の記録と同じ）。
- 自動 rollback の経路: 少なくとも stage の Worker で、前の version へ戻す API 呼び出しが通ることを 1 回確かめる（本番で故意に失敗させない）。

## 6. 切り戻し

| 場面 | 手順 | 所要 |
|---|---|---|
| Worker の新しい版が悪い（切替後の通常運用） | `promote-*-production.yml` の rollback に version id を渡す。配備 run の verify 失敗時は自動 | 即時 |
| Workers 自体をやめて Pages へ戻す | `promote-*-production.yml` の `pages-fallback`（zone route を消す）。DNS と Pages custom domain は残してあるので、route が消えた時点で Pages の最後の deployment が応答する。続けて該当 workflow の revert PR を merge し、配備先を Pages に戻す（revert の merge で Pages へ最新が出る） | route 削除は即時 |
| 初回の本番配備で verify が失敗 | `workers-site.sh verify` が route を消して Pages に戻し、job を失敗させる | 自動 |

注意: 切替後は Pages に新しい内容が出ないので、Pages へ戻すと「切替時点の内容」に戻る。revert PR の merge で最新になる。stage も同じ手順（route 削除）で戻せる。

## 7. 前提が外れたとき

- **Pages custom domain では Worker route が先に動かない**（stage の判別で Pages の応答のままだった）: route 方式をやめず、その hostname の DNS を proxied `AAAA 100::` に替え、`cloudflare_pages_domain` を外す Terraform PR を「Worker 配備の後」に入れる。順序は必ず Worker → DNS。戻しは Terraform の revert（tfaction apply 待ちで数分）。この場合「戻しが即時でない」ことを報告に書く。
- **既存 token に権限が足りない**（`wrangler deploy` や route / subdomain API が 403）: 権限拡大は範囲外。blocked で Owner に差分を相談する。
- **`single-page-application` の挙動が Pages と違う**（資産の拡張子付きパスなど）: 差を記録し、表示に効かなければそのまま、効くなら `404-page` と比べて Owner に確認する。
- `www.b0xp.io` を route に入れ忘れると `www` だけ Pages に残る（二重配信）。PR-D の検査に `www` を必ず入れる。

## 8. 仕様・モデルの扱い

- 設定と配備経路の移行で、新しい振る舞いの規則は無い。期待値は「切替前の実 URL の応答」と Access の既存仕様から取る。Lean モデルは対象外（状態機械の規則が無く、結果は外部の応答で決まる）。TLA+ も使わない（並行は既存の workflow `concurrency` 1 本化のままで、新しい相互作用を足さない）。
- `scripts/workers-site.sh` は API 応答を偽装した shell のテスト（record の空 / 既存、verify の一致 / 不一致 → rollback / 初回 → route 削除）を先に書く。期待値はこの計画の 3 章と 6 章から取る。

## 9. この run で行ったこと / 行っていないこと

- 行った: 上記の調査、匿名 curl による現状の記録、この計画。
- repo の変更は無い。PR も作っていない。run 用 worktree の branch を `origin/main`（fb4992960）へ `git reset --hard` した（開始時の branch は main より 438 commit 古く、main に無い commit を 217 個持つ別系統だった。作業ツリーは clean で、push はしていない）。次の run は新しい worktree を main から作るので影響は無い。
- 未確認のまま残る物: 7 章の 3 つの前提、Workers と Pages の名前の独立、portfolio の `wrangler.toml` と `wrangler.jsonc` の両立。

## 10. 実装で変えた点（2026-12-02 claude-opus、PR-A）

- 設定ファイル名は `wrangler.jsonc` ではなく `wrangler.workers.jsonc` にした。wrangler 4.169.0 は設定を `wrangler.json` → `wrangler.jsonc` → `wrangler.toml` の順に探す（`findWranglerConfig`）ので、`wrangler.jsonc` を置くと Pages のまま残る環境の `wrangler pages deploy` もそれを読む。Workers の配備は常に `--config wrangler.workers.jsonc --env <stage|production>` で行う。両本番の移行後（PR-F）に `wrangler.jsonc` へ改名し、portfolio の `wrangler.toml` を消す。
- `scripts/workers-site.sh` は `record` / `verify` / `fallback` / `private` の 4 つ。`fallback` は promote workflow の `pages-fallback` 用。テストは `tests/workers-site/run-tests.sh`（偽の curl。期待値は 3 章・6 章から）。
- hitohako に `wrangler 4.169.0` を devDependency で固定（既存依存の版は lockfile 上変わっていないことを確認）。
