/**
 * Build-time version/build-id helpers for PrinterAgentApp release scripts.
 * @format
 */

const {spawnSync} = require('child_process');
const fs = require('fs');
const path = require('path');

const BUILD_ENV_KEYS = ['APP_BUILD_ID'];

function readGitShortSha(projectRoot = path.resolve(__dirname, '..')) {
  try {
    const res = spawnSync('git', ['rev-parse', '--short', 'HEAD'], {
      cwd: projectRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    });
    if (res.status === 0) {
      return String(res.stdout || '').trim();
    }
  } catch {
    // ignore when git is unavailable
  }
  return '';
}

function readPackageVersion(projectRoot = path.resolve(__dirname, '..')) {
  try {
    const pkgPath = path.join(projectRoot, 'package.json');
    const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
    const version = String(pkg.version ?? '').trim();
    if (version) {
      return version;
    }
  } catch {
    // fall back to default
  }
  return '0.0.1';
}

function createReleaseBuildId(
  projectRoot = path.resolve(__dirname, '..'),
  buildStamp = '',
) {
  const cleanStamp = String(buildStamp ?? '').trim();
  const sha = readGitShortSha(projectRoot);
  if (cleanStamp && sha) {
    return `${cleanStamp}-${sha}`;
  }
  return cleanStamp || sha || 'release';
}

/**
 * Monotonically increasing positive 32-bit Android `versionCode` (UTC epoch
 * minutes, ~29.9M in 2026 — safe under Android's 2.1B limit for >3,000 years).
 */
function createReleaseVersionCode(nowMs = Date.now()) {
  const minutes = Math.floor(Number(nowMs) / 60_000);
  return Number.isFinite(minutes) && minutes >= 2 ? minutes : 2;
}

module.exports = {
  BUILD_ENV_KEYS,
  readGitShortSha,
  readPackageVersion,
  createReleaseBuildId,
  createReleaseVersionCode,
};
