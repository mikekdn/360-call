import type { ChatMessage, RoomPeople } from './models';

/** How a line that says someone came in ends; the Android app and the web page look for these words. */
export const JOINED = 'joined the room';
export const joined = (name: string) => `${name} ${JOINED}`;
export const left = (name: string) => `${name} left the room`;

/** What a small notice in the chat is about, and whom, or null for any other. (The same words as in viewer/index.html.) */
export function notice(text: string): { about: 'coming' | 'recording'; name: string } | { about: 'name'; name: string; now: string } | null {
  const [, came] = /^(.+) (?:joined the room|left the room|is back in the room)$/.exec(text) ?? [];
  if (came) return { about: 'coming', name: came };
  const [, before, now] = /^(.+) is now called (.+)$/.exec(text) ?? [];
  if (before) return { about: 'name', name: before, now };
  const [, recorder] = /^(.+) (?:started recording the call|stopped recording)$/.exec(text) ?? [];
  return recorder ? { about: 'recording', name: recorder } : null;
}

/** A time as the chat shows it: "9:23 AM" today, "Yesterday at 9:23 AM", the weekday within a week, then the date. */
export function stamp(milliseconds: number, now = new Date()): string {
  const sent = new Date(milliseconds);
  const text = (how: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat(undefined, how).format(sent);
  const clock = text({ hour: 'numeric', minute: '2-digit' });
  const day = (one: Date) => new Date(one.getFullYear(), one.getMonth(), one.getDate()).getTime();
  const days = Math.round((day(now) - day(sent)) / 86_400_000);
  if (days <= 0) return clock;
  if (days === 1) return `Yesterday at ${clock}`;
  if (days < 7) return `${text({ weekday: 'short' })} at ${clock}`;
  return `${text({ month: 'short', day: 'numeric', ...(sent.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }) })} at ${clock}`;
}

export const fileSize = (bytes: number) => (bytes >= 1_048_576 ? `${(bytes / 1_048_576).toFixed(1)} MB` : `${Math.max(1, Math.round(bytes / 1024))} KB`);
export const length = (seconds: number) => `${Math.floor(seconds / 60)}:${String(Math.floor(seconds % 60)).padStart(2, '0')}`;

const list = (parts: string[]) => (parts.length < 2 ? parts[0] ?? '' : `${parts.slice(0, -1).join(', ')} and ${parts.at(-1)}`);
export const typingWords = (names: string[]) => (!names.length ? '' : names.length === 1 ? `${names[0]} is typing…` : `${list(names)} are typing…`);

/** Everyone known by name in a call, places first. */
export const namesIn = (people: RoomPeople) => [
  ...Object.entries(people.names).sort(([a], [b]) => Number(a) - Number(b)).map(([, name]) => name).filter(Boolean), ...(people.others ?? [])];

/** Who is there, in a few words, or '' for no one. [others] is how many there are altogether; someone the server has no name for is only counted. */
export function company(names: string[], others: number): string {
  const nameless = others - names.length;
  const parts = [...new Set(names)];
  if (!parts.length) return nameless <= 0 ? '' : nameless === 1 ? '1 other person' : `${nameless} other people`;
  if (nameless > 0) parts.push(`${nameless} more`);
  return list(parts);
}

/** Who else has the room open. */
export const hereToo = (names: string[]) => (!names.length ? 'Only you are here' : `${list(names)} ${names.length === 1 ? 'is' : 'are'} here too`);

/** A message cut into plain words and web addresses. */
export function pieces(text: string): { text: string; link: boolean }[] {
  const found: { text: string; link: boolean }[] = [];
  let at = 0;
  for (const one of text.matchAll(/https?:\/\/[^\s<>"']+[^\s<>"'.,;:!?)\]]/g)) {
    if (one.index > at) found.push({ text: text.slice(at, one.index), link: false });
    found.push({ text: one[0], link: true });
    at = one.index + one[0].length;
  }
  if (at < text.length) found.push({ text: text.slice(at), link: false });
  return found;
}

export const isPicture = (file: ChatMessage['file']) => !!file && ['image/png', 'image/jpeg', 'image/gif', 'image/webp'].includes(file.type);
export const isVideo = (file: ChatMessage['file']) => !!file && ['video/mp4', 'video/webm', 'video/quicktime'].includes(file.type);

/** The likes the like button can send, and the reactions a message can be given. */
export const LIKES = ['👍', '❤️', '👎', '💔'];
export const LIKE_NAMES = ['Thumbs up', 'Heart', 'Thumbs down', 'Broken heart'];
export const REACTIONS = ['❤️', '😆', '😮', '😢', '😡', '👍'];
export const REACTION_NAMES = ['Love', 'Laugh', 'Wow', 'Sad', 'Angry', 'Like'];
/** Holding the like grows it to three times its size over this many seconds; then it shakes for a moment, and pops. */
export const LARGEST = 3;
export const GROWS = 1.8;
export const SHAKES = 0.9;
export const likeSize = (held: number) => Math.min(LARGEST, Math.max(1, 1 + (LARGEST - 1) * held / GROWS));
