/**
 * Build a release APK (default: arm64-v8a) and copy it with arch + yymmddhhmm.
 *
 * Uses content-hash dependency tracking so unchanged inputs skip Gradle
 * entirely.
 *
 * Usage:
 *   npm run apk                                  # incremental arm64-v8a APK
 *   npm run apk -- --force                       # rebuild unconditionally
 *   npm run apk -- --arch=armeabi-v7a            # explicit ABI(s) or "all"
 *   npm run apk -- --active-arch-only            # detect connected ADB device ABI(s)
 * @format
 */

const {spawnSync} = require('child_process');
const fs = require('fs');
const path = require('path');
const {KNOWN_ARCHS, detectConnectedArchs, findAdb} = require('./adb-reverse');
const {
  createReleaseBuildId,
  createReleaseVersionCode,
  readPackageVersion,
} = require('./build-env');
const {
  checkApkStatus,
  isForceRequested,
  recordApkStamp,
} = require('./build-stamps');

const DEFAULT_ARCH = 'arm64-v8a';
const ROOT = path.resolve(__dirname, '..');
const OUT_DIR = path.join(
  ROOT,
  'android',
  'app',
  'build',
  'outputs',
  'apk',
  'release',
);
const DEFAULT_APK = path.join(OUT_DIR, 'app-release.apk');

function stamp() {
  const d = new Date();
  const p = n => String(n).padStart(2, '0');
  return (
    p(d.getFullYear() % 100) +
    p(d.getMonth() + 1) +
    p(d.getDate()) +
    p(d.getHours()) +
    p(d.getMinutes())
  );
}

function parseArchFlag(argv) {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith('--arch=')) {
      return arg.slice('--arch='.length).trim();
    }
    if (arg === '--arch' && i + 1 < argv.length) {
      return String(argv[i + 1]).trim();
    }
  }
  return String(process.env.ANDROID_ARCH ?? '').trim();
}

function resolveTargetArchs(argv) {
  const detectRequested =
    argv.includes('--active-arch-only') || argv.includes('--detect-arch');
  const explicit = parseArchFlag(argv);

  if (detectRequested) {
    const adbBin = findAdb();
    if (!adbBin) {
      console.error(
        'adb not found. Install Android platform-tools or set ANDROID_HOME / ANDROID_SDK_ROOT.',
      );
      process.exit(1);
    }
    let detected;
    try {
      detected = detectConnectedArchs(adbBin);
    } catch (err) {
      console.error(err.message);
      process.exit(1);
    }
    for (const {serial, arch} of detected.devices) {
      console.log(`Device ${serial}: ${arch}`);
    }
    return detected.archs;
  }

  if (!explicit) {
    return [DEFAULT_ARCH];
  }

  if (explicit.toLowerCase() === 'all') {
    return [...KNOWN_ARCHS];
  }

  const requested = explicit
    .split(',')
    .map(a => a.trim())
    .filter(Boolean);
  const invalid = requested.filter(a => !KNOWN_ARCHS.includes(a));
  if (requested.length === 0 || invalid.length > 0) {
    console.error(
      `Unsupported --arch value "${explicit}". Valid ABIs: ${KNOWN_ARCHS.join(', ')}, all`,
    );
    process.exit(1);
  }
  const archSet = new Set(requested);
  return KNOWN_ARCHS.filter(arch => archSet.has(arch));
}

function pruneOldReleaseApks(archTag, keepFile) {
  if (!fs.existsSync(OUT_DIR)) {
    return;
  }
  const re = new RegExp(`^PrinterAgentApp-${archTag}-.*\\.apk$`, 'i');
  for (const entry of fs.readdirSync(OUT_DIR)) {
    if (re.test(entry) && entry !== keepFile) {
      try {
        fs.unlinkSync(path.join(OUT_DIR, entry));
      } catch {
        // ignore
      }
    }
  }
}

function main() {
  const cliArgs = process.argv.slice(2);
  const force = isForceRequested(cliArgs);
  const archs = resolveTargetArchs(cliArgs);
  const archSpec = archs.join(',');
  const archTag = archs.join('_');

  const apkStatus = checkApkStatus(ROOT, archSpec);

  if (!force && apkStatus.upToDate) {
    console.log(
      `[apk] Up to date (${apkStatus.stamp.apkFile}, buildId: ${apkStatus.stamp.buildId}) — skipping Gradle build.`,
    );
    return;
  }

  const buildStamp = stamp();
  const buildId = createReleaseBuildId(ROOT, buildStamp);
  const versionCode = createReleaseVersionCode();
  const pkgVersion = readPackageVersion(ROOT);
  const buildEnv = {
    ...process.env,
    APP_BUILD_ID: buildId,
    ORG_GRADLE_PROJECT_appVersionCode: String(versionCode),
    ORG_GRADLE_PROJECT_appVersionName: `${pkgVersion}.${buildStamp}`,
  };

  console.log(
    `[apk] Building release APK for: ${archs.join(', ')} (buildId: ${buildId}, versionCode: ${versionCode})`,
  );

  const gradleTasks = [
    'app:assembleRelease',
    `-PreactNativeArchitectures=${archSpec}`,
  ];

  const build = spawnSync(
    process.execPath,
    [path.join(__dirname, 'run-android-gradle.js'), ...gradleTasks],
    {cwd: ROOT, stdio: 'inherit', env: buildEnv},
  );

  if (build.status !== 0) {
    process.exit(build.status ?? 1);
  }

  if (!fs.existsSync(DEFAULT_APK)) {
    console.error(`Expected APK missing: ${DEFAULT_APK}`);
    process.exit(1);
  }

  const apkFile = `PrinterAgentApp-${archTag}-${buildStamp}.apk`;
  const named = path.join(OUT_DIR, apkFile);
  // Copy rather than rename so `app-release.apk` stays in place for Gradle's
  // `:app:packageRelease` UP-TO-DATE tracking on incremental builds.
  fs.copyFileSync(DEFAULT_APK, named);
  pruneOldReleaseApks(archTag, apkFile);

  console.log(
    `APK: ${named} (buildId: ${buildId}, versionCode: ${versionCode})`,
  );

  const apkSize = fs.statSync(named).size;
  recordApkStamp(
    apkStatus.inputHash,
    {arch: archSpec, apkFile, apkSize, buildId, versionCode},
    ROOT,
  );
}

if (require.main === module) {
  main();
}

module.exports = {
  DEFAULT_ARCH,
  parseArchFlag,
  resolveTargetArchs,
};
