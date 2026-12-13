/**
 * Run incremental Android APK builds inside a Docker container containing
 * JDK 17, Node.js 22, and the Android SDK/NDK/CMake — no host Java or Android
 * toolchain required.
 *
 * Works like `make`:
 * - Checks content-hash stamps on the host first; exits immediately (~0.1s)
 *   when the APK output is already up to date.
 * - Keeps a lightweight idle builder container (`printer-agent-builder-<hash>`)
 *   warm so incremental builds reuse hot Gradle/Kotlin daemons and VFS state
 *   instead of paying a ~30s cold JVM startup penalty on every run.
 *
 * Usage:
 *   npm run build:docker                         # incremental arm64-v8a build
 *   npm run build:docker -- --active-arch-only   # detect connected device ABI(s) on host
 *   npm run build:docker -- --arch=armeabi-v7a   # build specific ABI(s) or "all"
 *   npm run build:docker -- --force              # force-rebuild APK
 *   npm run build:docker -- --rebuild            # force-rebuild Docker image + APK
 *   npm run build:docker -- --stop               # stop and remove the warm builder container
 * @format
 */

const {spawnSync} = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const {resolveTargetArchs} = require('./build-apk');
const {BUILD_ENV_KEYS} = require('./build-env');
const {
  CACHE_DIR,
  checkApkStatus,
  computeDockerImageInputHash,
  isForceRequested,
  readDockerImageStamp,
  recordDockerImageStamp,
} = require('./build-stamps');

const ROOT = path.resolve(__dirname, '..');
const DOCKER_DIR = path.join(ROOT, 'docker');
const DOCKERFILE = path.join(DOCKER_DIR, 'build.Dockerfile');
const IMAGE_NAME =
  process.env.PRINTER_AGENT_DOCKER_IMAGE ||
  'printer-agent-android-builder:latest';

const FORWARD_ENV_KEYS = [...BUILD_ENV_KEYS, 'GRADLE_OPTS', 'CI', 'FORCE_BUILD'];

function readAndroidSdkVersions() {
  const defaults = {
    compileSdk: '37',
    buildTools: '37.0.0',
    ndkVersion: '28.2.13676358',
  };
  const gradlePath = path.join(ROOT, 'android', 'build.gradle');
  if (!fs.existsSync(gradlePath)) {
    return defaults;
  }
  const src = fs.readFileSync(gradlePath, 'utf8');
  const match = (re, fallback) => {
    const m = src.match(re);
    return m && m[1] ? m[1].trim() : fallback;
  };
  return {
    compileSdk: match(/compileSdkVersion\s*=\s*(\d+)/, defaults.compileSdk),
    buildTools: match(
      /buildToolsVersion\s*=\s*["']([^"']+)["']/,
      defaults.buildTools,
    ),
    ndkVersion: match(/ndkVersion\s*=\s*["']([^"']+)["']/, defaults.ndkVersion),
  };
}

function runDocker(args, options = {}) {
  const res = spawnSync('docker', args, {
    cwd: ROOT,
    stdio: options.stdio ?? 'inherit',
    encoding: options.encoding,
  });
  if (res.error) {
    if (res.error.code === 'ENOENT') {
      console.error(
        'Error: `docker` CLI not found on PATH. Please install Docker first.',
      );
    } else {
      console.error('Failed to execute docker:', res.error.message);
    }
    process.exit(1);
  }
  return res;
}

function inspectImageId(imageName) {
  const res = runDocker(
    ['image', 'inspect', '--format', '{{.Id}}', imageName],
    {
      stdio: 'pipe',
      encoding: 'utf8',
    },
  );
  if (res.status !== 0) {
    return null;
  }
  return String(res.stdout || '').trim() || null;
}

function assertDockerRunning() {
  const check = runDocker(['info'], {stdio: 'pipe', encoding: 'utf8'});
  if (check.status !== 0) {
    console.error('Error: Docker daemon is not reachable.');
    if (check.stderr) {
      console.error(check.stderr.trim());
    }
    process.exit(check.status ?? 1);
  }
}

function ensureDockerImage(sdk, forceRebuild) {
  const inputHash = computeDockerImageInputHash(sdk, ROOT);
  const existingImageId = inspectImageId(IMAGE_NAME);
  const stamp = readDockerImageStamp(ROOT);

  if (
    !forceRebuild &&
    existingImageId &&
    stamp &&
    stamp.inputHash === inputHash &&
    stamp.imageName === IMAGE_NAME &&
    stamp.imageId === existingImageId
  ) {
    return existingImageId;
  }

  if (!existingImageId) {
    assertDockerRunning();
  }

  console.log(
    `[docker-build] Ensuring image ${IMAGE_NAME} (compileSdk=${sdk.compileSdk}, buildTools=${sdk.buildTools}, ndk=${sdk.ndkVersion})...`,
  );

  const buildArgs = [
    'build',
    '-f',
    DOCKERFILE,
    '-t',
    IMAGE_NAME,
    '--build-arg',
    `ANDROID_COMPILE_SDK=${sdk.compileSdk}`,
    '--build-arg',
    `ANDROID_BUILD_TOOLS=${sdk.buildTools}`,
    '--build-arg',
    `ANDROID_NDK_VERSION=${sdk.ndkVersion}`,
  ];
  if (forceRebuild) {
    buildArgs.push('--no-cache');
  }
  buildArgs.push(DOCKER_DIR);

  const buildRes = runDocker(buildArgs);
  if (buildRes.status !== 0) {
    process.exit(buildRes.status ?? 1);
  }

  const builtImageId = inspectImageId(IMAGE_NAME);
  if (builtImageId) {
    recordDockerImageStamp(inputHash, IMAGE_NAME, builtImageId, ROOT);
  }
  return builtImageId;
}

function ensureWarmContainer({
  containerName,
  repoHash,
  imageId,
  forceRecreate,
}) {
  const hostLocalProps = path.join(ROOT, 'android', 'local.properties');
  const hasHostLocalProps = fs.existsSync(hostLocalProps);
  let containerLocalPropsFile = null;
  if (hasHostLocalProps) {
    fs.mkdirSync(CACHE_DIR, {recursive: true});
    containerLocalPropsFile = path.join(CACHE_DIR, 'container-local.properties');
    const expected = 'sdk.dir=/opt/android-sdk\n';
    if (
      !fs.existsSync(containerLocalPropsFile) ||
      fs.readFileSync(containerLocalPropsFile, 'utf8') !== expected
    ) {
      fs.writeFileSync(containerLocalPropsFile, expected);
    }
  }

  const configHash = crypto
    .createHash('sha256')
    .update(
      JSON.stringify({
        v: 1,
        imageId,
        root: ROOT,
        hasHostLocalProps,
      }),
    )
    .digest('hex')
    .slice(0, 12);

  if (!forceRecreate) {
    const inspect = runDocker(
      [
        'inspect',
        '--format',
        '{{.State.Running}}|{{.Image}}|{{index .Config.Labels "com.printeragentapp.config"}}',
        containerName,
      ],
      {stdio: 'pipe', encoding: 'utf8'},
    );
    if (inspect.status === 0) {
      const [running, currentImg, currentCfg] = String(inspect.stdout || '')
        .trim()
        .split('|');
      if (
        running === 'true' &&
        (!imageId || currentImg === imageId) &&
        currentCfg === configHash
      ) {
        return;
      }
    }
  }

  runDocker(['rm', '-f', containerName], {stdio: 'pipe', encoding: 'utf8'});

  const hostNodeModules = path.join(ROOT, 'node_modules');
  if (!fs.existsSync(hostNodeModules)) {
    // Pre-create as host user so Docker doesn't create a root-owned mountpoint.
    fs.mkdirSync(hostNodeModules, {recursive: true});
  }

  const runArgs = [
    'run',
    '-d',
    '--init',
    '--name',
    containerName,
    '--label',
    `com.printeragentapp.config=${configHash}`,
    '--entrypoint',
    'sleep',
    '-v',
    `${ROOT}:/workspace`,
    '-v',
    `printer-agent-build-node-modules-${repoHash}:/workspace/node_modules`,
    '-v',
    'printer-agent-build-gradle:/cache/gradle',
    '-v',
    'printer-agent-build-npm:/cache/npm',
    '-v',
    'printer-agent-build-home:/cache/home',
  ];

  if (containerLocalPropsFile) {
    runArgs.push(
      '-v',
      `${containerLocalPropsFile}:/workspace/android/local.properties:ro`,
    );
  }

  runArgs.push(IMAGE_NAME, 'infinity');

  const startRes = runDocker(runArgs, {stdio: 'pipe', encoding: 'utf8'});
  if (startRes.status !== 0) {
    if (startRes.stderr) {
      console.error(startRes.stderr.trim());
    }
    process.exit(startRes.status ?? 1);
  }
}

function main() {
  const cliArgs = process.argv.slice(2);
  const repoHash = crypto
    .createHash('sha256')
    .update(ROOT)
    .digest('hex')
    .slice(0, 8);
  const containerName = `printer-agent-builder-${repoHash}`;

  if (cliArgs.includes('--stop')) {
    runDocker(['rm', '-f', containerName], {stdio: 'pipe', encoding: 'utf8'});
    console.log(`[docker-build] Stopped builder container ${containerName}.`);
    return;
  }

  const forceRebuildImage =
    cliArgs.includes('--rebuild') || process.env.DOCKER_BUILD_NO_CACHE === '1';
  const forceTargets = forceRebuildImage || isForceRequested(cliArgs);
  const archs = resolveTargetArchs(cliArgs);
  const archSpec = archs.join(',');

  // Fast Makefile-style preflight check on the host before touching Docker.
  const apkStatus = checkApkStatus(ROOT, archSpec);

  if (!forceTargets && apkStatus.upToDate) {
    console.log(
      `[docker-build] APK up to date (${apkStatus.stamp.apkFile}, arch: ${archSpec}). Nothing to do.`,
    );
    return;
  }

  const sdk = readAndroidSdkVersions();
  const imageId = ensureDockerImage(sdk, forceRebuildImage);

  ensureWarmContainer({
    containerName,
    repoHash,
    imageId,
    forceRecreate: forceRebuildImage,
  });

  const execArgs = ['exec'];

  if (
    typeof process.getuid === 'function' &&
    typeof process.getgid === 'function'
  ) {
    execArgs.push('-e', `HOST_UID=${process.getuid()}`);
    execArgs.push('-e', `HOST_GID=${process.getgid()}`);
  }

  const tz =
    process.env.TZ ||
    Intl.DateTimeFormat().resolvedOptions().timeZone ||
    'UTC';
  execArgs.push('-e', `TZ=${tz}`);
  execArgs.push('-e', 'METRO_CACHE_DIR=/cache/home/.cache/printer-agent-metro');

  if (forceTargets) {
    execArgs.push('-e', 'FORCE_BUILD=1');
  }

  for (const key of FORWARD_ENV_KEYS) {
    if (process.env[key] !== undefined) {
      execArgs.push('-e', `${key}=${process.env[key]}`);
    }
  }

  const innerCmd = `node scripts/build-apk.js --arch=${archSpec}${forceTargets ? ' --force' : ''}`;

  execArgs.push(
    containerName,
    '/usr/local/bin/docker-build-entrypoint.sh',
    'bash',
    '-lc',
    innerCmd,
  );

  console.log(
    `[docker-build] Running \`${innerCmd}\` inside ${containerName}...`,
  );
  const runRes = runDocker(execArgs);
  process.exitCode = runRes.status ?? 1;
}

main();
