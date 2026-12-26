import { JOINED, notice } from './words';
import type { ChatMessage, ChatNews, Device } from './models';

/** The messages of one room as this device has them, kept in step with the server. */
export type ChatLog = {
  messages: ChatMessage[]; rev: number; more: boolean; loaded: boolean;
  /** The first message not read the last time this room was open, for the "New messages" line. */
  firstNew?: number;
};

export const emptyLog: ChatLog = { messages: [], rev: 0, more: false, loaded: false };
export const lastId = (log: ChatLog) => log.messages.at(-1)?.id ?? 0;

/** A grey line in the middle rather than someone's words: a change of name, someone calling. */
export const isNote = (message: ChatMessage) => !!message.kind && message.kind !== 'chat';

/** What to tell someone whose phone is not showing the room, or null: messages, calls and people coming in, from others. */
export function worthTelling(message: ChatMessage, isMine: boolean, myName: string): string | null {
  if (isMine) return null;
  if (message.kind === 'info') return message.text.endsWith(JOINED) && message.name !== myName ? message.text : null;
  return isNote(message) ? message.text : `${message.name}: ${message.file && !message.text ? message.file.name : message.text}`;
}

export const load = (news: ChatNews, readBefore = 0, isMine: (one: ChatMessage) => boolean = () => false): ChatLog => ({
  messages: news.messages, rev: news.rev ?? 0, more: news.more ?? false, loaded: true,
  firstNew: readBefore > 0 ? news.messages.find((one) => one.id > readBefore && !isNote(one) && !isMine(one))?.id : undefined,
});

/** Takes an answer to following the chat. */
export function follow(log: ChatLog, news: ChatNews): ChatLog {
  const changed = new Map((news.edits ?? []).map((one) => [one.id, one]));
  const last = lastId(log);
  return {
    ...log,
    rev: news.rev || log.rev,
    messages: [...log.messages.map((one) => changed.get(one.id) ?? one), ...news.messages.filter((one) => one.id > last)],
  };
}

export function addOlder(log: ChatLog, news: ChatNews): ChatLog {
  const first = log.messages[0]?.id ?? Infinity;
  const older = news.messages.filter((one) => one.id < first);
  return { ...log, messages: [...older, ...log.messages], more: (news.more ?? false) && older.length > 0 };
}

const isMe = (one: Device, mark: string, mine: string) => (one.by && mark ? one.by === mark : one.name === mine);
/** Who else is writing just now. */
export const writers = (news: ChatNews, mark: string, mine: string): string[] =>
  news.typers ? [...new Set(news.typers.filter((one) => !isMe(one, mark, mine)).map((one) => one.name))] : (news.typing ?? []).filter((name) => name !== mine);
/** How far each of the others has read: the furthest that any other device of that name has. */
export function readers(news: ChatNews, mark: string, mine: string): Record<string, number> {
  if (!news.seers) return Object.fromEntries(Object.entries(news.seen ?? {}).filter(([name]) => name !== mine));
  const read: Record<string, number> = {};
  for (const one of news.seers) if (!isMe(one, mark, mine)) read[one.name] = Math.max(read[one.name] ?? 0, one.id ?? 0);
  return read;
}

/**
 * The small notices that say nothing any more. No times stand beside them, so of someone coming and
 * going only the latest counts, and so of a person's names, of recording, and of anything said twice.
 */
export function staleNotices(messages: ChatMessage[]): Set<number> {
  const first = new Map<string, string>(); // a name -> the name that person first had here
  const who = (name: string) => first.get(name) ?? name;
  const latest = new Map<string, number>();
  const stale = new Set<number>();
  for (const { id, kind, text, deleted } of messages) {
    if (kind !== 'info' || !text || deleted) continue;
    const said = notice(text);
    if (said?.about === 'name') first.set(said.now, who(said.name));
    const about = said ? `${said.about} ${who(said.name)}` : `same ${text}`;
    const before = latest.get(about);
    if (before !== undefined) stale.add(before);
    latest.set(about, id);
  }
  return stale;
}

/** One line of the chat as it is drawn. */
export type ChatRow = { key: string } & (
  | { is: 'time'; time: number }
  | { is: 'who'; name: string; by?: string }
  | { is: 'new' }
  | { is: 'message'; message: ChatMessage; mine: boolean }
  | { is: 'seen'; names: string[] });

/** After a lull this long the time is shown. */
const LULL = 60 * 60 * 1000;

export function rowsOf(log: ChatLog, seen: Record<string, number>, timesShown: ReadonlySet<number>, isMine: (one: ChatMessage) => boolean): ChatRow[] {
  const rows: ChatRow[] = [];
  const read = new Map<number, string[]>();
  // Under the last real message read, never under a notice such as "joined the room".
  for (const [name, id] of Object.entries(seen)) {
    const real = log.messages.findLast((one) => one.id <= id && !isNote(one));
    if (real) read.set(real.id, [...(read.get(real.id) ?? []), name]);
  }
  let lastName: string | null = null;
  let lastTime = 0;
  const stale = staleNotices(log.messages);
  for (const message of log.messages) {
    const { id, time = 0 } = message;
    if (stale.has(id)) continue;
    const mine = isMine(message);
    if (time > 0 && time - lastTime > LULL) { rows.push({ key: `time${id}`, is: 'time', time }); lastName = null; }
    if (time > 0) lastTime = time;
    if (id === log.firstNew) rows.push({ key: 'new', is: 'new' });
    if (!isNote(message) && !mine && message.name !== lastName) rows.push({ key: `who${id}`, is: 'who', name: message.name, by: message.by });
    rows.push({ key: `m${id}`, is: 'message', message, mine });
    lastName = isNote(message) ? null : message.name;
    if (timesShown.has(id)) rows.push({ key: `sent${id}`, is: 'time', time });
    const names = read.get(id);
    if (names) rows.push({ key: `seen${id}`, is: 'seen', names: names.sort() });
  }
  return rows;
}
