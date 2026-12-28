import { SITE_ENV } from 'astro:env/server';

export const SITE_TITLE = 'boxp blog';
export const SITE_DESCRIPTION = 'boxp の技術ブログ。セルフホストのネットナビ「コハコ」やおうちクラスタのことなど。';
export const AUTHOR = 'boxp';

export const isStage = SITE_ENV === 'stage';
