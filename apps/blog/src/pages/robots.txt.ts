import type { APIRoute } from 'astro';
import { isStage } from '../lib/site';

// stage は全体を Disallow（Access の代わりではない）。production は sitemap を案内する。
export const GET: APIRoute = ({ site }) => {
  const body = isStage
    ? 'User-agent: *\nDisallow: /\n'
    : `User-agent: *\nAllow: /\nSitemap: ${new URL('/sitemap-index.xml', site)}\n`;
  return new Response(body, { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
};
