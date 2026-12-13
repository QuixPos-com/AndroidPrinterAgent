/**
 * Makefile-style content-hash dependency tracking for PrinterAgentApp builds:
 *   1. `apk` (`npm run apk` -> `android/.../PrinterAgentApp-*.apk`)
 *   2. Docker builder image stamp (`docker/build.Dockerfile` + `docker/entrypoint.sh`)
 *
 * All paths folded into hashes are normalized to POSIX relative paths with
 * code-point sorting so hashes match byte-for-byte between the host OS and the
 * Linux Docker container.
 * @format
 */

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const {readGitShortSha} = require('./build-env');

const ROOT = path.resolve(__dirname, '..');
const CACHE_DIR = path.join(ROOT, '.build-cache');

const APK_STAMP_FILE = path.join(CACHE_DIR, 'apk-stamp.json');
const DOCKER_STAMP_FILE = path.join(CACHE_DIR, 'docker-image-stamp.json');

const ANDROID_SKIP_DIRS = new Set(['.gradle', 'build', '.cxx', '.kotlin']);
const TEST_FILE_RE = /\.(test|spec)\.[jt]sx?$/;

function sortStrings(list) {
  return list.sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
}

function toPosixRel(projectRoot, absPath) {
  return path.relative(projectRoot, absPath).split(path.sep).join('/');
}

function isForceRequested(argv = process.argv.slice(2)) {
  return (
    argv.includes('--force') ||
    argv.includes('--rebuild') ||
    process.env.FORCE_BUILD === '1' ||
    process.env.DOCKER_BUILD_NO_CACHE === '1'
  );
}

function hashFileInto(hash, projectRoot, absPath, {statOnly = false} = {}) {
  const rel = toPosixRel(projectRoot, absPath);
  if (!fs.existsSync(absPath)) {
    hash.update(`missing:${rel}\0`);
    return;
  }
  const st = fs.statSync(absPath);
  if (!st.isFile()) {
    return;
  }
  if (statOnly) {
    hash.update(`stat:${rel}:${st.size}\0`);
    return;
  }
  hash.update(`file:${rel}:${st.size}\0`);
  hash.update(fs.readFileSync(absPath));
  hash.update('\0');
}

function walkAndHash(
  hash,
  projectRoot,
  relDir,
  {skipDir, includeFile, statOnlyFile} = {},
) {
  const absDir = path.join(projectRoot, relDir);
  if (!fs.existsSync(absDir)) {
    hash.update(`missing-dir:${relDir}\0`);
    return;
  }

  function visit(dir) {
    const entries = sortStrings(fs.readdirSync(dir));
    for (const name of entries) {
      const full = path.join(dir, name);
      const rel = toPosixRel(projectRoot, full);
      let st;
      try {
        st = fs.lstatSync(full);
      } catch {
        continue;
      }
      if (st.isSymbolicLink()) {
        continue;
      }
      if (st.isDirectory()) {
        if (skipDir && skipDir(name, rel)) {
          continue;
        }
        visit(full);
      } else if (st.isFile()) {
        if (includeFile && !includeFile(name, rel)) {
          continue;
        }
        const statOnly = Boolean(statOnlyFile && statOnlyFile(name, rel));
        hashFileInto(hash, projectRoot, full, {statOnly});
      }
    }
  }

  visit(absDir);
}

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) {
      return null;
    }
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch {
    return null;
  }
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), {recursive: true});
  const tmp = `${filePath}.${process.pid}.tmp`;
  fs.writeFileSync(tmp, `${JSON.stringify(data, null, 2)}\n`);
  fs.renameSync(tmp, filePath);
}

// ---------------------------------------------------------------------------
// 1. Android APK target (`npm run apk`)
// ---------------------------------------------------------------------------

function computeApkInputHash(projectRoot = ROOT, arch = 'arm64-v8a') {
  const hash = crypto.createHash('sha256');
  hash.update(`apk-v1:${arch}\0`);

  const explicitAppBuildId = String(process.env.APP_BUILD_ID ?? '').trim();
  const gitSha = readGitShortSha(projectRoot);
  hash.update(
    JSON.stringify({
      explicitAppBuildId,
      gitSha,
    }) + '\0',
  );

  for (const rel of [
    'package.json',
    'package-lock.json',
    'App.tsx',
    'index.js',
    'app.json',
    'babel.config.js',
    'metro.config.js',
    'tsconfig.json',
    'scripts/build-apk.js',
    'scripts/build-env.js',
    'scripts/build-stamps.js',
    'scripts/run-android-gradle.js',
  ]) {
    hashFileInto(hash, projectRoot, path.join(projectRoot, rel));
  }

  walkAndHash(hash, projectRoot, 'src', {
    skipDir: name => name === '__tests__',
    includeFile: name => !TEST_FILE_RE.test(name),
  });
  walkAndHash(hash, projectRoot, 'android', {
    skipDir: name => ANDROID_SKIP_DIRS.has(name),
    includeFile: (_name, rel) => rel !== 'android/local.properties',
  });

  return hash.digest('hex');
}

function checkApkStatus(projectRoot = ROOT, arch = 'arm64-v8a') {
  const inputHash = computeApkInputHash(projectRoot, arch);
  const stampPath =
    projectRoot === ROOT
      ? APK_STAMP_FILE
      : path.join(projectRoot, '.build-cache', 'apk-stamp.json');
  const stamp = readJsonSafe(stampPath);
  if (!stamp || stamp.inputHash !== inputHash || stamp.arch !== arch) {
    return {upToDate: false, inputHash};
  }
  if (!stamp.apkFile) {
    return {upToDate: false, inputHash};
  }

  const releaseOutDir = path.join(
    projectRoot,
    'android',
    'app',
    'build',
    'outputs',
    'apk',
    'release',
  );
  const releaseNamedApk = path.join(releaseOutDir, stamp.apkFile);
  if (!fs.existsSync(releaseNamedApk)) {
    return {upToDate: false, inputHash};
  }
  const st = fs.statSync(releaseNamedApk);
  if (!st.isFile() || st.size !== stamp.apkSize) {
    return {upToDate: false, inputHash};
  }

  return {upToDate: true, inputHash, stamp};
}

function recordApkStamp(
  inputHash,
  {arch = 'arm64-v8a', apkFile, apkSize, buildId, versionCode},
  projectRoot = ROOT,
) {
  const stampPath =
    projectRoot === ROOT
      ? APK_STAMP_FILE
      : path.join(projectRoot, '.build-cache', 'apk-stamp.json');
  writeJsonAtomic(stampPath, {
    inputHash,
    arch,
    apkFile,
    apkSize,
    buildId,
    versionCode,
    updatedAt: new Date().toISOString(),
  });
}

// ---------------------------------------------------------------------------
// 2. Docker builder image stamp
// ---------------------------------------------------------------------------

function computeDockerImageInputHash(sdk, projectRoot = ROOT) {
  const hash = crypto.createHash('sha256');
  hash.update(`docker-v1:${JSON.stringify(sdk)}\0`);
  hashFileInto(
    hash,
    projectRoot,
    path.join(projectRoot, 'docker', 'build.Dockerfile'),
  );
  hashFileInto(
    hash,
    projectRoot,
    path.join(projectRoot, 'docker', 'entrypoint.sh'),
  );
  return hash.digest('hex');
}

function readDockerImageStamp(projectRoot = ROOT) {
  const stampPath =
    projectRoot === ROOT
      ? DOCKER_STAMP_FILE
      : path.join(projectRoot, '.build-cache', 'docker-image-stamp.json');
  return readJsonSafe(stampPath);
}

function recordDockerImageStamp(
  inputHash,
  imageName,
  imageId,
  projectRoot = ROOT,
) {
  const stampPath =
    projectRoot === ROOT
      ? DOCKER_STAMP_FILE
      : path.join(projectRoot, '.build-cache', 'docker-image-stamp.json');
  writeJsonAtomic(stampPath, {
    inputHash,
    imageName,
    imageId,
    updatedAt: new Date().toISOString(),
  });
}

module.exports = {
  CACHE_DIR,
  isForceRequested,
  computeApkInputHash,
  checkApkStatus,
  recordApkStamp,
  computeDockerImageInputHash,
  readDockerImageStamp,
  recordDockerImageStamp,
};
