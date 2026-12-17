// Downloads the WebGPU kernel artifacts Diffusers.js pins, so the app never fetches them at runtime.
// The revision list is read out of the installed package, so it always matches the bundled version.
import { readFile, mkdir, writeFile, rm } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { dirname, join } from 'node:path';

const PKG = 'node_modules/@huggingface/diffusers/index.js';
const OUT = 'web/kernels';
const HUB = 'https://huggingface.co';

const source = await readFile(PKG, 'utf8');
const pattern = /"((?:ai\.onnx|com\.xenova|com\.microsoft|co\.huggingface)\.[A-Za-z0-9_.]+)":"([0-9a-f]{40})"/g;
const pinned = new Map();
for (const [, id, revision] of source.matchAll(pattern)) pinned.set(id, revision);
if (pinned.size === 0) throw new Error('No pinned kernel revisions found in ' + PKG);

const get = async (url, attempts = 3) => {
  for (let i = 1; ; i++) {
    try {
      const response = await fetch(url, { redirect: 'follow' });
      if (!response.ok) throw new Error(`${response.status} ${url}`);
      return Buffer.from(await response.arrayBuffer());
    } catch (error) {
      if (i >= attempts) throw error;
      await new Promise(resolve => setTimeout(resolve, 500 * i));
    }
  }
};

await rm(OUT, { recursive: true, force: true });
const index = {};
let files = 0;
let bytes = 0;

for (const [id, revision] of pinned) {
  const base = `${HUB}/kernels/webgpu-kernels/${id}/resolve/${revision}/build/webgpu`;
  const metadataBody = await get(`${base}/metadata.json`);
  const metadata = JSON.parse(metadataBody.toString('utf8'));
  const names = Object.keys(metadata.digest?.files ?? {});
  if (!names.length) throw new Error(`${id}: metadata lists no files`);
  // metadata.json itself is the first thing the loader asks for, so it is part of the bundle too.
  index[id] = ['metadata.json', ...names];
  await mkdir(join(OUT, id), { recursive: true });
  await writeFile(join(OUT, id, 'metadata.json'), metadataBody);
  files++;
  bytes += metadataBody.length;
  for (const name of names) {
    const target = join(OUT, id, name);
    await mkdir(dirname(target), { recursive: true });
    const body = await get(`${base}/${name}`);
    await writeFile(target, body);
    files++;
    bytes += body.length;
  }
  process.stdout.write(`${id} ${names.length} files\n`);
}

await writeFile(join(OUT, 'index.json'), JSON.stringify(index, null, 1));
console.log(`\n${pinned.size} kernels, ${files} files, ${(bytes / 1048576).toFixed(1)} MB`);
