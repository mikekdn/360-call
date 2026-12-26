import * as Notifications from 'expo-notifications';
import { Platform } from 'react-native';

import { ring } from '../../modules/pano-view';
import { log } from '../core/log';
import { app } from './app';
import { idOf, type SavedRoom } from './kept';

/** Notices from the phone itself while the app runs in the background. (There is no push: the server has none.) */
Notifications.setNotificationHandler({ handleNotification: async () => ({ shouldPlaySound: true, shouldSetBadge: false, shouldShowBanner: true, shouldShowList: true }) });

const MESSAGES = 'messages';

export const notices = {
  async start() {
    try {
      if (Platform.OS === 'android') {
        await Notifications.setNotificationChannelAsync(MESSAGES, { name: 'Messages', importance: Notifications.AndroidImportance.HIGH });
      }
      Notifications.addNotificationResponseReceivedListener(({ notification }) => {
        const room = app.room(String(notification.request.content.data?.room ?? ''));
        if (room) app.enter(room);
      });
    } catch (problem) { log.note('notices', `not set up: ${(problem as Error)?.message}`); }
  },
  async ask() { await Notifications.requestPermissionsAsync().catch(() => {}); },
  async tell(room: SavedRoom, body: string, call = false) {
    if (call && Platform.OS === 'android') return ring(idOf(room), room.title, body);
    await Notifications.scheduleNotificationAsync({
      content: { title: room.title, body, data: { room: idOf(room) }, sound: 'default' },
      trigger: Platform.OS === 'android' ? { channelId: MESSAGES } : null,
    }).catch((problem) => log.note('notices', `not shown: ${problem?.message}`));
  },
  clear: () => void Notifications.dismissAllNotificationsAsync().catch(() => {}),
};
