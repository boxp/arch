import { it, expect } from 'vitest'
import { fileRows, remember, fileUrl } from './files'
import { noteHash } from './markdown'
it('名前の自然順、未描画の子も絞り込む', () => {
  const children = Array.from({ length: 200 }, (_, i) => ({ name: `${i}.md`, kind: 'markdown' as const }))
  const tree = new Map([
    [
      '',
      [
        { name: 'BOXP-10.md', kind: 'markdown' as const },
        { name: 'BOXP-2.md', kind: 'markdown' as const },
        { name: 'Z', kind: 'folder' as const },
      ],
    ],
    ['Z', [...children, { name: 'Design.md', kind: 'markdown' as const }]],
  ])
  expect(fileRows(tree, new Set(), '').map((r) => r.path)).toEqual(['Z', 'BOXP-2.md', 'BOXP-10.md'])
  expect(fileRows(tree, new Set(['Z']), 'design').map((r) => r.path)).toEqual(['Z', 'Z/Design.md'])
})
it('画像の名前を保ち、票は盤へ', () => {
  expect(noteHash(fileUrl('A/図 #1.PNG'))).toBe('A/図 #1.PNG')
  expect(fileUrl('Tickets/BOXP-1238.md')).toBe('#board/BOXP-1238')
})
it('端末の履歴は重複なしで20件、名前とパスのみ', () => {
  let paths: string[] = []
  for (let i = 0; i < 21; i++) paths = remember(paths, `${i}.md`)
  paths = remember(paths, '1.md')
  expect(paths).toHaveLength(20)
  expect(paths.slice(0, 2)).toEqual(['1.md', '20.md'])
  expect(paths).not.toContain('0.md')
})
