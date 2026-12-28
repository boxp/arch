# BOXP-1297: blog.b0xp.io — Astro + Cloudflare Workers Static Assets のブログ基盤と非公開プレビュー

## 目的

本人が採用した推奨構成で個人技術ブログを boxp/arch に作り、ダミー記事でビルドと非公開プレビューの実動作まで確かめる。
初回の記事はセルフホストのネットナビ「コハコ」の年末記事を想定（本 PR では書かない）。
仕様: Obsidian `Projects/blog-b0xp-io/spec.md`。

## 範囲

やること:

1. `apps/blog`: Astro 7（静的）・TypeScript strict・Tailwind CSS v4・Content Collections（`src/content/posts/<slug>/index.{md,mdx}`、strict schema）・
   MDX・Shiki・Mermaid（ページ上で SVG、自前バンドル）・SVG 画像・Pagefind・RSS・sitemap。`SITE_ENV=stage|production`。
   - stage は下書きも出し、noindex・robots Disallow・stage バナー。production は `draft: true` を一切出さない。
2. `apps/blog/scripts/import-post.bb`: Obsidian から明示した 1 本だけを取り込む（`blog_publish: true` 必須、ノートリンク・コメント・
   私的情報らしい文字列・画像メタデータ・SVG の script/外部参照を拒否、参照画像だけコピー、frontmatter は許可キーだけ）。
3. `apps/blog/scripts/check-dist.sh`・`check-access.sh`: dist の検査と Access の内側かの検査。
4. `.github/workflows/test-blog.yml`: 取り込みテスト・shellcheck・production/stage ビルドと検査・ブラウザでの動作確認（secret 無し）。
5. `.github/workflows/deploy-blog-stage.yml`: 手動。secret 無しの build job と main の wrangler だけを動かす deploy job。
   配備前に Access を確かめ、配備後に route/workers.dev/全入口の Access を読み返し、外なら route を消す。
6. `terraform/cloudflare/b0xp.io/blog`: `blog-stage.b0xp.io` の AAAA `100::`（proxied）と本人限定の Access（portfolio stage と同じ方式）。
7. ダミー記事 2 本（Markdown は取り込みスクリプト経由で作成、MDX は手書き）。どちらも `draft: true`。

やらないこと（別承認）: `blog.b0xp.io` の公開 DNS、production の Worker、記事の外部公開、権限・secret・environment の追加。

## 手順

ci-definition-guard（BOXP-937）は CI 定義と terraform/** を同じ PR に入れることを許さないので、2 つの PR に分ける。

- PR A（本 PR）: apps/blog・workflow・renovate・actions.lock・docs。CI 定義を変えるので merge は Owner の確認後（D-4）。
- PR B: terraform/cloudflare/b0xp.io/blog だけ。tfaction plan を見て merge → apply。Worker が無いので何も配信しない。

1. PR B（plan・codex review）→ gate 通過後 merge → tfaction apply で DNS と Access を作る。PR A は Owner の確認後に merge。
2. Actions の Deploy Blog Stage を main で実行（source_branch=main）。
3. 未ログインで全入口が Access の内側（302 → boxp.cloudflareaccess.com）であることを確認。
4. 本人が README の「本人向けの確認方法」に沿ってログインして確認（本人受入）。

## 判断

- Lean: 使わない。取り込みは 1 回の入力→出力の判定で、状態遷移・順序の規則が無い。仕様の例を `test/import-post-test.bb` で直接検査する。
- TLA+: 使わない。並行は workflow の concurrency で 1 本、配備は手動。
- Mermaid はビルド時描画（headless Chromium が要る）ではなくページ上の描画にした。JavaScript が無いときは元のコードが見える。
- secret は既存の repo secret `CLOUDFLARE_API_TOKEN`/`CLOUDFLARE_ACCOUNT_ID` だけ（video-rotator dev・hitohako-gbc-play と同じ）。新しい environment は作らない。
