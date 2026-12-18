# apps/blog — blog.b0xp.io

boxp の個人技術ブログ（BOXP-1297）。仕様は Obsidian の `Projects/blog-b0xp-io/spec.md`。

- Astro（静的生成）・TypeScript strict・Tailwind CSS v4（+ typography）・Content Collections・Markdown / MDX
- コード: Shiki（github-light / github-dark）。図: ` ```mermaid ` はページ上で SVG に描く（自前バンドル、外部 CDN 無し）。SVG 画像は記事フォルダに置く
- 検索: Pagefind（`npm run build` の最後に `dist/pagefind/` を作る）。RSS: `/rss.xml`。sitemap
- 配信: Cloudflare Workers Static Assets（Worker コード無し）。今は非公開プレビュー `https://blog-stage.b0xp.io/`（Cloudflare Access で本人限定）だけ
- IaC: `terraform/cloudflare/b0xp.io/blog`（DNS と Access）。Worker と route は `wrangler.jsonc` と配備 workflow

公開ドメイン `blog.b0xp.io` の DNS・production の Worker・記事の外部公開は**まだ無い**（別承認）。

## 記事の置き方

```
src/content/posts/<slug>/index.md   (または index.mdx)
src/content/posts/<slug>/<画像>      本文から ./<画像> で参照
```

frontmatter（これ以外のキーはビルドが拒否する）:

```yaml
title: "タイトル"
description: "一覧と OGP に出る説明"
pubDate: 2026-12-31
updatedDate: 2027-01-02   # 任意
tags: ["kohako", "homelab"] # 任意（英数字・かな漢字・-）
draft: true               # 既定 true。false にした記事だけが production に出る
```

| `draft` | stage（blog-stage） | production（将来の blog.b0xp.io） |
|---|---|---|
| `true` | 出す（「下書き」表示） | 出さない（一覧・個別ページ・RSS・sitemap・検索のどれにも無い） |
| `false` | 出す | 出す |

**注意: このリポジトリは公開です。** `draft: true` でも、commit した原稿と画像は GitHub で誰でも読めます。
`draft` はサイトに出すかどうかだけを決めるもので、秘密を守る仕組みではありません。
公開してよいと決めた原稿だけを入れてください。

## 執筆・公開の手順（Obsidian から）

vault 全体とは連携しません。公開する原稿を 1 本ずつ明示して取り込みます。

1. Obsidian で原稿を書く。frontmatter に次を書く（`blog_publish: true` が「公開用に選んだ」印）:

   ```yaml
   ---
   title: コハコの年末
   description: セルフホストのネットナビ「コハコ」の一年
   pubDate: 2026-12-31
   tags: [kohako]
   blog_publish: true
   ---
   ```

   画像は `![[kohako.png]]` か `![説明](kohako.png)` で貼り、原稿と同じフォルダか vault の `attachments/` に置く。
   他のノートへのリンク `[[...]]` と Obsidian コメント `%% ... %%` は使わない（取り込みが拒否する）。
2. 取り込む（このリポジトリの ticket worktree の `apps/blog` で）:

   ```sh
   bb scripts/import-post.bb --vault ~/Documents/obsidian-headless/BOXP \
     --note ~/Documents/obsidian-headless/BOXP/<フォルダ>/<原稿>.md --slug kohako-2026 --dry-run
   bb scripts/import-post.bb --vault ~/Documents/obsidian-headless/BOXP \
     --note ~/Documents/obsidian-headless/BOXP/<フォルダ>/<原稿>.md --slug kohako-2026
   ```

   取り込みは次のときに何も書かずに止まる: `blog_publish: true` が無い、ノートへのリンク・コメントがある、
   メールアドレス・`/home/`・`obsidian://`・トークンや秘密鍵らしい文字列がある、画像が見つからない／vault の外／symlink／5 MiB 超、
   画像に Exif・XMP・PNG のテキストチャンクがある（`exiftool -all= <file>` で外す）、SVG に script・イベント属性・外部参照がある。
   書き出す frontmatter は上の 6 キーだけ（`blog_publish`・`aliases` などは落とす）。`draft` は原稿に無ければ `true`。
   参照された画像だけをコピーする（空白や日本語を含む画像名は `A-Za-z0-9._-` 以外を `-` にした名前でコピーし、本文のリンクも合わせる）。上書きは `--force`（途中で失敗しても既存の記事は残る）。
3. 手元で見る: `npm ci && npm run dev`（検索は `npm run build:stage && npm run preview` で）。
4. PR を作る。CI（`.github/workflows/test-blog.yml`）が取り込み検査・production / stage ビルド・下書き非公開の検査・
   ブラウザでの Mermaid / Shiki / MDX / 検索の動作確認を行う。
5. 非公開プレビューへ出す: Actions の **Deploy Blog Stage** を main から実行し、`source_branch` に PR のブランチ
   （任意で `expected_sha`）を入れる。配備前後に blog-stage.b0xp.io が Access の内側であることを確かめ、外なら配備しない／route を消す。
6. 本人が https://blog-stage.b0xp.io/ を開く（GitHub でログイン、本人のアカウントだけ通る）。
7. 公開: 記事の `draft: false` を PR で merge する。**production の配備（blog.b0xp.io）は公開 DNS と本番公開の承認の後に作る。**

## 本人向けの確認方法（非公開プレビュー）

1. https://blog-stage.b0xp.io/ を開く → Cloudflare Access のログイン画面 → GitHub でログイン。
2. 上部に黄色い「非公開プレビュー（stage）」の帯があり、ダミー記事 2 本（「下書き」表示付き）が並ぶ。
3. 「ダミー記事：ブログ基盤の動作確認」で、コードの色付け・Mermaid の図（Obsidian → apps/blog → blog-stage → 本人だけ）・
   SVG の図・表が出る。
4. 「検索」で「ネットナビ」を探すとダミー記事が出る。
5. 「ダミー記事：MDX の部品」で青い枠（Note コンポーネント）と 3 行のリストが出る。
6. ログインしていないブラウザ（シークレットウィンドウ）では、どのパスも Access のログイン画面になる。

## 開発

```sh
npm ci
npm run dev                    # http://localhost:4321（検索は動かない）
npm run build                  # production 設定: astro check + build + pagefind
npm run build:stage            # stage 設定
scripts/check-dist.sh production   # 下書きが出ていないこと
scripts/check-dist.sh stage        # noindex・下書き表示
npm run test:import            # 取り込みの検査（bb）
```

Renovate: TypeScript は `@astrojs/check` が 7 系を受けるまで 6 系に留める（renovate.json5 の TS7-PORTFOLIO）。
