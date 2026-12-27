// Which phone-level parts the app is made of, and whether the number that stands for them still fits.
//   node e2e/native.mjs          says what differs from native.json, and fails if anything does
//   node e2e/native.mjs write    writes them down, and raises "runtimeVersion" in app.json if they differ
//
// An update reaches only installed apps with the same "runtimeVersion". So whenever anything changes that
// an update can't bring along (libraries with Kotlin or Swift in them, our own Kotlin and Swift, the
// settings in app.json), that number has to go up, and the app has to be built and installed anew.
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

process.chdir(join(import.meta.dirname, '..'));
const json = (file) => JSON.parse(readFileSync(file, 'utf8'));
// (Line ends differ between Windows and the others, pictures don't have any.)
const hash = (data) => createHash('sha256').update(data).digest('hex').slice(0, 16);
const mark = (file) => hash(/\.(png|jpe?g|wav|ttf)$/.test(file) ? readFileSync(file) : readFileSync(file, 'utf8').replaceAll('\r\n', '\n'));
const under = (folder) => (existsSync(folder) ? readdirSync(folder, { recursive: true, withFileTypes: true }) : [])
  .filter((one) => one.isFile()).map((one) => join(one.parentPath, one.name).replaceAll('\\', '/')).sort();

const parts = {};
// Libraries that bring something of their own to the phone, at any depth.
const packages = json('package-lock.json').packages;
const SIGNS = ['android', 'ios', 'expo-module.config.json', 'app.plugin.js', 'react-native.config.js'];
for (const [folder, { version }] of Object.entries(packages)) {
  if (!folder || !existsSync(folder)) continue;
  if (SIGNS.some((sign) => existsSync(join(folder, sign))) || readdirSync(folder).some((name) => name.endsWith('.podspec'))) parts[folder.replaceAll('node_modules/', '')] = version;
}
if (!parts['react-native']) throw new Error('Run "npm ci" first.');
// Our own, but not what an update does bring: TypeScript. (modules/x6-camera is in some builds only, and the app does without it.)
for (const file of [...under('modules'), ...under('plugins')]) if (!/\.tsx?$/.test(file) && !file.startsWith('modules/x6-camera/')) parts[file] = mark(file);
// The settings, without those an update may change or that only say where updates come from.
const { version, slug, owner, extra, runtimeVersion, updates, ...settings } = json('app.json').expo;
parts['app.json'] = hash(JSON.stringify(settings));
for (const file of [settings.icon, settings.android.adaptiveIcon.foregroundImage]) parts[file.replace('./', '')] = mark(file);

const before = json('native.json');
const changed = [...new Set([...Object.keys(before.parts), ...Object.keys(parts)])].filter((name) => before.parts[name] !== parts[name]).sort();
const list = changed.map((name) => `  ${name}: ${before.parts[name] ?? 'not there'} before, ${parts[name] ?? 'not there'} now`).join('\n');
if (process.argv[2] === 'write') {
  const next = changed.length && before.runtimeVersion === runtimeVersion ? String(Number(runtimeVersion) + 1) : runtimeVersion;
  writeFileSync('native.json', `${JSON.stringify({ runtimeVersion: next, parts: Object.fromEntries(Object.entries(parts).sort(([a], [b]) => (a < b ? -1 : 1))) }, null, 2)}\n`);
  writeFileSync('app.json', readFileSync('app.json', 'utf8').replace(`"runtimeVersion": "${runtimeVersion}"`, `"runtimeVersion": "${next}"`));
  console.log(changed.length ? `${list}\nWritten down. The app's phone-level parts are now number ${next}.` : 'Nothing changed.');
} else if (changed.length || before.runtimeVersion !== runtimeVersion) {
  console.log(`This changes phone-level parts of the app, which an update can't bring to installed apps:\n${list}\nRun "npm run native" and commit native.json and app.json with it. The app then has to be built and installed anew.`);
  process.exit(1);
} else console.log(`The phone-level parts are still number ${runtimeVersion}. This can go out as an update.`);
