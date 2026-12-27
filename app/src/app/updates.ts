import { AppState } from 'react-native';
import * as Updates from 'expo-updates';

import { log } from '../core/log';
import { mayLook, mayRestart } from '../core/updating';
import { app } from './app';

/** Which code runs: what came with the installed app, or an update that came later. */
export const running = !Updates.isEnabled ? 'as installed, takes no updates'
  : Updates.isEmbeddedLaunch ? 'as installed' : `update ${Updates.updateId?.slice(0, 8)} of ${Updates.createdAt?.toISOString().slice(0, 16).replace('T', ' ')}`;

/**
 * New code for the installed app, without a new install. (Its phone-level parts can't come this way:
 * see README, "Updates".) The phone looks for one by itself when the app starts, and here when it comes
 * back on screen, but never during a call. A fetched one is used from the next start of the app.
 * Nothing restarts the app by itself: that takes a tap on the list of rooms.
 */
let looked = Date.now();
const busy = () => ({ call: !!app.state.direct || !!app.state.open?.state.call, room: !!app.state.open });

async function look() {
  if (!mayLook(busy(), Date.now() - looked)) return;
  looked = Date.now();
  try {
    const found = await Updates.checkForUpdateAsync();
    if (!found.isAvailable && !found.isRollBackToEmbedded) return;
    await Updates.fetchUpdateAsync();
    log.note('update', 'fetched, used from the next start');
  } catch (problem) { log.note('update', `not looked for: ${(problem as Error)?.message}`); }
}

export function startUpdates() {
  log.note('update', `${running}, app part ${Updates.runtimeVersion ?? 'none'}`);
  if (Updates.isEmergencyLaunch) log.note('update', `went back to the installed code: ${Updates.emergencyLaunchReason}`);
  if (Updates.isEnabled) AppState.addEventListener('change', (now) => { if (now === 'active') void look(); });
}

/** Whether an update has been fetched and waits for the next start. */
export const useWaitingUpdate = () => Updates.useUpdates().isUpdatePending;

export async function restartToUpdate() {
  if (!mayRestart(busy())) return;
  // (Also tells the next start that this one did not end by a crash.)
  log.note('app', 'restarts to use an update');
  await Updates.reloadAsync().catch((problem) => log.note('update', `no restart: ${(problem as Error)?.message}`));
}
