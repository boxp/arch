# BOXP-879: kohako-home の Obsidian リンクを端末ごとに GitHub でも開けるようにする

## 目的
家（kohako-home）の BOXP ノート／票リンクから「Obsidianで開く」「GitHubで見る」を選べるようにし、端末（ブラウザー）ごとに既定を覚え、後から設定で変えられるようにする。初期状態は従来どおり Obsidian。

## 仕様
vault `Projects/kohako-home/note-link-spec.md` の「開く先を端末ごとに選ぶ（BOXP-879）」節。

## 実装
- `markdown.ts`: `githubNoteUrl`（`obsidianNotePath` の検査を通った vault 相対パスだけ → `https://github.com/boxp/obsidian-vault/blob/main/<区切りごとにエンコード>`）、`noteLinkElement`（主リンク＋副リンクの `span.note-link`）、`setNoteOpen`、`refreshNoteLinks`（設定変更時に表示済みリンクを描き直す）。
- `prefs.ts`: `noteOpen: 'obsidian' | 'github'`（既定・不正値は obsidian）。
- `main.ts` / `home.html`: 設定「ノートのリンク → ノートを開く先」。別タブの変更も反映。
- `dolls-dom.ts`: 人形カードの票リンクも同じ部品に。
- GitHub リンクは押した時だけ新しいタブ（noopener noreferrer・リファラー無し）。押す前に通信しない。title と設定説明に「ログイン・同期済みのみ見られる」を出す。

## 変えないもの
同期対象・公開設定・認証（BOXP-877 とは別）、既存のリンク化の決まり（note-link-spec）。

## Lean / TLA+
使わない: 状態は端末ごとの 2 値の設定 1 つで、順序・並行の決まりが無い入出力。直接のテストで確かめる。

## 確認
- 単体: `src/home/note-open.test.ts`（仕様の例から。実装前に 8 件失敗を確認）＋既存 note-link テスト。
- 配備後: 受信箱・会話で票 ID、日本語・空白を含むノート、既定の切替を PC/スマホ幅で確認。
