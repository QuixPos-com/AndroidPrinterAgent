/**
 * @format
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const {
  DEFAULT_ARCH,
  parseArchFlag,
  resolveTargetArchs,
} = require('../build-apk');
const {
  checkApkStatus,
  computeDockerImageInputHash,
  recordApkStamp,
} = require('../build-stamps');

function writeFile(root, rel, content = 'x') {
  const full = path.join(root, rel);
  fs.mkdirSync(path.dirname(full), {recursive: true});
  fs.writeFileSync(full, content);
}

function createFixtureRepo() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'printer-agent-stamps-'));
  writeFile(root, 'package.json', '{"name":"PrinterAgentApp","version":"0.0.7"}');
  writeFile(root, 'package-lock.json', '{}');
  writeFile(root, 'App.tsx', 'export default function App() { return null; }');
  writeFile(root, 'index.js', 'import "./App";');
  writeFile(root, 'app.json', '{"name":"PrinterAgentApp"}');
  writeFile(root, 'babel.config.js', 'module.exports = {};');
  writeFile(root, 'metro.config.js', 'module.exports = {};');
  writeFile(root, 'tsconfig.json', '{}');
  writeFile(root, 'src/index.ts', 'export const x = 1;');
  writeFile(root, 'android/build.gradle', '');
  writeFile(root, 'android/settings.gradle', '');
  writeFile(root, 'android/gradle.properties', '');
  writeFile(root, 'android/app/src/main/MainActivity.kt', 'class M');
  writeFile(root, 'scripts/build-apk.js', '');
  writeFile(root, 'scripts/build-env.js', '');
  writeFile(root, 'scripts/build-stamps.js', '');
  writeFile(root, 'scripts/run-android-gradle.js', '');
  writeFile(root, 'docker/build.Dockerfile', 'FROM scratch\n');
  writeFile(root, 'docker/entrypoint.sh', '#!/usr/bin/env bash\n');
  return root;
}

describe('build-stamps Makefile dependency tracking', () => {
  let tmpRoot;

  beforeEach(() => {
    tmpRoot = createFixtureRepo();
  });

  afterEach(() => {
    fs.rmSync(tmpRoot, {recursive: true, force: true});
  });

  test('apk target ignores test edits, invalidates on source or arch changes', () => {
    const apkFile = 'PrinterAgentApp-arm64-v8a-2612132230.apk';
    writeFile(
      tmpRoot,
      `android/app/build/outputs/apk/release/${apkFile}`,
      'apk-binary-payload',
    );

    const initial = checkApkStatus(tmpRoot, 'arm64-v8a');
    expect(initial.upToDate).toBe(false);

    recordApkStamp(
      initial.inputHash,
      {
        arch: 'arm64-v8a',
        apkFile,
        apkSize: 'apk-binary-payload'.length,
        buildId: '2612132230-abcdef1',
        versionCode: 29935000,
      },
      tmpRoot,
    );
    expect(checkApkStatus(tmpRoot, 'arm64-v8a').upToDate).toBe(true);

    // Different target architecture invalidates the stamp.
    expect(checkApkStatus(tmpRoot, 'armeabi-v7a').upToDate).toBe(false);

    // Unit-test edits do NOT invalidate the APK.
    writeFile(tmpRoot, 'src/index.test.ts', 'test()');
    writeFile(tmpRoot, 'src/__tests__/helper.ts', 'export const h = 1;');
    expect(checkApkStatus(tmpRoot, 'arm64-v8a').upToDate).toBe(true);

    // Source edit invalidates the APK.
    writeFile(tmpRoot, 'src/index.ts', 'export const x = 2;');
    expect(checkApkStatus(tmpRoot, 'arm64-v8a').upToDate).toBe(false);
  });

  test('docker image input hash reacts to SDK and Dockerfile edits', () => {
    const sdk = {
      compileSdk: '37',
      buildTools: '37.0.0',
      ndkVersion: '28.2.13676358',
    };
    const h1 = computeDockerImageInputHash(sdk, tmpRoot);
    const h2 = computeDockerImageInputHash({...sdk, compileSdk: '38'}, tmpRoot);
    expect(h2).not.toBe(h1);

    writeFile(tmpRoot, 'docker/entrypoint.sh', '#!/usr/bin/env bash\necho hi\n');
    const h3 = computeDockerImageInputHash(sdk, tmpRoot);
    expect(h3).not.toBe(h1);
  });

  test('architecture flag resolution normalizes order and supports all', () => {
    const prevEnv = process.env.ANDROID_ARCH;
    delete process.env.ANDROID_ARCH;
    try {
      expect(parseArchFlag(['--arch=armeabi-v7a'])).toBe('armeabi-v7a');
      expect(parseArchFlag(['--arch', 'x86_64'])).toBe('x86_64');
      expect(resolveTargetArchs([])).toEqual([DEFAULT_ARCH]);
      expect(resolveTargetArchs(['--arch=x86_64,armeabi-v7a'])).toEqual([
        'armeabi-v7a',
        'x86_64',
      ]);
      expect(resolveTargetArchs(['--arch=all'])).toEqual([
        'armeabi-v7a',
        'arm64-v8a',
        'x86',
        'x86_64',
      ]);
    } finally {
      if (prevEnv === undefined) {
        delete process.env.ANDROID_ARCH;
      } else {
        process.env.ANDROID_ARCH = prevEnv;
      }
    }
  });
});
