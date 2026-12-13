/**
 * Keep `adb reverse tcp:<port> tcp:<port>` in place for every connected
 * Android device so a debug build can always reach Metro at localhost:<port>.
 *
 * Also exports shared ADB discovery and device ABI detection helpers used by
 * `install-apk.js`, `build-apk.js`, and `docker-build.js`.
 *
 * Usage
 * -----
 *   node scripts/adb-reverse.js             # one-shot: reverse on all devices
 *   node scripts/adb-reverse.js --watch     # keep re-applying on reconnect
 *   RCT_METRO_PORT=8088 node scripts/adb-reverse.js --watch
 * @format
 */

const {spawn, spawnSync} = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const readline = require('readline');

// Keep this in sync with the Metro port (`react-native start --port`).
const PORT = process.env.RCT_METRO_PORT || 8081;

// Keep a stable order matching android/gradle.properties.
const KNOWN_ARCHS = ['armeabi-v7a', 'arm64-v8a', 'x86', 'x86_64'];

function findAdb() {
  const adbName = process.platform === 'win32' ? 'adb.exe' : 'adb';

  // 1) adb already on PATH
  const onPath = spawnSync('adb', ['version'], {encoding: 'utf8'});
  if (onPath.status === 0) {
    return 'adb';
  }

  // 2) Well-known Android SDK locations
  const candidates = [];
  const sdkRoot = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
  if (sdkRoot) {
    candidates.push(path.join(sdkRoot, 'platform-tools', adbName));
  }
  if (process.platform === 'win32') {
    const localAppData = process.env.LOCALAPPDATA || '';
    if (localAppData) {
      candidates.push(
        path.join(localAppData, 'Android', 'Sdk', 'platform-tools', adbName),
      );
    }
  } else {
    const home = os.homedir();
    candidates.push(
      path.join(home, 'Library', 'Android', 'sdk', 'platform-tools', adbName),
      path.join(home, 'Android', 'Sdk', 'platform-tools', adbName),
    );
  }
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return null;
}

function runAdb(adbBin, args, opts = {}) {
  return spawnSync(adbBin, args, {encoding: 'utf8', ...opts});
}

function listDevices(adbBin) {
  const res = runAdb(adbBin, ['devices']);
  if (res.status !== 0) {
    throw new Error(
      `adb devices failed: ${(res.stderr || res.stdout || '').trim()}`,
    );
  }
  return String(res.stdout || '')
    .split(/\r?\n/)
    .slice(1)
    .map(line => line.trim())
    .filter(Boolean)
    .map(line => line.split(/\s+/))
    .filter(parts => parts[1] === 'device')
    .map(parts => parts[0]);
}

function detectDeviceArch(adbBin, serial) {
  const res = runAdb(adbBin, [
    '-s',
    serial,
    'shell',
    'getprop',
    'ro.product.cpu.abi',
  ]);
  if (res.status !== 0) {
    throw new Error(
      `Failed to read ABI for ${serial}: ${(res.stderr || res.stdout || '').trim()}`,
    );
  }
  const abi = String(res.stdout || '').trim();
  if (!KNOWN_ARCHS.includes(abi)) {
    throw new Error(`Unsupported ABI on ${serial}: ${abi || 'none'}`);
  }
  return abi;
}

function detectConnectedArchs(adbBin) {
  const serials = listDevices(adbBin);
  if (serials.length === 0) {
    throw new Error('No Android devices detected (adb devices).');
  }
  const archSet = new Set();
  const devices = [];
  for (const serial of serials) {
    const arch = detectDeviceArch(adbBin, serial);
    devices.push({serial, arch});
    archSet.add(arch);
  }
  const archs = KNOWN_ARCHS.filter(arch => archSet.has(arch));
  return {devices, archs};
}

function reverseFor(adbBin, serial) {
  const res = runAdb(adbBin, [
    '-s',
    serial,
    'reverse',
    `tcp:${PORT}`,
    `tcp:${PORT}`,
  ]);
  const ok = res.status === 0;
  const detail = ok
    ? 'OK'
    : (res.stderr || res.stdout || '').trim() || 'failed';
  console.log(`  [${serial}] adb reverse tcp:${PORT} -> tcp:${PORT}: ${detail}`);
  return ok;
}

function reverseAll(adbBin, devices) {
  let ok = 0;
  for (const serial of devices) {
    if (reverseFor(adbBin, serial)) {
      ok++;
    }
  }
  return ok;
}

function lanIpv4() {
  const nets = os.networkInterfaces();
  for (const name of Object.keys(nets)) {
    for (const net of nets[name] || []) {
      if (net.family === 'IPv4' && !net.internal) {
        return net.address;
      }
    }
  }
  return null;
}

function watch(adbBin) {
  console.log(
    'Watching for Android devices (adb track-devices)… Ctrl+C to stop.',
  );
  const track = spawn(adbBin, ['track-devices'], {
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const rl = readline.createInterface({input: track.stdout});
  const seen = new Set();

  rl.on('line', () => {
    let devices;
    try {
      devices = listDevices(adbBin);
    } catch {
      return;
    }
    const current = new Set(devices);
    for (const serial of devices) {
      if (!seen.has(serial)) {
        seen.add(serial);
        console.log(`\nDevice connected: ${serial}`);
        reverseFor(adbBin, serial);
      }
    }
    for (const serial of [...seen]) {
      if (!current.has(serial)) {
        seen.delete(serial);
        console.log(`Device disconnected: ${serial}`);
      }
    }
  });

  track.on('exit', code => {
    if (code && code !== 0) {
      console.error(`adb track-devices exited with code ${code}.`);
    }
  });
  process.on('SIGINT', () => track.kill());
}

function main() {
  const watchMode = process.argv.includes('--watch');
  const adbBin = findAdb();

  if (!adbBin) {
    console.error(
      'adb not found. Install Android platform-tools or set ANDROID_HOME / ANDROID_SDK_ROOT.',
    );
    process.exit(1);
  }

  let devices = [];
  try {
    devices = listDevices(adbBin);
  } catch (err) {
    console.error(err.message);
    process.exit(1);
  }

  if (devices.length === 0) {
    console.warn('No Android devices connected — nothing to reverse.');
  } else {
    console.log(`Setting up adb reverse for ${devices.length} device(s)…`);
    const ok = reverseAll(adbBin, devices);
    if (ok < devices.length) {
      console.warn(
        'Some devices could not be reversed (offline or unauthorized?). ' +
          'Check the device screen for the "Allow USB debugging" prompt.',
      );
    }
    const ip = lanIpv4();
    if (ip && !watchMode) {
      console.log(
        '\nFallback if adb reverse is unavailable:\n' +
          '  open the dev menu (shake device or "adb shell input keyevent 82"),\n' +
          `  Settings -> Debug server host -> ${ip}:${PORT}`,
      );
    }
  }

  if (watchMode) {
    watch(adbBin);
  }
}

if (require.main === module) {
  main();
}

module.exports = {
  KNOWN_ARCHS,
  findAdb,
  runAdb,
  listDevices,
  detectDeviceArch,
  detectConnectedArchs,
};
