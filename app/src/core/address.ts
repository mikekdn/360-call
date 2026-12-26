/**
 * Where a server is. From anywhere it has a proper name and one https address. On the home network
 * it is a number such as 192.168.1.50 (or a bare computer name), reached over plain http.
 */
const HOME_PORT = 8080;

const isPublic = (host: string) =>
  host.includes('.') && !host.endsWith('.local') && !/^[\d.]+$/.test(host) && !host.includes(':');

/** Scheme, host and port with no slash at the end, or null if what was typed is no address. */
export function readServer(typed: string): string | null {
  const text = typed.trim();
  if (!text || /\s/.test(text)) return null;
  const hasScheme = text.includes('://');
  // Taken apart by hand: a phone's own URL reader and Node's differ on odd input.
  const parts = /^(https?):\/\/([^/?#]*)/i.exec(hasScheme ? text : `https://${text}`);
  if (!parts) return null;
  const secure = parts[1].toLowerCase() === 'https';
  const place = /^([a-z0-9][a-z0-9._-]*)(?::(\d{1,5}))?$/.exec(parts[2].toLowerCase());
  if (!place) return null; // also turns away "user:secret@host"
  const [, host, port] = place;
  if (isPublic(host)) {
    // A public name is always reached over https, whatever was typed.
    return `https://${host}${secure && port && port !== '443' ? `:${port}` : ''}`;
  }
  if (hasScheme && secure) return `https://${host}${port ? `:${port}` : ''}`;
  return `http://${host}:${port ?? HOME_PORT}`;
}

export type RoomLink = { server: string; room: string | null; key: string };

/** Finds a room's link in what was pasted, which may have other words around it. */
export function readRoomLink(text: string): RoomLink | null {
  for (const word of text.split(/\s+/)) {
    const server = /^https?:\/\//.test(word) ? readServer(word) : null;
    if (!server) continue;
    const [, query = '', fragment = ''] = /^[^?#]*(?:\?([^#]*))?(?:#(.*))?$/.exec(word) ?? [];
    const named = value(query, 'room');
    const key = value(fragment, 'k');
    // On the home network a link may carry no key, only the room's name.
    if (key || (named && server.startsWith('http://'))) return { server, room: named || null, key };
  }
  return null;
}

function value(pairs: string, name: string): string {
  for (const pair of pairs.split('&')) {
    const at = pair.indexOf('=');
    if (at > 0 && pair.slice(0, at) === name) {
      try { return decodeURIComponent(pair.slice(at + 1)); } catch { return ''; }
    }
  }
  return '';
}

/** Names of a room's streams on the media server. */
export const PLACES = [1, 2, 3, 4, 5, 6];
export const streams = {
  /** The whole 360 picture, with the sound of the phone that sends it. */
  camera: (room: string) => room,
  /** The sharp picture of the part everyone is looking at. */
  sharp: (room: string) => `${room}-v1`,
  /** One person's own camera and microphone. */
  place: (place: number, room: string) => `${room}-p${place}`,
};

/** The link to send someone. It carries the room's link key, never the password, after a "#" so that no server log sees it. */
export const shareLink = (server: string, room: string, linkKey: string) =>
  `${server}${server.startsWith('https:') ? '/call/' : '/'}${linkKey ? `#k=${encodeURIComponent(linkKey)}` : `?room=${encodeURIComponent(room)}`}`;
/** A server's address without the parts nobody types. */
export const shownServer = (server: string) => server.replace(/^https:\/\//, '');

/** A test phone, whose server is the computer that it runs on. */
export const isTestServer = (server: string) => /^http:\/\/(10\.0\.2\.2|127\.0\.0\.1):/.test(server);
