import { CallError } from './client';

export type Online = 'online' | 'offline';

/** Whether what came back shows that the server runs. A refusal is an answer too; one by the https front, that nothing runs behind it, is not. */
export const answered = (problem: unknown) =>
  problem instanceof CallError && problem.status >= 400 && ![502, 503, 504].includes(problem.status);

/** Asks once more before saying offline: a phone that just woke up, or changed from Wi-Fi to mobile data, loses a request now and then. */
export async function isOnline(ask: () => Promise<unknown>, pause = 2000): Promise<boolean> {
  for (let again = false; ; again = true) {
    try { await ask(); return true; } catch (problem) { if (answered(problem)) return true; }
    if (again) return false;
    await new Promise((done) => setTimeout(done, pause));
  }
}

/** One line for all the servers of this phone's rooms, most often a single one. */
export function onlineLine(servers: { name: string; is?: Online }[]): { text: string; is?: Online } | null {
  if (!servers.length) return null;
  const [off, on] = (['offline', 'online'] as const).map((is) => servers.filter((one) => one.is === is));
  if (off.length) return { is: 'offline', text: servers.length === 1 ? 'Server offline' : off.length === 1 ? `${off[0].name} offline` : `${off.length} servers offline` };
  if (on.length < servers.length) return { text: servers.length === 1 ? 'Checking the server…' : 'Checking the servers…' };
  return { is: 'online', text: on.length === 1 ? 'Server online' : 'Servers online' };
}
