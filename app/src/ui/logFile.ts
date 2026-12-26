import { File, Paths } from 'expo-file-system';
import { AppState, Platform, Share } from 'react-native';

import app from '../../app.json';
import { lastEnds } from '../../modules/pano-view';
import type { RoomClient } from '../core/client';
import { cleaned, log } from '../core/log';

const { version, ios } = app.expo as { version: string; ios: { buildNumber?: string } };
const its = Platform.constants as { Brand?: string; Model?: string; Release?: string; osVersion?: string; interfaceIdiom?: string };
export const appVersion = `${version}${ios.buildNumber ? ` (${ios.buildNumber})` : ''}`;
const device = Platform.OS === 'android' ? `${its.Brand} ${its.Model}` : `Apple ${its.interfaceIdiom ?? 'phone'}`;
const system = Platform.OS === 'android' ? `Android ${its.Release}` : `iOS ${its.osVersion}`;

const lines = new File(Paths.document, 'log.txt');
const report = new File(Paths.document, 'crash.json');
const ON_SCREEN = 'app: on screen';

type Crash = { kind: string; version: string; device: string; system: string; when: string; what: string; trace: string; log: string };
/** Nothing can be sent while crashing, so it is written down and sent on the next start. */
const writeCrash = (kind: string, when: string, what: string, trace: string) =>
  report.write(JSON.stringify({ kind, version: `shared app ${appVersion}`, device, system, when, what: cleaned(what), trace: cleaned(trace), log: log.end(12_000) } satisfies Crash));

/** Call once, first thing. The log must never be what stops the app, so nothing in here may throw. */
export function startLog() {
  try {
    log.begin(lines.exists ? lines.textSync() : '');
    // The app notes when it goes to the background. If that is missing, the run before ended while on
    // screen: a crash in the phone's own code, or one that this code could not catch.
    const last = log.text().split('\n').filter((line) => /  app: /.test(line)).pop() ?? '';
    if (last.endsWith(ON_SCREEN) && !report.exists) writeCrash('ended on screen', last.slice(0, 19), 'The app ended while it was on screen, with no error of its own.', '');
    log.keep = (text, fresh) => { try { lines.write(text, { append: !fresh }); } catch { /* the phone may be full */ } };
  } catch { /* no log then */ }
  log.note('app', `started, version ${appVersion}, ${device}, ${system}`);
  log.note('app', ON_SCREEN.slice(5));
  AppState.addEventListener('change', (now) => {
    if (now === 'active') log.note('app', ON_SCREEN.slice(5)); else if (now === 'background') log.note('app', 'in the background');
  });

  const usual = ErrorUtils.getGlobalHandler();
  ErrorUtils.setGlobalHandler((error: Error, fatal) => {
    log.note('error', `${fatal ? 'ended the app' : 'caught'}: ${error?.message} ${(error?.stack ?? '').split('\n').slice(0, 6).join(' ')}`);
    try { if (fatal) writeCrash('app crash', new Date().toISOString().replace('T', ' ').slice(0, 19), error?.message ?? 'unknown', error?.stack ?? ''); } catch { /* as above */ }
    usual(error, fatal);
  });
}

/** What Android remembers of runs that crashed or froze since the last look, each told once. */
function phoneEnds(): Crash[] {
  const place = new File(Paths.document, 'ends.txt');
  const since = place.exists ? Number(place.textSync()) : 0;
  const found = lastEnds().filter((one) => one.at > since);
  if (found.length) place.write(String(Math.max(...found.map((one) => one.at))));
  return found.map(({ at, kind, what, trace }) => ({ kind, version: `shared app ${appVersion}`, device, system, when: new Date(at).toISOString().replace('T', ' ').slice(0, 19), what: cleaned(what), trace: cleaned(trace), log: log.end(12_000) }));
}

/** Sends the report of a crash to the room's own server, which keeps it in logs/crashes.jsonl. */
export async function sendCrash(client: RoomClient) {
  try {
    const ends = phoneEnds();
    if (!report.exists && !ends.length) return;
    if (report.exists) await client.reportCrash(JSON.parse(await report.text()));
    for (const one of ends) await client.reportCrash(one);
    if (report.exists) report.delete();
    log.note('app', 'crash report sent');
  } catch { log.note('app', 'crash report not sent, tried again at the next start'); }
}

export const shareLog = () => Share.share({ title: '360 Call log', message: `360 Call log\n\n${log.text()}` });
