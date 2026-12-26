import { Directory, File, Paths } from 'expo-file-system';
import * as Sharing from 'expo-sharing';

import { CallError, type RoomClient } from '../core/client';
import { log } from '../core/log';
import type { ChatMessage } from '../core/models';
import { fetchedFolder } from './kept';

export const LARGEST_FILE = 100 * 1024 * 1024;
export type Attached = NonNullable<ChatMessage['file']>;
/** A file to send, wherever it came from. */
export type Outgoing = { uri: string; name: string; type: string; voice?: number };

const going = new Map<string, Promise<string>>();

/** The file on this phone under its own name, fetched once. Gives its address on the phone. */
export function fetched(client: RoomClient, file: Attached): Promise<string> {
  const known = going.get(file.id);
  if (known) return known;
  const work = (async () => {
    const folder = new Directory(fetchedFolder(), file.id.replace(/[^\w-]/g, '_'));
    const place = new File(folder, file.name.replace(/[/\\:?%*|"<>#]/g, '_').slice(-80) || 'file');
    if (place.exists && place.size === file.size) return place.uri;
    if (!folder.exists) folder.create({ intermediates: true });
    if (place.exists) place.delete();
    const { url, headers } = client.file(file.id);
    await File.downloadFileAsync(url, place, { headers });
    return place.uri;
  })();
  going.set(file.id, work);
  work.catch((problem) => { going.delete(file.id); log.note('files', `not fetched: ${problem?.message}`); });
  return work;
}

export async function sendFile(client: RoomClient, from: string, { uri, name, type, voice }: Outgoing) {
  const file = new File(uri);
  if ((file.size ?? 0) > LARGEST_FILE) throw new CallError('server', 'That file is too big (the limit is 100 MB).', 0, 413);
  const { url, headers } = client.sendFileTo(name, from, type, voice);
  const answer = await file.upload(url, { headers, httpMethod: 'POST' }).catch((problem) => {
    log.note('files', `not sent: ${problem?.message}`);
    throw new CallError('unreachable', '');
  });
  if (answer.status >= 200 && answer.status < 300) return;
  log.note('files', `not sent: ${answer.status}`);
  let said = '';
  try { said = JSON.parse(answer.body).error ?? ''; } catch { /* no words of its own */ }
  throw new CallError(answer.status === 401 ? 'refused' : 'server', answer.status === 413 ? 'That file is too big.' : said, 0, answer.status);
}

/** Opens the phone's own sheet for saving or passing on a file. */
export const share = (uri: string, type?: string) => Sharing.shareAsync(uri, { mimeType: type, dialogTitle: '360 Call' });

export async function shareText(name: string, text: string) {
  const file = new File(Paths.cache, name);
  file.write(text);
  await share(file.uri, 'text/plain');
}
