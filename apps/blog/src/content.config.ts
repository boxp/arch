import { defineCollection } from 'astro:content';
import { glob } from 'astro/loaders';
import { z } from 'astro/zod';

// BOXP-1297: 記事は src/content/posts/<slug>/index.{md,mdx}。画像は同じフォルダに置いて ./x.png で参照する。
// frontmatter は scripts/import-post.bb が書き出すキーだけを受け付ける（strict）。
const posts = defineCollection({
  loader: glob({ base: './src/content/posts', pattern: '*/index.{md,mdx}', generateId: ({ entry }) => entry.split('/')[0] }),
  schema: z
    .object({
      title: z.string().min(1),
      description: z.string().min(1),
      pubDate: z.coerce.date(),
      updatedDate: z.coerce.date().optional(),
      tags: z.array(z.string().regex(/^[\p{L}\p{N}][\p{L}\p{N}-]*$/u)).default([]),
      // 既定は下書き。production ビルドは draft: true の記事を出さない。
      draft: z.boolean().default(true),
    })
    .strict(),
});

export const collections = { posts };
