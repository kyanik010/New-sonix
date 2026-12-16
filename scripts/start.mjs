import { existsSync, statSync } from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const rootDir = path.resolve(__dirname, '..');

const distIndexPath = path.join(rootDir, 'dist', 'index.html');
const serverBundlePath = path.join(rootDir, 'dist-server', 'server.mjs');
const buildScriptPath = path.join(__dirname, 'build.mjs');
const serverSourcePath = path.join(rootDir, 'server.ts');

function ensureProductionBuild() {
  const hasFrontend = existsSync(distIndexPath);
  const hasServer = existsSync(serverBundlePath);
  const sourceIsNewer =
    existsSync(serverSourcePath) &&
    existsSync(serverBundlePath) &&
    (statSync(serverSourcePath).mtimeMs > statSync(serverBundlePath).mtimeMs);
  if (hasFrontend && hasServer && !sourceIsNewer) {
    return;
  }

  console.log(
    '[start] Production build artifacts are missing or stale (' +
      [!hasFrontend && 'dist/index.html', !hasServer && 'dist-server/server.mjs']
        .filter(Boolean)
        .join(', ') +
      '). Rebuilding production output...'
  );

  const buildResult = spawnSync(process.execPath, [buildScriptPath], {
    cwd: rootDir,
    stdio: 'inherit',
    env: process.env,
  });

  if (buildResult.error) {
    throw buildResult.error;
  }
  if (buildResult.status !== 0) {
    throw new Error(`Production build failed with exit code ${buildResult.status ?? 1}`);
  }

  if (!existsSync(distIndexPath) || !existsSync(serverBundlePath)) {
    throw new Error('Build finished without producing required production artifacts.');
  }
}

try {
  ensureProductionBuild();
  process.env.NODE_ENV = 'production';
  console.log('[start] Launching SONIX WEB production server...');
  await import(pathToFileURL(serverBundlePath).href);
} catch (err) {
  console.error('[start] Failed to launch production server:', err instanceof Error ? err.message : err);
  process.exit(1);
}
