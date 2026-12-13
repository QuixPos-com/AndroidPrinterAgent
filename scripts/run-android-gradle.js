/**
 * Run an Android Gradle task with the correct wrapper on Windows/Unix.
 * Usage: node scripts/run-android-gradle.js app:assembleRelease
 * @format
 */

const {spawnSync} = require('child_process');
const path = require('path');

const tasks = process.argv.slice(2);
if (tasks.length === 0) {
  console.error('Usage: node scripts/run-android-gradle.js <gradle-task>...');
  process.exit(1);
}

const androidDir = path.resolve(__dirname, '..', 'android');
const isWin = process.platform === 'win32';
const gradlew = path.join(androidDir, isWin ? 'gradlew.bat' : 'gradlew');

const result = isWin
  ? spawnSync('cmd.exe', ['/d', '/s', '/c', gradlew, ...tasks], {
      cwd: androidDir,
      stdio: 'inherit',
      env: process.env,
    })
  : spawnSync(gradlew, tasks, {
      cwd: androidDir,
      stdio: 'inherit',
      env: process.env,
    });

if (result.error) {
  console.error(result.error);
  process.exit(1);
}
process.exit(result.status ?? 1);
