import { readFile, writeFile, mkdir, cp, rm } from 'node:fs/promises';
import { build } from 'esbuild';

const read = path => readFile(path, 'utf8');

const app = (
  await build({
    entryPoints: ['web/app.js'],
    bundle: true,
    minify: true,
    write: false,
    format: 'iife',
    target: ['chrome100'],
  })
).outputFiles[0].text;

const [style, html] = await Promise.all([read('web/style.css'), read('web/index.html')]);
const page = html
  .replace('/*STYLE*/', () => style)
  .replace('/*APP*/', () => app.replace(/<\/script/gi, '<\\/script'));

await rm('build', { recursive: true, force: true });
await mkdir('build', { recursive: true });
await writeFile('build/index.html', page);
await cp('web/kernels', 'build/kernels', { recursive: true });
console.log(`build/index.html ${(page.length / 1024).toFixed(0)} KB`);
