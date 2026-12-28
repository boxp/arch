import { getCollection, type CollectionEntry } from 'astro:content';
import { isStage } from './site';

export type Post = CollectionEntry<'posts'>;

// stage は下書きも出す。production は draft: false の記事だけ（仕様 2 章）。
export function isVisible(post: Post, stage: boolean = isStage): boolean {
  return stage || !post.data.draft;
}

export async function getVisiblePosts(): Promise<Post[]> {
  const posts = await getCollection('posts', (p) => isVisible(p));
  return posts.sort((a, b) => b.data.pubDate.valueOf() - a.data.pubDate.valueOf());
}

export function postPath(post: Post): string {
  return `/posts/${post.id}/`;
}

export function formatDate(d: Date): string {
  return d.toLocaleDateString('ja-JP', { timeZone: 'Asia/Tokyo', year: 'numeric', month: '2-digit', day: '2-digit' });
}

export function allTags(posts: Post[]): string[] {
  return [...new Set(posts.flatMap((p) => p.data.tags))].sort();
}
