import { CallError } from './client';
import type { GoogleServer, SignedIn } from './models';

/**
 * How this phone can sign in with Google at a server: on the server's own page, which needs nothing in
 * the app; or with the app's own client ID, where it was built with one that is in the same Google
 * project as the server's (the number a client ID starts with). Otherwise what is missing.
 */
export function googleWay(server: GoogleServer, mine: string): 'page' | 'own' | { missing: string } {
  if (!server.clientId) return { missing: `This server hasn't switched on "Sign in with Google" yet. ${ELSE}` };
  if (server.app) return 'page';
  if (mine && project(mine) === project(server.clientId)) return 'own';
  return { missing: `"Sign in with Google" isn't set up for the app on this server yet. ${ELSE}` };
}
const ELSE = 'Its owner can do that. Until then, use Sign in or Register.';
const project = (client: string) => client.split('-')[0];

/** The number that both the app and the page show, so that a page someone else sent is told apart. Made as in server/serve-viewer.js. */
export const numberOf = (sign: string) => String(parseInt(sign.slice(0, 8), 16) % 10000).padStart(4, '0');

/** Asks until the person has signed in on the page. Null if that took too long or was cancelled. */
export async function collect(ask: () => Promise<SignedIn | { waiting: true; opened: boolean }>, stop: AbortSignal, minutes = 10, pause = 1500): Promise<SignedIn | null> {
  for (const end = Date.now() + minutes * 60_000; !stop.aborted && Date.now() < end;) {
    let opened = false;
    try {
      const answer = await ask();
      if (!('waiting' in answer)) return stop.aborted ? null : answer;
      opened = answer.opened;
    } catch (problem) {
      // The phone lets go of requests while the browser is in front; that is no answer.
      if (!(problem instanceof CallError) || !['unreachable', 'cancelled'].includes(problem.why)) throw problem;
    }
    if (!opened) await new Promise((done) => setTimeout(done, pause));
  }
  return null;
}
