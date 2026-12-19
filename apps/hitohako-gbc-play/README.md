# hitohako-gbc-play

ひとはこGBC（制作途中のゲームボーイカラー用ゲーム）を、ROM を手で読み込まずにブラウザーで試遊するページの配備（BOXP-629）。**本人限定で、一般には公開しない。**

- URL: `https://hitohako-gbc.b0xp.io/`。Cloudflare Access で、本人の GitHub アカウントでログインした時だけ開く。ページも ROM も同じ Pages project（`boxp-hitohako-gbc-play`）の中にあり、どちらもログインが要る。`pages.dev` 直 URL と配備ごとの URL にも同じ policy を付けてある（`terraform/cloudflare/b0xp.io/hitohako/gbc_play.tf`）。
- 同じ置き場の `/action/` に、別の新作（横スクロールアクションの 1 面試作、BOXP-704）のページと ROM も載せる: `https://hitohako-gbc.b0xp.io/action/`。Access は置き場の全部の道に掛かっているので、こちらも同じ本人限定。配布物に `action/` の物が 1 つでもあれば 5 つ全部（ページ・スクリプト・`version.json`・権利表記・ROM）がそろっていて `action/version.json` と ROM の sha256 が合うことを求め、1 つも無ければ SRPG のページだけを配備する。
- 同じ置き場の `/action-next/` には、アクションの人物の絵の候補（BOXP-740）を本人が確かめるための別の ROM を、`/action/` と同じ 5 つで載せる（`/action/` の公開中の ROM は上書きしない）。確かめ方は `/action/` と同じで、無ければ何もしない。
- 同じ置き場の `/action-trial/` には、人物原画の小試験（BOXP-740 TD-01）の ROM（`/action/` と同じ 5 つ）と、原画と GBC の実寸を比べるページ（`compare.html`・`compare.css`・`art/` の絵 3 つ）を載せる。`/action/` と `/action-next/` は上書きしない。10 個そろっていなければ配備しない。無ければ何もしない。
- 同じ置き場の `/action-gpt/` には、ChatGPT の完成原画から変換した人物の絵の候補（BOXP-740 TD-01 rev 853aeec4）の ROM（`/action/` と同じ 5 つ）と、15 枚の原画と GBC の実寸を比べるページ（`compare.html`・`compare.css`・`art/` の絵 30 個）を載せる。`/action/`・`/action-next/`・`/action-trial/` は上書きしない。37 個そろっていなければ配備しない。無ければ何もしない。
- 同じ置き場の `/turret/` には、ドリーム砲台の動きの試作（BOXP-804。本編とは別の独立した ROM `turret/rom/dream_turret.gbc`）を、`/action/` と同じ形の 5 つで載せる: `https://hitohako-gbc.b0xp.io/turret/`。本編の ROM（`rom/`・`action*/`）は上書きしない。5 つそろっていて `turret/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。
- 同じ置き場の `/action-stage2/` には、アクションの 2 面とドリーム砲台の候補版（BOXP-821）を本人が確かめるための別の ROM を、`/action/` と同じ 5 つ（ROM の名前も同じ `action-stage2/rom/hitohako_action.gbc`）で載せる: `https://hitohako-gbc.b0xp.io/action-stage2/`。`/action/` の公開中の ROM も、ほかの道の ROM も上書きしない。5 つそろっていて `action-stage2/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。
- 同じ置き場の `/action-rush/` には、アクションの疾走版 P1 の候補（BOXP-872。1 面前半の手触りの試作）を本人が確かめるための別の ROM を、`/action/` と同じ 5 つ（ROM の名前も同じ `action-rush/rom/hitohako_action.gbc`）で載せる: `https://hitohako-gbc.b0xp.io/action-rush/`。`/action/` の公開中の ROM も、ほかの道の ROM も上書きしない。5 つそろっていて `action-rush/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。配布物の大きさの上限は、この道を足した分を見込んで 10,000,000 バイト。
- 同じ置き場の `/action-rush-b/` には、疾走版 2 面の山場「夜咲きの影」の試遊候補「はね玉」（BOXP-1318 TD-01。無作為な向きへ飛び壁・天井・床で跳ね返る玉を読んで打ち返す）の別の ROM を、`/action/` と同じ 5 つ（ROM の名前も同じ `action-rush-b/rom/hitohako_action.gbc`）で載せる: `https://hitohako-gbc.b0xp.io/action-rush-b/`。`/action-rush/`（いまの 2 面候補 v0.35）も、ほかの道の ROM も上書きしない。5 つそろっていて `action-rush-b/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。疾走版の ROM が 1 MiB になり、この道も足すと配布物は約 10.9 MB になるので、大きさの上限を 16,000,000 バイトにした。
- 同じ置き場の `/action-sprite/` には、ひとはこの走りの絵の作り方の見比べ（BOXP-875）を載せる: 走りの 6 コマだけを手で打った候補の ROM（`/action/` と同じ 5 つ、ROM の名前も同じ `action-sprite/rom/hitohako_action.gbc`）と、2 つの ROM を同じ操作で動かして撮った画面を並べるページ（`compare.html`・`compare.css`・`compare.js`・`loop_a.png`・`loop_b.png`・`loops.json`・`frames.png`）: `https://hitohako-gbc.b0xp.io/action-sprite/compare.html`。`/action/` の公開中の ROM も、ほかの道の ROM も上書きしない。12 個そろっていて `action-sprite/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。
- 同じ置き場の `/action-sprite-c/` には、走りの比較の候補 C（BOXP-875 TD-01。B の脚だけを足運びを見直して打ち直した物）を載せる: 候補 C の ROM（`/action/` と同じ 5 つ、ROM の名前も同じ `action-sprite-c/rom/hitohako_action.gbc`）と、B と C の ROM を同じ操作で動かして撮った画面を並べるページ（`compare.html`・`compare.css`・`compare.js`・`loop_b.png`・`loop_c.png`・`loops.json`・`frames.png`）: `https://hitohako-gbc.b0xp.io/action-sprite-c/compare.html`。`/action-sprite/`（B）も、ほかの道の ROM も上書きしない。12 個そろっていて `action-sprite-c/version.json` と ROM の sha256 が合わなければ配備しない。無ければ何もしない。
- 配布物の一番上の `404.html` は、無い道を開いた時のページ（BOXP-804 TD-02）。これが無いと Cloudflare Pages は無い道すべてに `index.html` を 200 で返し、その道からはスクリプトを読めないので、ページが「版を確かめています…」のまま黙って止まる（配備が行き渡る前に新しい道を開いた時・URL の打ち間違いの時）。無ければ今までどおり配備し、あれば、空でなくスクリプトを持たないことを求める。
- このディレクトリにあるのは配備のスクリプトだけ。ページ・エミュレーター・ROM はこのリポジトリに置かない。

## 流れ

1. 非公開リポジトリ `boxp/hitohako-gbc`（ソース・原画・台本）の CI が、main で確認の通った配布物（ページ + エミュレーター + ROM + 権利表記 + `version.json`）を、配布物だけを置く非公開リポジトリ `boxp/hitohako-gbc-play` へ送る。
2. `.github/workflows/deploy-hitohako-gbc-play.yml` が 30 分ごと（または `workflow_dispatch`）に、読取り専用の deploy key（Secrets `HITOHAKO_GBC_PLAY_DEPLOY_KEY`）で `boxp/hitohako-gbc-play` を取り出す。この鍵で読めるのは配布物のリポジトリだけ。
3. `scripts/fetch-bundle.sh` が、決めた一覧にないファイルがあれば止め、一覧のファイルが 1 つでも欠けているか空なら止め（欠けた配布物で動いているページを上書きしない）、`version.json` と ROM の sha256 が合うことを確かめる。
4. `scripts/deploy.sh` が、配備の前に全部の入口が Access の内側にあること（未ログインでは 302 でログインへ転送）を確かめ、配信中の物と違う時だけ `wrangler pages deploy` し、配備のあとにも同じ確認と、Cloudflare API での版の読み戻しをする。 初回だけは入口がまだ無い（Access の転送ではなく 404 などが返る）ので、中身の無い仮のページを先に置いて入口を作り、Access の内側にあることを確かめてから本物を配備する。

すぐ配備したい時:

```sh
gh workflow run deploy-hitohako-gbc-play.yml -R boxp/arch            # 新しい配布物があれば配備
gh workflow run deploy-hitohako-gbc-play.yml -R boxp/arch -f force=true   # 同じ配布物でも配備し直す
```

## 守ること

- このリポジトリは公開で、Actions のログも公開。配布物の中身・commit message・ROM をログや artifact に出さない（出すのは配布物のコミットと ROM の sha256 まで）。
- Access を外さない。`scripts/access-check.sh` が失敗する状態では配備しない。
- 配布物に入ってよいファイルの一覧（`scripts/fetch-bundle.sh` の `allowed`・`action_files`・`next_files`・`trial_files`・`gpt_files`・`turret_files`・`optional_files`）を広げる時は、`boxp/hitohako-gbc` の README「ブラウザーで試遊」と合わせて直す。

## 撤去

Pages project・DNS・Access は `terraform/cloudflare/b0xp.io/hitohako/gbc_play.tf` を消して apply。workflow とこのディレクトリを消し、`boxp/hitohako-gbc-play` の deploy key と Secrets `HITOHAKO_GBC_PLAY_DEPLOY_KEY` を消す。
