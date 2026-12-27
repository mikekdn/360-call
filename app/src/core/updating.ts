/** When the app may look for an update of itself, and when it may restart to use one. */
export type Busy = { call: boolean; room: boolean };
const APART = 10 * 60_000;

/** Fetching takes from the same connection as a call, so never during one; and not each time the app comes back on screen. */
export const mayLook = (busy: Busy, sinceLast: number) => !busy.call && sinceLast >= APART;
/** A restart ends a call and loses what is being typed, so only from the list of rooms. */
export const mayRestart = (busy: Busy) => !busy.call && !busy.room;
