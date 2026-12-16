import { existsSync } from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { build as esbuild } from 'esbuild';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const rootDir = path.resolve(__dirname, '..');

function withMemoryCap(existingNodeOptions = '') {
  if (existingNodeOptions.includes('--max-old-space-size')) {
    return existingNodeOptions;
  }
  return `${existingNodeOptions} --max-old-space-size=384`.trim();
}

async function runBuild() {
  const viteBin = path.join(rootDir, 'node_modules', 'vite', 'bin', 'vite.js');
  if (!existsSync(viteBin)) {
    throw new Error('Vite binary not found in node_modules. Run "npm install" first.');
  }

  console.log('[build] Building frontend with Vite (capped to 384 MB heap)...');
  const viteResult = spawnSync(process.execPath, [viteBin, 'build'], {
    cwd: rootDir,
    stdio: 'inherit',
    env: {
      ...process.env,
      NODE_OPTIONS: withMemoryCap(process.env.NODE_OPTIONS),
    },
  });

  if (viteResult.error) {
    throw viteResult.error;
  }
  if (viteResult.status !== 0) {
    throw new Error(`Vite build failed with exit code ${viteResult.status ?? 1}`);
  }

  const distIndex = path.join(rootDir, 'dist', 'index.html');
  if (!existsSync(distIndex)) {
    throw new Error('Vite build completed but dist/index.html is missing.');
  }

  console.log('[build] Bundling Express production server to dist-server/server.mjs...');
  await esbuild({
    entryPoints: [path.join(rootDir, 'server.ts')],
    bundle: true,
    platform: 'node',
    target: 'node22',
    format: 'esm',
    packages: 'external',
    minify: true,
    outfile: path.join(rootDir, 'dist-server', 'server.mjs'),
  });

  const serverOut = path.join(rootDir, 'dist-server', 'server.mjs');
  if (!existsSync(serverOut)) {
    throw new Error('Server build completed but dist-server/server.mjs is missing.');
  }

  console.log('[build] Production build complete: dist/index.html + dist-server/server.mjs');
}

runBuild().catch((err) => {
  console.error('[build] Error:', err instanceof Error ? err.message : err);
  process.exit(1);
});
