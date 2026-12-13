const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const {getDefaultConfig, mergeConfig} = require('@react-native/metro-config');
const {FileStore} = require('metro-cache');

const defaultConfig = getDefaultConfig(__dirname);

/**
 * Persistent FileStore that ignores `@react-native/gradle-plugin`'s hardcoded
 * `--reset-cache` flag during release bundling unless `METRO_RESET_CACHE=1` is
 * explicitly requested.
 */
class PersistentFileStore extends FileStore {
  clear() {
    if (process.env.METRO_RESET_CACHE === '1') {
      return super.clear();
    }
  }
}

function getBabelConfigHash(projectRoot) {
  try {
    const babelPath = path.join(projectRoot, 'babel.config.js');
    return crypto
      .createHash('sha256')
      .update(fs.readFileSync(babelPath))
      .digest('hex')
      .slice(0, 8);
  } catch {
    return '0';
  }
}

function resolveMetroCacheStores() {
  const preferredDir =
    process.env.METRO_CACHE_DIR ||
    path.join(os.homedir(), '.cache', 'printer-agent-metro');
  try {
    fs.mkdirSync(preferredDir, {recursive: true});
    return [new PersistentFileStore({root: preferredDir})];
  } catch {
    return [
      new PersistentFileStore({root: path.join(os.tmpdir(), 'metro-cache')}),
    ];
  }
}

/**
 * Metro configuration
 * https://reactnative.dev/docs/metro
 *
 * @type {import('@react-native/metro-config').MetroConfig}
 */
const config = {
  cacheVersion: `${defaultConfig.cacheVersion}-${getBabelConfigHash(__dirname)}`,
  cacheStores: resolveMetroCacheStores(),
  resolver: {
    blockList: [
      /android\/app\/build(\/|\\).*/,
      /\.build-cache(\/|\\).*/,
    ],
  },
};

module.exports = mergeConfig(defaultConfig, config);
