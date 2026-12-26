import * as BackgroundTask from 'expo-background-task';
import * as TaskManager from 'expo-task-manager';
import { Platform } from 'react-native';

import { log } from '../core/log';
import { app } from './app';
import { idOf } from './kept';
import { notices } from './notices';

/**
 * iPhone: now and then iOS wakes the app for a moment while it is not on screen, when it sees fit (a
 * quarter of an hour apart at the least). Whatever came meanwhile is told then. (Android listens
 * all the time instead: listener.ts.)
 */
const NAME = 'look-later';
if (Platform.OS === 'ios') {
  TaskManager.defineTask(NAME, async () => {
    try {
      await app.readyOnce();
      for (const room of app.state.rooms.filter((one) => one.notify)) {
        const told = app.state.news[idOf(room)]?.unread ?? 0;
        const { last, unread } = await app.client(room).peek(room.lastRead, app.state.marks[room.server] ?? '');
        if (last && unread > told) await notices.tell(room, unread === 1 ? `${last.name}: ${last.text}` : `${unread} new messages. ${last.name}: ${last.text}`);
        app.set({ news: { ...app.state.news, [idOf(room)]: { last: last ? `${last.name}: ${last.text}` : '', unread, live: 0 } } });
      }
      return BackgroundTask.BackgroundTaskResult.Success;
    } catch (problem) { log.note('later', (problem as Error)?.message); return BackgroundTask.BackgroundTaskResult.Failed; }
  });
}

export async function lookLater() {
  if (Platform.OS !== 'ios') return;
  await BackgroundTask.registerTaskAsync(NAME, { minimumInterval: 15 }).catch((problem) => log.note('later', `not set up: ${problem?.message}`));
}
