import * as Clipboard from 'expo-clipboard';
import { File, Paths } from 'expo-file-system';
import { ImageManipulator, SaveFormat } from 'expo-image-manipulator';
import { AppState as Phone } from 'react-native';

import { readRoomLink, readServer, shownServer } from '../core/address';
import { CallError, RoomClient } from '../core/client';
import { collect, googleWay, numberOf } from '../core/googleWay';
import { log } from '../core/log';
import { isOnline, type Online } from '../core/online';
import type { ServerRoom, SignedIn } from '../core/models';
import { Store } from '../core/store';
import { LIKES } from '../core/words';
import { cards } from './cards';
import { closePage, googleClient, googlePage, googleToken, newSecret } from './google';
import { deviceKey, dropSecret, firstRoom, idOf, keep, keepSecret, readDeviceKey, readKept, readSecrets, secret, type Kept, type SavedRoom } from './kept';
import { DirectCall, readCode, readHostCode } from '../call/direct';
import { phone, sameWifi } from '../../modules/pano-view';
import { RoomModel } from './room';

/** What the list of rooms says about each one. */
export type RoomNews = { last: string; unread: number; live: number };

type AppState = Kept & {
  ready: boolean;
  news: Record<string, RoomNews>;
  open: RoomModel | null;
  /** A call straight between two phones, on a screen of its own. */
  direct: DirectCall | null;
  /** The camera looks for a hosting phone's QR code. */
  scanning: boolean;
  /** The server whose rooms this phone may create and manage, if any. */
  managed: string | null;
  /** Accounts waiting for an admin to approve them. */
  waiting: number;
  /** Rooms that server shows this phone, joined or not. */
  serverRooms: ServerRoom[];
  /** Whether each server of this phone's rooms answers. */
  online: Record<string, Online>;
  /** This person's own picture on this phone, and a number that changes with it. */
  face: string | null;
};

const ACCOUNT = 'account';
const GOOGLE = 'Sign in with Google';
const secretOf = (id: string) => `room ${id}`;
const words = (error: unknown, usual: string) => (error instanceof CallError ? error : new CallError('unreachable', '')).words(usual);
const isEmail = (text: string) => /^[^\s@<>"',;]+@[^\s@<>"',;]+\.[^\s@<>"',;]+$/.test(text);

/** Everything about this phone and this person that outlives one room. */
class App extends Store<AppState> {
  private starting: Promise<void> | null = null;
  /** The app reads what it keeps once, whichever comes first: its screen, or a wake in the background. */
  readyOnce() { return this.starting ??= this.start(); }
  private async start() {
    const kept = readKept();
    await readDeviceKey();
    await readSecrets([ACCOUNT, ...kept.rooms.map((room) => secretOf(idOf(room)))]);
    const face = new File(Paths.document, 'face.jpg');
    this.set({ ...kept, ready: true, face: face.exists ? face.uri : null });
    const first = await firstRoom();
    if (first) {
      if (!this.state.name) this.change({ name: first.name });
      await this.add({ server: first.server, name: first.room }, first.title, first.key, false);
    }
    log.note('app', `${this.state.rooms.length} rooms, ${this.state.account ? 'signed in' : 'no account'}`);
    void this.refresh();
  }

  /** Changes something that is kept between starts. */
  private change(change: Partial<Kept>) {
    this.set(change);
    const { rooms, name, server, account, marks, faceSent, lookedAround } = this.state;
    keep({ rooms, name, server, account, marks, faceSent, lookedAround });
  }

  /** This person knows how to turn the 360 view, and needs no hint any more. */
  lookedAround = () => { if (!this.state.lookedAround) this.change({ lookedAround: true }); };

  // Rooms.

  client(room: { server: string; name: string }) { return new RoomClient(room.server, room.name, secret(secretOf(idOf(room))), deviceKey); }
  room(id: string) { return this.state.rooms.find((one) => idOf(one) === id); }
  update(id: string, change: Partial<SavedRoom>) {
    const before = this.room(id);
    if (!before || Object.entries(change).every(([key, value]) => before[key as keyof SavedRoom] === value)) return;
    this.change({ rooms: this.state.rooms.map((one) => (idOf(one) === id ? { ...one, ...change } : one)) });
  }

  enter(room: SavedRoom) {
    if (this.state.open?.id === idOf(room)) return;
    this.state.open?.close();
    this.set({ open: new RoomModel(room) });
    if (!this.state.name) this.askName();
  }
  /** A room's ringing notice opened the app. */
  answer(id: string, atOnce: boolean) {
    const room = this.room(id);
    if (!room) return;
    this.enter(room);
    void this.state.open?.answer(atOnce);
  }
  leaveScreen = () => {
    this.state.open?.close();
    this.set({ open: null });
    void this.refresh();
  };
  // Phone to Phone: only the introduction goes through a server, under a code.
  private startDirect(direct: DirectCall) { cards.close(); this.set({ direct }); }
  endDirect = () => { this.state.direct?.end(); this.set({ direct: null }); };
  hostDirect = () => {
    const host = (room: SavedRoom | null) => this.startDirect(DirectCall.host(room && this.client(room), this.state.name, phone, sameWifi));
    const { rooms } = this.state;
    if (rooms.length === 1) return host(rooms[0]);
    if (!rooms.length) return host(null); // (by QR code only)
    cards.show({ title: 'Phone to Phone', text: 'The other phone types your code in the same room. Which room do you both have?', choices: [
      ...rooms.map((room) => ({ label: room.title, press: () => host(room) })), { label: 'Cancel', press: () => cards.close() }] });
  };
  joinDirect = () => cards.show({ title: 'Phone to Phone', text: 'Type the six-digit code from the hosting phone, or scan its QR code when both phones are on the same Wi-Fi.', inputs: [{ hint: 'Code: six digits', longest: 7 }], choices: [
    { label: 'Join', style: 'main', press: ([typed]) => cards.work(async () => {
      const code = readCode(typed);
      if (!code) return 'The code is six digits.';
      if (!this.state.rooms.length) return 'Join the room the host is in first, or scan the QR code.';
      this.startDirect(DirectCall.join(code, this.state.rooms.map((room) => this.client(room)), this.state.name, phone));
    }) },
    { label: 'Scan QR code', press: () => { cards.close(); this.set({ scanning: true }); } },
    { label: 'Cancel', press: () => cards.close() },
  ] });
  /** What the camera read. Says what is wrong with it, if anything. */
  scanned = (text: string): string => {
    const host = readHostCode(text);
    if (!host) return "That is not a host's code from this app.";
    this.set({ scanning: false });
    this.startDirect(DirectCall.scanned(host, this.state.name, phone, sameWifi));
    return '';
  };

  forget(room: SavedRoom) {
    const id = idOf(room);
    void dropSecret(secretOf(id));
    const { [id]: _, ...news } = this.state.news;
    this.set({ news });
    this.change({ rooms: this.state.rooms.filter((one) => idOf(one) !== id) });
  }

  /** Puts a room first on the list, with what opens it, and goes in. */
  async add(place: { server: string; name: string }, title: string, key: string, enter = true) {
    const id = idOf(place);
    const room: SavedRoom = { lastRead: 0, like: LIKES[0], notify: true, ...this.room(id), ...place, title, account: undefined };
    await keepSecret(secretOf(id), key);
    this.change({ rooms: [room, ...this.state.rooms.filter((one) => idOf(one) !== id)], server: this.state.server || shownServer(place.server) });
    if (!enter) return;
    cards.close();
    void this.sendFace(room);
    if (this.state.open?.id === id) this.leaveScreen(); // so that it opens afresh with the new key
    this.enter(room);
  }

  private looking = 0;
  /** Asks what the account may open now, then each room for its newest message and how many are unread. */
  refresh = async () => {
    const mine = ++this.looking;
    void this.askOnline();
    await this.refreshAccount();
    for (const room of this.state.rooms) {
      if (mine !== this.looking) return;
      await this.look(room);
    }
  };
  /** The servers of this phone's rooms, and the one that accounts and new rooms are on. */
  get servers() { return [...new Set([this.home, ...this.state.rooms.map((room) => room.server)])].filter((one) => one !== null); }
  private asked = 0;
  private readonly knocking = new Map<string, Promise<void>>();
  /** Asks each server whether it runs. (With no password or key: any answer will do.) */
  askOnline = async () => {
    // What was true before the phone slept, or before a long time in a room, may not be now.
    if (Date.now() - this.asked > 60_000) this.set({ online: {} });
    this.asked = Date.now();
    await Promise.all(this.servers.map((server) => {
      const asked = this.knocking.get(server) ?? this.knock(server).finally(() => this.knocking.delete(server));
      this.knocking.set(server, asked);
      return asked;
    }));
  };
  private async knock(server: string) {
    const client = new RoomClient(server, '-', '', '');
    const now: Online = await isOnline(() => client.knock()) ? 'online' : 'offline';
    if (this.state.online[server] === now) return;
    log.note('server', now);
    this.set({ online: { ...this.state.online, [server]: now } });
  }

  private async look(room: SavedRoom) {
    const client = this.client(room);
    try {
      if (!this.state.marks[room.server]) this.change({ marks: { ...this.state.marks, [room.server]: await client.whoAmI() } });
      const peek = await client.peek(room.lastRead, this.state.marks[room.server] ?? '');
      const live = (await client.people().catch(() => null))?.live ?? 0;
      this.update(idOf(room), { title: peek.title });
      this.set({ news: { ...this.state.news, [idOf(room)]: { last: peek.last ? `${peek.last.name}: ${peek.last.text}` : '', unread: peek.unread, live } } });
      await this.sendFace(room);
    } catch { /* shown as it was; asked again later */ }
  }

  // Joining.

  showAdd = () => cards.show({ title: 'Join a room', choices: [
    { label: 'Paste my invite', style: 'main', press: this.pasteInvite },
    { label: 'Type its name and password', press: this.askRoom },
    ...(this.state.managed ? [{ label: 'Create a room', press: this.askNewRoom }] : []),
    { label: 'Cancel', press: () => cards.close() },
  ] });

  /** Goes in with the link that was copied. Without one there, or if it does not work, there is a box to paste into. */
  pasteInvite = async () => {
    const copied = await Clipboard.getStringAsync().catch(() => '');
    if (!readRoomLink(copied)) return this.askLink(copied.trim() ? 'What you copied last is not an invite.' : '');
    const id = cards.show({ title: 'Opening your invite…', canDismiss: false, choices: [] });
    const problem = await this.joinByLink(copied);
    if (problem && cards.state.id === id) this.askLink(problem);
  };
  private askLink(problem: string) {
    cards.show({ title: 'Paste your invite', text: 'Copy the link you were sent, then paste it here.', inputs: [{ hint: 'https://…', longest: 1000 }], choices: [
      { label: 'Join room', style: 'main', press: ([typed]) => cards.work(() => this.joinByLink(typed)) },
      { label: 'Cancel', press: () => cards.close() },
    ] });
    cards.problem(problem);
  }

  private async joinByLink(text: string): Promise<string> {
    const link = readRoomLink(text);
    if (!link) return /\/kit(\?|#|\.|$)/.test(text) ? 'That link is for the developer page. Ask for the link to a room.' : "That is not a room's link.";
    try {
      const name = link.room ?? await new RoomClient(link.server, '-', link.key, deviceKey).whichRoom();
      const { title } = await new RoomClient(link.server, name, link.key, deviceKey).peek(0, '');
      log.note('room', 'joined by link');
      await this.add({ server: link.server, name }, title, link.key);
      return '';
    } catch (error) { return words(error, 'That link does not work any more.'); }
  }

  private askRoom = () => cards.show({ title: 'Join a room', inputs: [
    { hint: 'Server, such as call.example.org', value: this.state.server }, { hint: 'Room name', longest: 60 }, { hint: 'Room password', secret: true },
  ], choices: [
    { label: 'Join room', style: 'main', press: ([server, name, password]) => cards.work(() => this.joinRoom(server, name, password)) },
    { label: 'Cancel', press: () => cards.close() },
  ] });

  /** Joins and goes in. Gives what is wrong, or nothing. */
  async joinRoom(typed: string, name: string, password: string): Promise<string> {
    const server = readServer(typed);
    if (!server) return "Type the server's address.";
    if (!name) return "Type the room's name.";
    if (!password && server.startsWith('https:')) return 'Enter the password.';
    try {
      // What was typed is the display name, or the plain name: the server says which room it is.
      const found = await new RoomClient(server, '-', password, deviceKey).find(name);
      log.note('room', 'joined by name and password');
      await this.add({ server, name: found.room }, found.title ?? found.room, password);
      return '';
    } catch (error) {
      log.note('room', `not joined: ${error instanceof CallError ? error.why : (error as Error)?.message}`);
      return error instanceof CallError ? error.words('Wrong room or password.') : 'Something went wrong. Try again.';
    }
  }

  /** The room's password was changed: a new one, or away from it. */
  askPassword(room: SavedRoom) {
    cards.show({ title: room.title, text: 'That password is no longer right.', canDismiss: false, inputs: [{ hint: 'Room password', secret: true }], choices: [
      { label: 'Join room', style: 'main', press: async ([typed]) => { await keepSecret(secretOf(idOf(room)), typed); cards.close(); this.leaveScreen(); this.enter(this.room(idOf(room)) ?? room); } },
      { label: 'Cancel', press: () => { cards.close(); this.leaveScreen(); } },
    ] });
  }

  // This person.

  askName = () => cards.show({ title: 'What is your name?', canDismiss: !!this.state.name,
    text: 'Others in the call see it on your tile and next to your chat messages. You can change it later in the settings.',
    inputs: [{ hint: 'Your name', value: this.state.name, longest: 40 }],
    choices: [{ label: 'Save', style: 'main', press: ([name]) => { if (name) { cards.close(); this.rename(name); } } }] });

  /** Nothing typed leaves the name as it is. */
  rename(name: string) {
    const before = this.state.name;
    if (!name || name === before) return;
    this.change({ name });
    // A change of name is written into the chat, so nobody wonders who the new person is.
    if (before) this.state.open?.note(`${before} is now called ${name}`);
  }
  /** Keeps what was typed if it is a server's address. Nothing typed forgets the one before. */
  keepServer(typed: string) {
    const server = readServer(typed);
    if (server || !typed.trim()) this.change({ server: server ? shownServer(server) : '' });
  }

  /** Cuts the picture square, makes it small, keeps it here too, and gives it to the server of each room. */
  async setFace(uri: string): Promise<boolean> {
    try {
      const { width, height } = await ImageManipulator.manipulate(uri).renderAsync();
      const side = Math.min(width, height);
      const small = await ImageManipulator.manipulate(uri).crop({ originX: (width - side) / 2, originY: (height - side) / 2, width: side, height: side }).resize({ width: 160 }).renderAsync();
      const made = new File((await small.saveAsync({ format: SaveFormat.JPEG, compress: 0.85 })).uri);
      const face = new File(Paths.document, 'face.jpg');
      if (face.exists) face.delete();
      await made.copy(face);
      this.set({ face: `${face.uri}?${Date.now()}` });
      this.change({ faceSent: [] });
      for (const room of this.state.rooms) await this.sendFace(room);
      return true;
    } catch (problem) { log.note('app', `picture not set: ${(problem as Error)?.message}`); return false; }
  }
  private async sendFace(room: SavedRoom) {
    const face = new File(Paths.document, 'face.jpg');
    if (!this.state.face || this.state.faceSent.includes(room.server) || !face.exists) return;
    const { url, headers } = this.client(room).myPicture();
    const answer = await face.upload(url, { headers, httpMethod: 'POST' }).catch(() => null);
    if (answer?.status === 200 && !this.state.faceSent.includes(room.server)) this.change({ faceSent: [...this.state.faceSent, room.server] });
  }

  // Accounts. Rooms joined by link or password go on working beside this.

  get accountKey() { return secret(ACCOUNT); }
  /** The server itself, asked as the signed-in account if that is on it. */
  private office(server: string) { return new RoomClient(server, '-', this.state.account?.server === server ? this.accountKey : '', deviceKey); }
  /** The server that accounts and new rooms are on: the account's own, or the one in the settings. */
  private get home() { return this.state.account?.server ?? readServer(this.state.server); }

  private async refreshAccount() {
    const server = this.home;
    if (!server) return this.set({ managed: null, serverRooms: [] });
    const client = this.office(server);
    const { account } = this.state;
    if (account) {
      try { await this.keepAccountRooms(await client.accountRooms(), server); } catch (error) {
        if (error instanceof CallError && error.why === 'refused') {
          // Signed out by the owner, or the account is gone. (Unless it was changed meanwhile.)
          if (this.state.account === account) this.forgetAccount();
          return;
        }
      }
    }
    const may = await client.mayManage().catch(() => null);
    if (server !== this.home || may === null) return;
    // Until its owner is set up, a server shows its rooms to phones on its own network.
    this.set({ managed: may.may ? server : null, waiting: may.waiting, serverRooms: may.may && !account ? await client.allRooms().catch(() => []) : [] });
  }

  /** Makes the list match what the account may open. A room joined by its own password or link stays as it is. */
  private async keepAccountRooms(allowed: ServerRoom[], server: string) {
    const ids = new Set(allowed.map((one) => idOf({ server, name: one.name })));
    for (const room of this.state.rooms) if (room.account && !ids.has(idOf(room))) this.forget(room);
    for (const { name, title = name } of allowed) {
      const id = idOf({ server, name });
      const known = this.room(id);
      if (!known || known.account) await keepSecret(secretOf(id), this.accountKey);
      if (known) this.update(id, { title });
      else this.change({ rooms: [...this.state.rooms, { server, name, title, lastRead: 0, like: LIKES[0], notify: true, account: true }] });
    }
  }

  private forgetAccount() {
    void dropSecret(ACCOUNT);
    this.change({ account: null });
    this.set({ managed: null });
    for (const room of this.state.rooms) if (room.account) this.forget(room);
  }
  signOut = () => {
    const { account } = this.state;
    if (!account) return;
    const [client, key] = [this.office(account.server), this.accountKey];
    this.forgetAccount();
    void client.signOut(key).catch(() => {}).then(() => this.refresh());
  };

  private async signedIn(answer: SignedIn, server: string) {
    this.forgetAccount();
    await keepSecret(ACCOUNT, answer.key);
    this.change({ account: { server, name: answer.name } });
    if (!this.state.name) this.change({ name: answer.name });
    await this.keepAccountRooms(answer.rooms, server);
    log.note('account', `signed in, ${answer.rooms.length} rooms`);
    void this.refresh();
    if (answer.rooms.length) cards.close(); else cards.tell('Signed in', 'No rooms have been set for this account yet.');
  }

  private needsServer(then: (server: string) => void) {
    const server = readServer(this.state.server);
    if (server) return then(server);
    cards.show({ title: 'Which server?', text: 'Type the address of the server your account is on.', inputs: [{ hint: 'Server, such as call.example.org' }], choices: [
      { label: 'Go on', style: 'main', press: ([typed]) => { if (!readServer(typed)) return cards.problem("Type the server's address."); this.keepServer(typed); void this.refreshAccount(); then(readServer(typed)!); } },
      { label: 'Cancel', press: () => cards.close() },
    ] });
  }

  askSignIn = () => this.needsServer((server) => cards.show({ title: 'Sign in', inputs: [{ hint: 'Name', longest: 30 }, { hint: 'Password', secret: true, longest: 200 }], choices: [
    { label: 'Sign in', style: 'main', press: ([name, password]) => cards.work(async () => {
      if (!name || !password) return 'Type your name and password.';
      try { await this.signedIn(await this.office(server).signIn(name, password), server); } catch (error) { return words(error, 'Wrong name or password.'); }
    }) },
    { label: 'Forgot password', press: () => this.askForgot(server) },
    { label: 'Cancel', press: () => cards.close() },
  ] }));

  private askForgot(server: string) {
    cards.show({ title: 'Reset password', text: 'Type the email address you registered with.', inputs: [{ hint: 'Email', longest: 120, email: true }], choices: [
      { label: 'Send', style: 'main', press: ([email]) => cards.work(async () => {
        if (!isEmail(email)) return 'Type your email address.';
        try {
          cards.tell('Reset password', await this.office(server).forgotPassword(email)
            ? 'If that address has an account, a link to choose a new password is on its way. It works for 30 minutes.'
            : 'If that address has an account, the owner has been told and will give you a new password.');
        } catch (error) { return words(error, 'That did not work.'); }
      }) },
      { label: 'Cancel', press: () => cards.close() },
    ] });
  }

  askRegister = () => this.needsServer((server) => cards.show({ title: 'Register',
    text: 'Choose a name and a password. The email address is only for resetting a forgotten password. The owner has to approve the account before you can sign in.',
    inputs: [{ hint: 'Name', longest: 30 }, { hint: 'Email', longest: 120, email: true }, { hint: 'Password (8 or more)', secret: true, longest: 200 }, { hint: 'Password again', secret: true, longest: 200 }],
    choices: [
      { label: 'Register', style: 'main', press: ([name, email, password, again]) => cards.work(async () => {
        if (!name || !password) return 'Type a name and a password.';
        if (!isEmail(email)) return 'Type your email address.';
        if (password !== again) return 'The two passwords are not the same.';
        try { await this.office(server).register(name, email, password); } catch (error) { return words(error, 'That did not work.'); }
        cards.tell('Sent', 'Your registration is waiting to be approved. Sign in once the owner has approved it.');
      }) },
      { label: 'Cancel', press: () => cards.close() },
    ] }));

  signInWithGoogle = () => this.needsServer((server) => {
    cards.show({ title: GOOGLE, text: 'Asking the server…', choices: [{ label: 'Cancel', press: () => cards.close() }] });
    const { id } = cards.state;
    const cancelled = () => cards.state.id !== id || !cards.state.card;
    void (async () => {
      const office = this.office(server);
      const asked = await office.google();
      if (cancelled()) return;
      const way = googleWay(asked, googleClient);
      log.note('account', `Google: ${typeof way === 'string' ? way : 'not set up'}`);
      if (typeof way !== 'string') return cards.tell(GOOGLE, way.missing);
      if (way === 'page') return this.googleByPage(server, await newSecret());
      const token = await googleToken(asked.clientId!);
      if (token) await this.signedIn(await office.signInWithGoogle(token), server); else cards.close(id);
    })().catch((error) => { if (!cancelled()) this.googleFailed(error); });
  });
  private googleFailed(error: unknown) {
    log.note('account', `Google: ${error instanceof CallError ? error.why : (error as Error)?.message}`);
    cards.tell(GOOGLE, words(error, 'Google did not confirm that sign-in. Try again.'));
  }

  /** On the server's own page in the phone's browser; meanwhile the app asks the server whether it is done. */
  private googleByPage(server: string, { secret, sign }: { secret: string; sign: string }) {
    const text = `Your number is ${numberOf(sign)}. A page of your server opens in the browser and shows the same number. Press "Continue with Google" there, and close the page when it says "Done".`;
    const stop = new AbortController();
    let asking = new AbortController();
    const cancel = { label: 'Cancel', press: () => { stop.abort(); asking.abort(); cards.close(); } };
    const open = () => void googlePage(server, sign).catch((error: Error) => { log.note('account', `Google page: ${error.message}`); cards.problem('This phone could not open its browser.'); });
    const wait = async () => {
      cards.show({ title: GOOGLE, text, canDismiss: false, choices: [{ label: 'Open the page again', press: open }, cancel] });
      open();
      // A request from before the browser was in front may be long dead, so coming back asks afresh.
      const back = Phone.addEventListener('change', (state) => { if (state === 'active') asking.abort(); });
      try {
        const answer = await collect(() => { asking = new AbortController(); return this.office(server).collectGoogle(secret, asking.signal); }, stop.signal);
        if (stop.signal.aborted) return;
        if (answer) await this.signedIn(answer, server); else cards.tell(GOOGLE, 'That took too long. Try again.');
      } catch (error) { this.googleFailed(error); } finally { back.remove(); await closePage(); }
    };
    cards.show({ title: GOOGLE, text, choices: [{ label: 'Open the page', style: 'main', press: () => void wait() }, cancel] });
  }

  // Making rooms.

  askNewRoom = () => {
    const server = this.state.managed;
    if (!server) return;
    cards.show({ title: 'Create a room', inputs: [{ hint: 'Room name', longest: 60 }, { hint: 'Password (leave empty to have one made)', secret: true }], choices: [
      { label: 'Create room', style: 'main', press: ([title, password]) => cards.work(async () => {
        if (!title) return 'Type a name for the room.';
        try {
          const made = await this.office(server).createRoom(title, password);
          await this.add({ server, name: made.name }, made.title ?? made.name, made.password ?? password);
        } catch (error) { return words(error, 'The server did not create the room.'); }
      }) },
      { label: 'Cancel', press: () => cards.close() },
    ] });
  };
}

export const app = new App({ rooms: [], name: '', server: '', account: null, marks: {}, faceSent: [], lookedAround: false, ready: false, news: {}, open: null, direct: null, scanning: false, managed: null, waiting: 0, serverRooms: [], online: {}, face: null });
