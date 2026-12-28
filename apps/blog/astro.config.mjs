// @ts-check
import { defineConfig, envField } from 'astro/config';
import mdx from '@astrojs/mdx';
import sitemap from '@astrojs/sitemap';
import tailwindcss from '@tailwindcss/vite';

// SITE_URL: canonical / OGP / sitemap / RSS に使う URL。stage では https://blog-stage.b0xp.io を渡す。
// SITE_ENV: production | stage。stage は下書き（draft: true）も出し、noindex・robots.txt Disallow・stage バナーを付ける。
// production は下書きを一切出さない（BOXP-1297 仕様 2 章）。
const site = process.env.SITE_URL ?? 'https://blog.b0xp.io';

export default defineConfig({
  site,
  trailingSlash: 'always',
  integrations: [mdx(), sitemap({ filter: (page) => !page.endsWith('/404/') })],
  markdown: {
    syntaxHighlight: {
      type: 'shiki',
      // mermaid はハイライトせず生のまま出し、ページ側で SVG に描く。
      excludeLangs: ['mermaid', 'math'],
    },
    shikiConfig: {
      themes: { light: 'github-light', dark: 'github-dark' },
      wrap: true,
    },
  },
  env: {
    schema: {
      SITE_ENV: envField.enum({
        context: 'server',
        access: 'public',
        values: ['production', 'stage'],
        default: 'production',
      }),
    },
  },
  vite: {
    plugins: [tailwindcss()],
  },
});
