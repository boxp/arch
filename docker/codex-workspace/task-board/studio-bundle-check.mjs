// Run from apps/kohako-studio/web. Only check bundling, never publish this result.
// Resolve the project's pinned Vite and load its normal config and entry points.
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const project = createRequire(resolve('package.json'))
const { build } = await import(pathToFileURL(project.resolve('vite')))
await build({ build: { write: false, copyPublicDir: false, emptyOutDir: false } })
