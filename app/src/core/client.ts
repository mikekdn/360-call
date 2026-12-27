import { log } from './log';
import type { ChatMessage, ChatNews, GoogleServer, LooksState, RoomPeek, RoomPeople, ServerRoom, SignedIn, Viewpoint } from './models';

export type Refusal = 'refused' | 'shutOut' | 'notFound' | 'server' | 'unreachable' | 'cancelled';

/** Why a request to the server did not work. */
export class CallError extends Error {
  constructor(readonly why: Refusal, message: string, readonly wait = 0, readonly status = 0) { super(message); }

  /** What to tell someone who tried a room and password. */
  words(usual: string): string {
    if (this.why === 'shutOut') {
      const minutes = Math.max(1, Math.ceil(this.wait / 60));
      return `Too many wrong tries. Try again in ${minutes === 1 ? 'a minute' : `${minutes} minutes`}.`;
    }
    if (this.why === 'unreachable' || this.why === 'cancelled') return 'Could not reach the server.';
    return this.why === 'server' && this.message ? this.message : usual;
  }
}

type Query = Record<string, string | number>;
type Asked = { post?: object; timeout?: number; signal?: AbortSignal };

/**
 * Requests to one room of one server. The room's password or link key goes in a header and never
 * in an address. The room is its plain name, which never changes; "-" asks the server itself.
 */
export class RoomClient {
  constructor(readonly server: string, readonly room: string, private readonly key: string, private readonly deviceKey: string) {}

  // Finding a room.

  /** Which room a shared link opens. */
  async whichRoom(): Promise<string> { return (await this.json<{ room: string }>({ whichRoom: 1 })).room; }
  /** The room someone typed, by the name people see. */
  find(typed: string) { return this.json<{ room: string; title?: string }>({ find: typed }); }
  peek(lastRead: number, by: string) { return this.json<RoomPeek>({ peek: lastRead, by }); }
  /** The key for a link to share. Empty if the room has none. */
  async linkKey(): Promise<string> { return (await this.json<{ key: string }>({ link: 1 })).key; }

  // Accounts: asked of the room "-", which is the server itself. Someone registers; the server's
  // owner approves them and picks their rooms.

  signIn(name: string, password: string) { return this.json<SignedIn>({ signin: 1 }, { post: { name, password } }); }
  /** Signs in with what Google signed to say who this is. */
  signInWithGoogle(credential: string) { return this.json<SignedIn>({ gsignin: 1 }, { post: { credential } }); }
  register(name: string, email: string, password: string) { return this.json({ register: 1 }, { post: { name, email, password } }); }
  /** True if the server mails a link for a new password; false if it tells the owner instead. */
  async forgotPassword(email: string): Promise<boolean> { return (await this.json<{ mail?: boolean }>({ forgot: 1 }, { post: { email } })).mail === true; }
  signOut(token: string) { return this.json({ signout: 1 }, { post: { token } }); }
  /** The rooms the signed-in account may open now. Refused once it is signed out or gone. */
  async accountRooms(): Promise<ServerRoom[]> { return (await this.json<{ rooms: ServerRoom[] }>({ account: 1 })).rooms; }
  /** The server's Google client ID, empty while signing in with Google is not set up there, and whether it has a page for the app to do it on. */
  google() { return this.json<GoogleServer>({ google: 1 }, { timeout: 8 }); }
  /** Whether the person has signed in on that page yet. Waits up to 25 seconds for it. */
  collectGoogle(secret: string, signal?: AbortSignal) { return this.json<SignedIn | { waiting: true; opened: boolean }>({ gapp: 1 }, { post: { secret }, timeout: 45, signal }); }
  /** The same small question, which needs no password, asked to find out whether the server answers at all. */
  async knock() { await this.json({ google: 1 }, { timeout: 8 }); }

  // For the owner and admins.

  /** Whether this phone may manage the server's rooms, and how many accounts wait to be approved. */
  async mayManage(): Promise<{ may: boolean; waiting: number }> { const { home, waiting = 0 } = await this.json<{ home?: boolean; waiting?: number }>({ home: 1 }); return { may: home === true, waiting }; }
  async allRooms(): Promise<ServerRoom[]> { return (await this.json<{ rooms: ServerRoom[] }>({ rooms: 1 })).rooms; }
  /** Makes a room. With no password given the server makes one up. */
  async createRoom(title: string, password: string): Promise<ServerRoom> {
    const made = await this.json<ServerRoom & { room?: string }>({ create: 1 }, { post: { title, password } });
    return { ...made, name: made.name ?? made.room! };
  }

  // Chat.

  /** The mark this device's messages carry. */
  async whoAmI(): Promise<string> { return (await this.json<{ by: string }>({ whoami: 1 }, { post: { key: this.deviceKey } })).by; }
  latestChat(signal?: AbortSignal) { return this.json<ChatNews>({}, { signal }); }
  /** Waits (up to 25 seconds) for something new after what is already shown. */
  followChat(after: number, rev: number, signal?: AbortSignal) { return this.json<ChatNews>({ after, rev }, { timeout: 45, signal }); }
  olderChat(before: number) { return this.json<ChatNews>({ before }); }
  say(text: string, name: string, extra: { reply?: number; size?: number; kind?: 'chat' | 'info' | 'ring' } = {}) {
    return this.json<{ id: number }>({}, { post: { name, key: this.deviceKey, text, kind: 'chat', size: 1, ...extra } });
  }
  react(id: number, emoji: string, name: string) { return this.json({ react: id }, { post: { name, key: this.deviceKey, emoji } }); }
  edit(id: number, text: string, name: string) { return this.json({ edit: id }, { post: { name, key: this.deviceKey, text } }); }
  tellTyping(name: string) { return this.json({ typing: 1 }, { post: { name } }); }
  tellSeen(id: number, name: string) { return this.json({ seen: id }, { post: { name } }); }
  async search(words: string): Promise<ChatMessage[]> { return (await this.json<ChatNews>({ search: words })).messages; }
  /** The title of the page behind a web address. The server looks it up, so no phone visits a link just because it was posted. */
  pageTitle(address: string) { return this.json<{ title: string; site: string }>({ preview: address }); }
  async wholeChat(): Promise<string> { return (await this.send(this.address({ export: 1 }), {}, 30)).text(); }
  remove(id: number, name: string) { return this.json({ delete: id }, { post: { name, key: this.deviceKey } }); }

  // Files. The phone's own file code does the sending and fetching (src/ui/files.ts); these say where and with what.

  sendFileTo(name: string, from: string, type: string, voice?: number) {
    return { url: this.address({ file: name, from, ...(voice ? { voice } : {}) }), headers: { ...this.signed(), 'X-Device-Key': this.deviceKey, 'Content-Type': type } };
  }
  file(id: string) { return { url: this.address({ get: id }), headers: this.signed() }; }
  /** A device's profile picture. */
  picture(by: string) { return { url: this.address({ avatar: by }), headers: this.signed() }; }
  /** Where to send this device's own; the server takes a small JPEG only. */
  myPicture() { return { url: this.address({ avatar: 1 }), headers: { ...this.signed(), 'X-Device-Key': this.deviceKey, 'Content-Type': 'image/jpeg' } }; }

  // The call.

  /** Who is in the call, asked from outside it. With [viewer], also who else has the room open. */
  people(viewer?: string, name?: string) { return this.json<RoomPeople>({ who: 1, ...(viewer ? { at: viewer, as: name ?? '' } : {}) }); }

  /** Says which place this device sends from (0: none), and learns who else is where. */
  here(place: number, name: string, viewer: string) {
    return place > 0
      ? this.json<RoomPeople>({ here: place, in: viewer }, { post: { name } })
      : this.json<RoomPeople>({ who: 1, in: viewer, as: name });
  }
  leaveCall(viewer: string) { return this.json<RoomPeople>({ who: 1, out: viewer }); }

  /** Swaps this side's offer for the media server's answer. [session] is what to end afterwards. */
  async setUp(way: 'whep' | 'whip', stream: string, offer: string, signal?: AbortSignal): Promise<{ answer: string; session: string | null }> {
    const url = `${this.server}/media/${encode(stream)}/${way}`;
    const answer = await this.send(url, { method: 'POST', body: offer, headers: { 'Content-Type': 'application/sdp' } }, 10, signal);
    const place = answer.headers.get('location');
    // The key goes with the request that ends the session, so it must be this same server's.
    const session = !place ? null : place.startsWith('/') && !place.startsWith('//') ? this.server + place
      : place.startsWith(`${this.server}/`) ? place : null;
    return { answer: await answer.text(), session };
  }
  async end(session: string) { await this.send(session, { method: 'DELETE' }, 5).catch(() => {}); }

  /** Tells the server how the app crashed. What to say: serve-viewer.js, "Crash reports". */
  reportCrash(report: object) { return this.json({ crash: 1 }, { post: report }); }

  // An introduction for a call straight between two phones. The server keeps it for ten minutes, for whoever has the code.

  async leaveIntro(part: 'offer' | 'answer', code: string, text: string) { await this.send(this.address({ direct: code, part }), { method: 'POST', body: text, headers: { 'Content-Type': 'text/plain' } }, 15); }
  /** The other phone's part. An answer that has not come yet is empty, after a wait of up to 25 seconds. */
  async collectIntro(part: 'offer' | 'answer', code: string, signal?: AbortSignal): Promise<string> { return (await this.json<{ text: string }>({ direct: code, part }, { timeout: 45, signal })).text; }

  // The shared view.

  look(viewer: string, name: string, tanH: number, tanV: number, post: object) {
    return this.json<LooksState>({ look: viewer }, { post: { tanH, tanV, name, ...post } });
  }
  async viewpoints(): Promise<Viewpoint[]> { return (await this.json<{ spots: Viewpoint[] }>({ spots: 1 })).spots; }
  async saveViewpoint({ name, yaw, pitch }: Viewpoint): Promise<Viewpoint[]> { return (await this.json<{ spots: Viewpoint[] }>({ spot: name }, { post: { yaw, pitch } })).spots; }
  async removeViewpoint(name: string): Promise<Viewpoint[]> { return (await this.json<{ spots: Viewpoint[] }>({ spot: name }, { post: { remove: true } })).spots; }
  /** Waits (up to 10 seconds) for the shared view to change. */
  followLooks(after: number, signal?: AbortSignal) { return this.json<LooksState>({ looks: after }, { timeout: 25, signal }); }

  // Requests.

  private address(query: Query) {
    const words = Object.entries(query).map(([name, value]) => `${name}=${encode(String(value))}`).join('&');
    return `${this.server}/chat/${encode(this.room)}${words && `?${words}`}`;
  }
  private signed(): Record<string, string> { return this.key ? { 'X-Call-Key': this.key } : {}; }

  private async json<Answer = unknown>(query: Query, { post, timeout = 15, signal }: Asked = {}): Promise<Answer> {
    const url = this.address(query);
    const answer = await this.send(url, post ? { method: 'POST', body: JSON.stringify(post), headers: { 'Content-Type': 'application/json' } } : {}, timeout, signal);
    try { return await answer.json() as Answer; } catch { throw new CallError(signal?.aborted ? 'cancelled' : 'server', ''); }
  }

  private async send(url: string, asked: { method?: string; body?: string; headers?: Record<string, string> }, seconds: number, signal?: AbortSignal): Promise<Response> {
    if (signal?.aborted) throw new CallError('cancelled', '');
    const stop = new AbortController();
    const cancel = () => stop.abort();
    signal?.addEventListener('abort', cancel);
    const late = setTimeout(cancel, seconds * 1000);
    let answer: Response;
    try {
      answer = await fetch(url, { ...asked, headers: { ...asked.headers, ...this.signed() }, signal: stop.signal, cache: 'no-store' });
    } catch (problem) {
      if (!signal?.aborted) log.note('server', `${what(url)}: ${stop.signal.aborted ? `no answer in ${seconds} s` : `not reached, ${(problem as Error)?.message}`}`);
      throw new CallError(signal?.aborted ? 'cancelled' : 'unreachable', '');
    } finally {
      clearTimeout(late);
      signal?.removeEventListener('abort', cancel);
    }
    if (answer.ok) return answer;
    const said = await answer.json().catch(() => ({})) as { error?: string; wait?: number };
    const why: Refusal = answer.status === 401 ? 'refused' : answer.status === 404 ? 'notFound' : answer.status === 429 && said.wait ? 'shutOut' : 'server';
    // (Nobody sending to a place is no problem, and is asked about every few seconds.)
    if (!(why === 'notFound' && url.includes('/media/'))) log.note('server', `${what(url)}: ${answer.status} ${said.error ?? ''}`);
    throw new CallError(why, said.error ?? '', said.wait ?? 60, answer.status);
  }
}

/** What a request was for, without the address, the room or anything typed. */
const what = (url: string) => (/\/(whip|whep)\b/.exec(url)?.[1] ?? `chat ${/\?(\w+)=/.exec(url)?.[1] ?? ''}`);

/** Percent-encodes everything but letters, digits and - _ . ~ */
export const encode = (text: string) =>
  encodeURIComponent(text).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);
