import { AppState } from 'react-native';

import { phone, stopRinging } from '../../modules/pano-view';
import { Call } from '../call/call';
import { addOlder, emptyLog, follow, isNote, lastId, load, readers, rowsOf, worthTelling, writers, type ChatLog, type ChatRow } from '../core/chatLog';
import { CallError, type RoomClient } from '../core/client';
import { log as journal } from '../core/log';
import type { ChatMessage, ChatNews } from '../core/models';
import { Store } from '../core/store';
import { company, likeSize, namesIn } from '../core/words';
import { app } from './app';
import { cards } from './cards';
import { fetched, sendFile, type Outgoing } from './files';
import { idOf, type SavedRoom } from './kept';
import { notices } from './notices';
import { sounds } from './sounds';

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));

type RoomState = {
  log: ChatLog;
  typing: string[];
  seen: Record<string, number>;
  reached: boolean;
  /** How many are in the room's call, who they are ('' for no one, null until the server has said), and who else has the room open. */
  live: number;
  inCall: string | null;
  around: string[] | null;
  call: Call | null;
  /** In a call: the whole screen is the chat, or the chat lies under the call. */
  chatOnly: boolean;
  unread: number;
  /** Said for a few seconds above the buttons. */
  status: string;
  draft: string;
  /** The call goes on, and the screen takes no touches. */
  childLock: boolean;
  replyingTo: ChatMessage | null;
  editing: ChatMessage | null;
  /** Messages whose time is shown because they were tapped. */
  timesShown: ReadonlySet<number>;
  menuFor: ChatMessage | null;
  /** A message the chat should scroll to, and one to make blink there. */
  goTo: number | null;
  blinking: number | null;
};

/** One room that is open on screen: its chat, who is in its call, and the call once joined. */
export class RoomModel extends Store<RoomState> {
  readonly id: string;
  readonly client: RoomClient;
  /** The chat is scrolled to its end. */
  private atEnd = true;
  private mark = '';
  private over = new AbortController();
  private inFront = true;
  private seenSent = 0;
  private typingTold = 0;
  private loadingOlder = false;
  private noting: Promise<unknown> = Promise.resolve();
  private ringing: { card: number; end: ReturnType<typeof setTimeout> } | null = null;
  private fades: { status?: ReturnType<typeof setTimeout>; typing?: ReturnType<typeof setTimeout> } = {};
  private readonly viewer = Math.random().toString(36).slice(2, 12).padEnd(10, '0');
  private readonly appWatch;

  constructor(readonly saved: SavedRoom) {
    super({ log: emptyLog, typing: [], seen: {}, reached: true, live: 0, inCall: null, around: null, call: null, chatOnly: true, unread: 0, status: '',
      draft: '', childLock: false, replyingTo: null, editing: null, timesShown: new Set(), menuFor: null, goTo: null, blinking: null });
    this.id = idOf(saved);
    this.client = app.client(saved);
    this.appWatch = AppState.addEventListener('change', (now) => this.isInFront(now === 'active'));
    void this.followChat();
    void this.watchForCall();
  }

  get room() { return app.room(this.id) ?? this.saved; }
  private get name() { return app.state.name || 'Someone'; }

  close() {
    this.endCall();
    this.stopRinging();
    this.over.abort();
    this.appWatch.remove();
    void this.client.leaveCall(this.viewer).catch(() => {});
  }

  /** The app came back on screen, or left it. A held request does not outlive the app's sleep, so the chat is asked for afresh. */
  private isInFront(now: boolean) {
    const was = this.inFront;
    this.inFront = now;
    if (!now || was) return;
    this.markSeen();
    if (this.state.call) return;
    this.over.abort();
    this.over = new AbortController();
    void this.followChat();
    void this.watchForCall();
  }

  say = (status: string) => {
    this.set({ status });
    clearTimeout(this.fades.status);
    if (status) this.fades.status = setTimeout(() => this.set({ status: '' }), 6000);
  };

  // Following the chat.

  isMine = (message: ChatMessage) => message.kind !== 'info' && (message.by ? message.by === this.mark : message.name === app.state.name);
  rows(): ChatRow[] { return rowsOf(this.state.log, this.state.seen, this.state.timesShown, this.isMine); }

  private async followChat() {
    const { signal } = this.over;
    while (!signal.aborted) {
      try {
        if (!this.mark) this.mark = await this.client.whoAmI();
        const { log } = this.state;
        if (log.loaded) {
          const last = lastId(log);
          const news = await this.client.followChat(last, log.rev, signal);
          if (signal.aborted) return;
          const fresh = news.messages.filter((one) => one.id > last);
          this.set({ log: follow(this.state.log, news), reached: true });
          this.show(news);
          fresh.forEach((one) => this.arrived(one));
          // One sound, however many came at once.
          if (this.inFront && fresh.some((one) => !isNote(one) && !this.isMine(one))) sounds.ping();
        } else {
          const news = await this.client.latestChat(signal);
          if (signal.aborted) return;
          this.set({ log: load(news, this.room.lastRead, this.isMine), reached: true });
          this.show(news);
          journal.note('chat', 'loaded');
          void this.client.peek(0, '').then(({ title }) => app.update(this.id, { title }), () => {});
        }
        this.markSeen();
      } catch (problem) {
        if (signal.aborted) return;
        const { why = 'unreachable', wait: seconds = 0 } = problem instanceof CallError ? problem : {};
        journal.note('chat', `not reached: ${why}`);
        if (why === 'refused') return app.askPassword(this.room);
        if (why === 'shutOut') this.say((problem as CallError).words(''));
        this.set({ reached: false });
        await wait(why === 'shutOut' ? seconds * 1000 : 3000);
      }
    }
  }

  private show(news: ChatNews) {
    this.set({ seen: readers(news, this.mark, app.state.name), typing: writers(news, this.mark, app.state.name) });
    clearTimeout(this.fades.typing);
    if (this.state.typing.length) this.fades.typing = setTimeout(() => this.set({ typing: [] }), 6000);
  }

  private arrived(message: ChatMessage) {
    const mine = this.isMine(message);
    // Not for a call of a while ago, met on coming back to the app. (Clocks may differ a little.)
    if (message.kind === 'ring' && !mine && Date.now() - (message.time ?? 0) < 60_000) this.ring(message);
    if (this.state.call && !this.state.chatOnly && !isNote(message) && !mine) this.set({ unread: this.state.unread + 1 });
    const words = this.inFront || !this.room.notify ? null : worthTelling(message, mine, app.state.name);
    if (words) void notices.tell(this.room, words, message.kind === 'ring');
  }

  setAtEnd(atEnd: boolean) { const was = this.atEnd; this.atEnd = atEnd; if (atEnd && !was) this.markSeen(); }

  /** Tells the server how far this person has read, once the chat is really on screen. */
  private markSeen() {
    const last = lastId(this.state.log);
    if (!this.inFront || !this.atEnd || (this.state.call && !this.state.chatOnly) || last <= this.seenSent || !app.state.name) return;
    this.seenSent = last;
    app.update(this.id, { lastRead: Math.max(this.room.lastRead, last) });
    void this.client.tellSeen(last, this.name).catch(() => {});
  }

  loadOlder = async () => {
    const first = this.state.log.messages[0]?.id;
    if (!this.state.log.more || this.loadingOlder || first === undefined) return;
    this.loadingOlder = true;
    const older = await this.client.olderChat(first).catch(() => null);
    this.loadingOlder = false;
    if (older) this.set({ log: addOlder(this.state.log, older) });
  };

  /** Goes to a message and makes it blink, loading back to it first if need be. */
  jump = async (id: number) => {
    if (this.state.call) this.showChat(true);
    const has = () => this.state.log.messages.some((one) => one.id === id);
    for (let n = 0; n < 100 && !has() && this.state.log.more && id < this.state.log.messages[0]?.id; n++) await this.loadOlder();
    if (!has()) return this.say('That message is no longer kept.');
    this.set({ goTo: id, blinking: id });
    setTimeout(() => { if (this.state.blinking === id) this.set({ blinking: null }); }, 1200);
  };

  // Writing.

  /** A grey line in the chat, such as a change of name. One after the other, so that a "left" never overtakes its "joined". */
  note(text: string) { this.noting = this.noting.then(() => this.client.say(text, this.name, { kind: 'info' })).catch(() => {}); }

  write = (draft: string) => {
    this.set({ draft });
    if (!draft || Date.now() - this.typingTold < 3000) return;
    this.typingTold = Date.now();
    void this.client.tellTyping(this.name).catch(() => {});
  };

  send = async () => {
    const { draft, editing, replyingTo } = this.state;
    const text = draft.trim().slice(0, 500);
    if (!text) return;
    this.set({ draft: '', editing: null, replyingTo: null });
    try {
      if (editing) await this.client.edit(editing.id, text, this.name);
      else await this.client.say(text, this.name, replyingTo ? { reply: replyingTo.id } : {});
    } catch (problem) {
      if (problem instanceof CallError && problem.status === 403) return this.say(problem.message || 'The message was refused.');
      // Give the words back so they are not lost.
      if (!this.state.draft) this.set({ draft: text, editing, replyingTo });
      this.say(editing ? 'The message could not be changed.' : 'Message not sent: the server could not be reached.');
    }
  };

  reply = (message: ChatMessage | null) => this.set({ replyingTo: message, editing: null, ...(this.state.editing ? { draft: '' } : {}) });
  edit = (message: ChatMessage) => this.set({ editing: message, replyingTo: null, draft: message.text });

  sendLike = async (held: number) => {
    const { replyingTo } = this.state;
    this.set({ replyingTo: null });
    await this.client.say(this.room.like, this.name, { size: likeSize(held), ...(replyingTo ? { reply: replyingTo.id } : {}) })
      .catch(() => this.say('Message not sent: the server could not be reached.'));
  };
  react = (message: ChatMessage, emoji: string) => void this.client.react(message.id, emoji, this.name).catch(() => {});
  remove = (message: ChatMessage) => void this.client.remove(message.id, this.name).catch(() => {});
  toggleTime = (id: number) => {
    const timesShown = new Set(this.state.timesShown);
    if (!timesShown.delete(id)) timesShown.add(id);
    this.set({ timesShown });
  };

  sendFile = async (file: Outgoing) => {
    this.say(file.voice ? 'Sending the voice message…' : `Sending ${file.name}…`);
    try { await sendFile(this.client, this.name, file); this.say(''); } catch (problem) {
      this.say((problem instanceof CallError && problem.message) || (file.voice ? 'The voice message could not be sent.' : 'The file could not be sent.'));
    }
  };

  forward = async (message: ChatMessage, other: SavedRoom) => {
    this.say(`Forwarding to ${other.title}…`);
    const client = app.client(other);
    try {
      if (message.file) await sendFile(client, this.name, { uri: await fetched(this.client, message.file), name: message.file.name, type: message.file.type, voice: message.file.voice });
      else await client.say(message.text, this.name, { size: message.size ?? 1 });
      this.say(`Forwarded to ${other.title}.`);
    } catch { this.say('It could not be forwarded there.'); }
  };

  // The call.

  private async watchForCall() {
    const { signal } = this.over;
    while (!signal.aborted) {
      if (!this.state.call) {
        const people = await this.client.people(this.viewer, app.state.name).catch(() => null);
        if (signal.aborted) return;
        if (people && !this.state.call) this.set({ live: people.live, inCall: company(namesIn(people), people.live), around: people.around ?? null });
      }
      await wait(this.state.call ? 1000 : 4000);
    }
  }

  join = (video: boolean) => {
    if (this.state.call) return;
    this.stopRinging();
    if (!app.state.name) return app.askName();
    const call = new Call(this.client, this.name, phone, this.room.title);
    call.onAlert = (what) => {
      this.say(`🔔 ${what} in room ${this.room.title}`);
      sounds.alarm();
      if (AppState.currentState !== 'active') void notices.tell(this.room, `🔔 ${what}`);
      // Written in the chat too, so that the others' phones tell them.
      void this.client.say(`🔔 ${what}`, this.name).catch(() => {});
    };
    this.set({ call, chatOnly: false, unread: 0 });
    call.join({ talking: true, camera: video });
  };

  /** Only for a call the person ends. One that drops and comes back by itself says nothing. */
  endCall = () => {
    void this.state.call?.leave();
    this.set({ call: null, live: 0, chatOnly: true, childLock: false });
    this.markSeen();
  };
  showChat = (chatOnly: boolean) => { this.set({ chatOnly, ...(chatOnly ? { unread: 0 } : {}) }); if (chatOnly) this.markSeen(); };

  // Ringing.

  /** True if the server passed it on. Quietly: whoever asked says so itself. */
  ringEveryone = async (quietly = false): Promise<boolean> => {
    try { await this.client.say(`${this.name} is calling`, this.name, { kind: 'ring' }); if (!quietly) this.say('Ringing everyone in the room…'); return true; } catch { this.say('Message not sent: the server could not be reached.'); return false; }
  };

  private ring(message: ChatMessage) {
    if (this.state.call || this.ringing) return;
    const card = cards.show({ title: `${message.name} is calling`, text: `Room ${this.room.title}`, canDismiss: false, choices: [
      { label: 'Answer with voice', style: 'main', press: () => this.join(false) },
      { label: 'Answer with video', press: () => this.join(true) },
      { label: 'Decline', style: 'danger', press: () => this.stopRinging() },
    ] });
    if (this.inFront) sounds.startRinging(); // (else the phone's own notice rings)
    this.ringing = { card, end: setTimeout(() => { this.stopRinging(); this.say(`Missed call from ${message.name}.`); }, 30_000) };
  }
  private stopRinging() {
    if (!this.ringing) return;
    clearTimeout(this.ringing.end);
    cards.close(this.ringing.card);
    this.ringing = null;
    sounds.stopRinging();
    stopRinging();
  }
  /** The ringing notice opened the app: by "Answer", or to show who is calling. */
  async answer(atOnce: boolean) {
    if (atOnce) { this.stopRinging(); stopRinging(); return this.join(false); }
    if (this.ringing) return sounds.startRinging();
    for (let n = 0; n < 50 && !this.state.log.loaded; n++) await wait(100);
    const last = this.state.log.messages.findLast((one) => one.kind === 'ring');
    if (last && !this.isMine(last) && Date.now() - (last.time ?? 0) < 60_000) this.ring(last);
  }
}
