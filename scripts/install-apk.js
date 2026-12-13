/**
 * Detect connected Android devices, build a release APK for their ABIs, install, launch.
 * @format
 */

const {spawnSync} = require('child_process');
const fs = require('fs');
const path = require('path');
const {detectConnectedArchs, findAdb, runAdb} = require('./adb-reverse');
const {
  createReleaseBuildId,
  createReleaseVersionCode,
  readPackageVersion,
} = require('./build-env');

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
const APP_ID = 'com.printeragentapp';
const LAUNCH_ACTIVITY = `${APP_ID}/.MainActivity`;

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

function launchApp(adbBin, serial) {
  console.log(`Launching on ${serial}…`);
  const launch = runAdb(adbBin, [
    '-s',
    serial,
    'shell',
    'am',
    'start',
    '-n',
    LAUNCH_ACTIVITY,
  ]);
  if (launch.status !== 0) {
    console.error(`Launch failed on ${serial}`);
    if (launch.stderr) {
      console.error(launch.stderr.trim());
    }
    return false;
  }
  return true;
}

function main() {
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

  const {devices, archs} = detected;
  for (const {serial, arch} of devices) {
    console.log(`Device ${serial}: ${arch}`);
  }

  const buildStamp = stamp();
  const buildId = createReleaseBuildId(ROOT, buildStamp);
  const versionCode = createReleaseVersionCode();
  const pkgVersion = readPackageVersion(ROOT);
  console.log(
    `Building release APK for: ${archs.join(', ')} (buildId: ${buildId}, versionCode: ${versionCode})`,
  );

  const build = spawnSync(
    process.execPath,
    [
      path.join(__dirname, 'run-android-gradle.js'),
      'app:assembleRelease',
      `-PreactNativeArchitectures=${archs.join(',')}`,
    ],
    {
      cwd: ROOT,
      stdio: 'inherit',
      env: {
        ...process.env,
        APP_BUILD_ID: buildId,
        ORG_GRADLE_PROJECT_appVersionCode: String(versionCode),
        ORG_GRADLE_PROJECT_appVersionName: `${pkgVersion}.${buildStamp}`,
      },
    },
  );
  if (build.status !== 0) {
    process.exit(build.status ?? 1);
  }

  if (!fs.existsSync(DEFAULT_APK)) {
    console.error(`Expected APK missing: ${DEFAULT_APK}`);
    process.exit(1);
  }

  const named = path.join(
    OUT_DIR,
    `PrinterAgentApp-${archs.join('_')}-${buildStamp}.apk`,
  );
  fs.copyFileSync(DEFAULT_APK, named);
  console.log(`APK: ${named}`);

  let failed = 0;
  for (const {serial} of devices) {
    console.log(`Installing on ${serial}…`);
    const install = runAdb(adbBin, ['-s', serial, 'install', '-r', named], {
      stdio: 'inherit',
    });
    if (install.status !== 0) {
      failed += 1;
      console.error(`Install failed on ${serial}`);
      continue;
    }
    if (!launchApp(adbBin, serial)) {
      failed += 1;
    }
  }

  if (failed > 0) {
    process.exit(1);
  }
  console.log(`Installed and launched on ${devices.length} device(s).`);
}

main();
