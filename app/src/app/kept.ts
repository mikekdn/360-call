import * as Crypto from 'expo-crypto';
import { Directory, File, Paths } from 'expo-file-system';
import * as SecureStore from 'expo-secure-store';

import { log } from '../core/log';

/** A room this phone has joined. What opens it (a password, link key or account key) is kept apart, in the phone's safe store. */
export type SavedRoom = {
  server: string;
  /** The plain name, which never changes and is what addresses use. */
  name: string;
  /** The name people see. */
  title: string;
  /** The newest message that has been on screen here. */
  lastRead: number;
  like: string;
  notify: boolean;
  /** On the list because the signed-in account may open it, with that account's key. */
  account?: boolean;
};
export const idOf = (room: { server: string; name: string }) => `${room.server}/${room.name}`;

/** What is no secret, in one plain file. */
export type Kept = {
  rooms: SavedRoom[];
  name: string;
  /** Which joining a room by its name starts from. A room on the list has its own. */
  server: string;
  account: { server: string; name: string } | null;
  /** This device's mark on each server. */
  marks: Record<string, string>;
  /** The servers that have this person's picture as it is now. */
  faceSent: string[];
  /** Has turned a 360 view with a finger once. */
  lookedAround: boolean;
};
const none: Kept = { rooms: [], name: '', server: '', account: null, marks: {}, faceSent: [], lookedAround: false };
const place = () => new File(Paths.document, 'app.json');

export function readKept(): Kept {
  try { return { ...none, ...JSON.parse(place().textSync()) }; } catch { return none; }
}
export function keep(kept: Kept) { try { place().write(JSON.stringify(kept)); } catch (problem) { log.note('app', `not kept: ${(problem as Error)?.message}`); } }

// Secrets. (The safe store takes only plain letters in a name, so a room's is made into a number.)

let secrets: Record<string, string> = {};
const called = async (name: string) => (await Crypto.digestStringAsync(Crypto.CryptoDigestAlgorithm.SHA256, name)).slice(0, 40);

/** Reads what the rooms need once, so that opening one does not wait. */
export async function readSecrets(names: string[]) {
  for (const name of names) secrets[name] = (await SecureStore.getItemAsync(await called(name)).catch(() => null)) ?? '';
}
export const secret = (name: string) => secrets[name] ?? '';
export async function keepSecret(name: string, value: string) {
  secrets[name] = value;
  await SecureStore.setItemAsync(await called(name), value);
}
export async function dropSecret(name: string) {
  delete secrets[name];
  await SecureStore.deleteItemAsync(await called(name)).catch(() => {});
}

/** This phone's own secret, made up once. The server turns it into the mark on its messages. */
export let deviceKey = '';
export async function readDeviceKey() {
  deviceKey = (await SecureStore.getItemAsync('device')) ?? '';
  if (deviceKey) return;
  deviceKey = Array.from(Crypto.getRandomValues(new Uint8Array(24)), (byte) => byte.toString(16).padStart(2, '0')).join('');
  await SecureStore.setItemAsync('device', deviceKey);
}

/** The one room version 0.1 kept, taken over into the list. */
export async function firstRoom(): Promise<{ server: string; room: string; title: string; key: string; name: string } | null> {
  const kept = await SecureStore.getItemAsync('room').catch(() => null);
  if (!kept) return null;
  await SecureStore.deleteItemAsync('room');
  try { return JSON.parse(kept); } catch { return null; }
}

/** Files fetched for the chat, which the phone may clear when it is full. */
export function fetchedFolder() {
  const folder = new Directory(Paths.cache, 'chat');
  if (!folder.exists) folder.create({ intermediates: true });
  return folder;
}
