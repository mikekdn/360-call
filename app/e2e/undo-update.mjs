// Takes the newest update back (.github/workflows/undo-update.yml). Needs EXPO_TOKEN and eas-cli.
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

const BACK = /Back to ([0-9a-f-]{36})/;
/** What to go back to, from the updates newest first: an update's group, 'installed' for the code the app was installed with, or null if that is where it is. */
export function before(updates) {
  const [now] = updates;
  if (!now || now.isRollBackToEmbedded) return null;
  // (Going back sends an older update once more. A second time goes on from that older one.)
  const at = updates.findIndex((one) => one.group === (BACK.exec(now.message ?? '')?.[1] ?? now.group));
  const older = updates.slice(at + 1).find((one) => !one.isRollBackToEmbedded && !BACK.test(one.message ?? ''));
  return at < 0 || !older ? 'installed' : older.group;
}

if (process.argv[1]?.endsWith('undo-update.mjs')) {
  const { runtimeVersion } = JSON.parse(readFileSync('app.json', 'utf8')).expo;
  const eas = (...words) => execFileSync('eas', [...words, '--non-interactive'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'] });
  const { currentPage } = JSON.parse(eas('update:list', '--branch', 'main', '--runtime-version', runtimeVersion, '--limit', '50', '--json'));
  const to = before(currentPage);
  if (!to) console.log('The installed apps already run the code they were installed with.');
  else if (to === 'installed') console.log(eas('update:roll-back-to-embedded', '--channel', 'main', '--runtime-version', runtimeVersion, '--message', 'Back to the code as installed'));
  else console.log(eas('update:republish', '--group', to, '--message', `Back to ${to}`));
}
