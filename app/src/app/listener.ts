import { AppState, Platform } from 'react-native';

import { listen, onOpened } from '../../modules/pano-view';
import { emptyLog, follow, lastId, load, worthTelling } from '../core/chatLog';
import { log } from '../core/log';
import { app } from './app';
import { idOf } from './kept';
import { notices } from './notices';

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
/** Each room listened to keeps one request open, so only the first ones on the list. */
const MOST = 8;

/**
 * Hears of messages and calls in every room with its notices on while the app is not on screen. (The
 * server has no push.) Android lets this run for as long as the app is not swiped away, with a
 * standing notice; an iPhone only for a short while, and now and then after that (src/app/later.ts).
 * The room that is open hears for itself (room.ts).
 */
class Listener {
  private readonly rooms = new Map<string, AbortController>();

  start() {
    const look = () => this.follow();
    app.subscribe(look);
    AppState.addEventListener('change', look);
    onOpened(({ room, answer }) => app.answer(room, answer));
    look();
  }

  private allowed = false;
  private follow() {
    const { ready, rooms, open } = app.state;
    if (!ready) return;
    const wanted = rooms.filter((one) => one.notify);
    const any = wanted.length > 0;
    // (Said while the app is on screen: Android starts nothing like it from the background.)
    if (Platform.OS === 'android' && AppState.currentState === 'active' && any !== this.allowed) { this.allowed = any; listen(any); }
    const away = AppState.currentState === 'background';
    const now = new Set(away ? wanted.map(idOf).filter((id) => id !== open?.id).slice(0, MOST) : []);
    this.rooms.forEach((stop, id) => { if (!now.has(id)) { stop.abort(); this.rooms.delete(id); } });
    now.forEach((id) => { if (!this.rooms.has(id)) { const stop = new AbortController(); this.rooms.set(id, stop); void this.hear(id, stop.signal); } });
  }

  private async hear(id: string, signal: AbortSignal) {
    let known = emptyLog;
    while (!signal.aborted) {
      const room = app.room(id);
      if (!room) return;
      try {
        const client = app.client(room);
        if (!known.loaded) { known = load(await client.latestChat(signal)); continue; }
        const news = await client.followChat(lastId(known), known.rev, signal);
        if (signal.aborted) return;
        const before = lastId(known);
        known = follow(known, news);
        for (const one of news.messages) {
          const words = one.id > before ? worthTelling(one, !!one.by && one.by === app.state.marks[room.server], app.state.name) : null;
          if (words) await notices.tell(room, words, one.kind === 'ring');
        }
        known = { ...known, messages: known.messages.slice(-1) }; // (only where it was is needed)
      } catch (problem) {
        if (signal.aborted) return;
        log.note('listener', (problem as Error)?.message || 'not reached');
        await wait(10_000);
      }
    }
  }
}
export const listener = new Listener();
