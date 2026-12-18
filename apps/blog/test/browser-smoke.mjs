// BOXP-1297: stage ビルドをブラウザで開き、Mermaid の SVG 描画・Shiki・SVG 画像・MDX 部品・Pagefind 検索が
// 動くこと、外部へのリクエストもページのエラーも無いことを確かめる。
//   BASE_URL=http://localhost:4321 CHROME_PATH=/usr/bin/google-chrome node test/browser-smoke.mjs [screenshot-dir]
import { chromium } from 'playwright-core';
import assert from 'node:assert/strict';

const base = process.env.BASE_URL ?? 'http://localhost:4321';
const shots = process.argv[2];
const browser = await chromium.launch({ executablePath: process.env.CHROME_PATH ?? '/usr/bin/google-chrome' });
const page = await browser.newPage({ viewport: { width: 1000, height: 900 } });
const errors = [];
page.on('pageerror', (e) => errors.push(String(e)));
page.on('console', (m) => {
  if (m.type() === 'error') errors.push(`${m.text()} (${m.location().url})`);
});
page.on('response', (r) => {
  if (r.status() >= 400) errors.push(`HTTP ${r.status()}: ${r.url()}`);
});
page.on('request', (r) => {
  const u = new URL(r.url());
  if (u.protocol !== 'data:' && u.origin !== new URL(base).origin) errors.push(`external request: ${r.url()}`);
});

try {
  await page.goto(`${base}/posts/hello-blog/`, { waitUntil: 'networkidle' });
  await page.waitForSelector('figure.mermaid-figure svg', { timeout: 30000 });
  assert.ok((await page.textContent('figure.mermaid-figure'))?.includes('apps/blog'), 'mermaid svg has the node labels');
  assert.equal(await page.locator('pre > code.language-mermaid').count(), 0, 'mermaid source replaced');
  assert.ok((await page.locator('pre.astro-code').count()) >= 2, 'shiki code blocks');
  assert.ok(
    await page.evaluate(() => {
      const i = document.querySelector('img[alt="ブログ基盤の流れ"]');
      return i instanceof HTMLImageElement && i.complete && i.naturalWidth > 0;
    }),
    'svg image loaded',
  );
  assert.equal(await page.locator('[data-stage-banner]').count(), 1, 'stage banner');
  if (shots) await page.screenshot({ path: `${shots}/hello-blog.png`, fullPage: true });

  await page.goto(`${base}/posts/mdx-sample/`, { waitUntil: 'networkidle' });
  assert.equal(await page.locator('article aside').count(), 1, 'mdx component rendered');
  assert.equal(await page.locator('article .prose ul li').count(), 3, 'mdx expression rendered');

  await page.goto(`${base}/search/`, { waitUntil: 'networkidle' });
  await page.fill('.pagefind-ui__search-input', 'ネットナビ');
  await page.waitForSelector('.pagefind-ui__result-link', { timeout: 30000 });
  const hrefs = await page.locator('.pagefind-ui__result-link').evaluateAll((as) => as.map((a) => a.getAttribute('href')));
  assert.ok(
    hrefs.some((h) => h?.startsWith('/posts/hello-blog/')),
    `search finds the dummy post: ${hrefs}`,
  );
  if (shots) await page.screenshot({ path: `${shots}/search.png`, fullPage: true });

  await page.goto(`${base}/`, { waitUntil: 'networkidle' });
  if (shots) await page.screenshot({ path: `${shots}/index.png`, fullPage: true });

  assert.deepEqual(errors, [], 'no page errors or external requests');
  console.log('browser smoke: ok', { searchResults: hrefs });
} finally {
  await browser.close();
}
