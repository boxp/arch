---
title: "ダミー記事：ブログ基盤の動作確認"
description: "blog.b0xp.io の非公開プレビューで、見出し・コード・Mermaid・SVG・検索が動くかを確かめるためのダミー記事です。"
pubDate: 2026-12-18
tags: ["blog", "dummy"]
draft: true
---

これは **ダミー記事** です。コハコの年末記事の前に、ブログ基盤が期待どおりに動くかを確かめるために置いています。

## コードハイライト（Shiki）

```ts
type Navi = { name: string; selfHosted: boolean };
const kohako: Navi = { name: 'コハコ', selfHosted: true };
console.log(`${kohako.name} is ready`);
```

```clojure
(defn greet [{:keys [name]}] (str "こんにちは、" name))
```

## 図（Mermaid）

```mermaid
flowchart LR
  O[Obsidian の公開用原稿] -->|import-post.bb| R[apps/blog]
  R -->|GitHub Actions| S[blog-stage.b0xp.io]
  S -->|Cloudflare Access| B[本人だけ]
```

## 図（SVG）

![ブログ基盤の流れ](./flow.svg)

## 表

| 項目 | 内容 |
| --- | --- |
| 生成 | Astro（静的） |
| 配信 | Cloudflare Workers Static Assets |
| 検索 | Pagefind |

> 引用のダミーです。検索で「ネットナビ」を探すとこの記事が見つかるはずです。
