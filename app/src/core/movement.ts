import type { Aim } from './look';

/**
 * Follow movement: finds where in the 360 picture something moves, so that the view can turn there.
 * It compares the whole picture, made small, with a moment ago. The same sums and numbers as "The
 * motion tracker" in viewer/index.html, on one byte of lightness a square.
 */
export const ACROSS = 96; // 3.75 degrees a square
export const DOWN = 48;
export const EVERY_MS = 400;
const CHANGED = 26;    // how much lighter or darker a square must get to count
const LEAST = 0.0025;  // less of the picture than this changing is flicker, not movement
const MOST = 0.35;     // more than this is the whole picture changing
const NEAR = 0.2;      // radians: movement this close to the middle of the view needs no turn
export const HANDS_OFF_MS = 5000; // after a turn by hand, the tracker waits this long

const WHOLE = 2 * Math.PI;
/** The short way round from one direction to another. */
export const shortTurn = (from: number, to: number) => ((((to - from + Math.PI) % WHOLE) + WHOLE) % WHOLE) - Math.PI;

/** Somewhere that something moves, and how much of the scene there does. */
export type Moving = Aim & { weight: number };
/** A person in the 360 picture: the middle, and how far it reaches to each side and up and down, in radians. */
export type Person = Aim & { wide: number; tall: number };

/**
 * What moves between two small pictures, or null if nothing clear did: where the movement is in the
 * scene the view shows now (near), where the most of it is anywhere else (away), and how much of a
 * person moves in the scene shown (here).
 */
export function whereItMoves(now: Uint8Array, last: Uint8Array, looking: Aim, people: readonly Person[] = []): { near: Moving | null; away: Moving | null; here: number } | null {
  if (now.length !== ACROSS * DOWN || last.length !== now.length) return null;
  // Counted in cells of 8 by 8 squares (30 degrees), each square weighed by how much of the real
  // scene it covers: near the top and bottom of a 360 picture the squares are stretched thin.
  const cellsAcross = ACROSS / 8;
  const cells = new Float32Array(cellsAcross * (DOWN / 8));
  const moved: { x: number; y: number; weight: number }[] = [];
  for (let y = 0; y < DOWN; y++) {
    const lat = (0.5 - (y + 0.5) / DOWN) * Math.PI;
    if (Math.abs(lat) > 1.2) continue; // straight up and straight down: the tripod, the ceiling
    const weight = Math.cos(lat);
    for (let x = 0; x < ACROSS; x++) {
      if (Math.abs(now[y * ACROSS + x] - last[y * ACROSS + x]) <= CHANGED) continue;
      moved.push({ x, y, weight });
      cells[(y >> 3) * cellsAcross + (x >> 3)] += weight;
    }
  }
  const share = moved.length / (ACROSS * DOWN);
  if (share < LEAST || share > MOST) return null;
  // The busiest cell in the scene the view shows now, and the busiest one anywhere else.
  const best = { near: -1, away: -1 }, score = { near: 0, away: 0 };
  cells.forEach((weight, cell) => {
    const yaw = (((cell % cellsAcross) + 0.5) / cellsAcross - 0.5) * WHOLE;
    const side = Math.abs(shortTurn(looking.yaw, yaw)) < IN_VIEW ? 'near' : 'away';
    if (weight > score[side]) { score[side] = weight; best[side] = cell; }
  });
  // The middle of the movement in and around a cell (the picture joins up left to right).
  const middle = (cell: number): Moving | null => {
    if (cell < 0) return null;
    const bx = (cell % cellsAcross) * 8 + 4;
    const by = Math.floor(cell / cellsAcross) * 8 + 4;
    let sin = 0, cos = 0, down = 0, total = 0;
    for (const { x, y, weight } of moved) {
      const apart = Math.abs(x - bx);
      if (Math.min(apart, ACROSS - apart) > 12 || Math.abs(y - by) > 12) continue;
      sin += Math.sin(yawOf(x)) * weight;
      cos += Math.cos(yawOf(x)) * weight;
      down += y * weight;
      total += weight;
    }
    return total ? { yaw: Math.atan2(sin, cos), pitch: Math.min(1, Math.max(-1, pitchOf(down / total))), weight: total } : null;
  };
  // (Only people count here: a television or a fan in view does not keep the view.)
  let here = 0;
  for (const { x, y, weight } of moved) {
    const yaw = yawOf(x), pitch = pitchOf(y);
    if (Math.abs(shortTurn(looking.yaw, yaw)) < IN_VIEW && Math.abs(pitch - looking.pitch) < IN_VIEW
      && people.some((one) => Math.abs(shortTurn(one.yaw, yaw)) < one.wide + 0.1 && Math.abs(pitch - one.pitch) < one.tall + 0.1)) here += weight;
  }
  const near = middle(best.near), away = middle(best.away);
  return near || away ? { near, away, here } : null;
}
const IN_VIEW = 0.8; // radians to each side of the middle: the scene the view shows
const yawOf = (x: number) => ((x + 0.5) / ACROSS - 0.5) * WHOLE;
const pitchOf = (y: number) => (0.5 - (y + 0.5) / DOWN) * Math.PI;

const SAME_SCENE = 0.6;   // radians: a turn bigger than this is a change of scene
const HOLD = 5;           // seconds a scene is shown at least, before the view leaves it
const PACE = 0.6;         // radians a second: the pan's steady pace (about 35 degrees a second)
const PICKUP = 0.8;       // radians a second, each second: how gently the pan starts
const LASTING = 2.5;      // seconds that movement somewhere new must keep going to draw the view
const LASTING_TIMES = 5;  // and in how many looks it must be seen in that time
const GAP = 1.3;          // seconds of pause after which the movement counts as over
const STILL_BUSY = 0.35;  // the scene shown is still busy while it moves this much of what the new place does
const QUIET = 2;          // seconds it must have been quiet before the view leaves it

const farBetween = (from: Aim, to: Aim) => Math.hypot(shortTurn(from.yaw, to.yaw), to.pitch - from.pitch);

/** Decides where the view goes, and pans it there. Times are in seconds. */
export class Follower {
  private aim: Aim | null = null;
  private speed = 0;
  /** On the way to a new scene: that pan is finished before anything else is thought about. */
  private switching = false;
  private arrivedAt = -Infinity;
  private busyAt = -Infinity;
  private seen: (Aim & { since: number; last: number; times: number }) | null = null;

  /** Someone else turns the view, or a finger does: whatever was planned is off. */
  letGo() { this.aim = this.seen = null; this.speed = 0; this.switching = false; }

  /** What the last two small pictures showed. */
  hear(found: ReturnType<typeof whereItMoves>, looking: Aim, time: number) {
    if (!found) return;
    const { near, away, here } = found;
    if (here > 0 && (!away || here >= away.weight * STILL_BUSY)) this.busyAt = time;
    if (this.switching) return;
    if (away && farBetween(looking, away) > SAME_SCENE) {
      // Someone walking past a doorway does not count; someone who comes in and stays does.
      const { seen } = this;
      if (seen && time - seen.last < GAP && farBetween(seen, away) < SAME_SCENE) Object.assign(seen, { yaw: away.yaw, pitch: away.pitch, last: time, times: seen.times + 1 });
      else this.seen = { yaw: away.yaw, pitch: away.pitch, since: time, last: time, times: 1 };
      if (time - this.seen!.since >= LASTING && this.seen!.times >= LASTING_TIMES && time - this.arrivedAt >= HOLD && time - this.busyAt >= QUIET) {
        this.switching = true;
        this.seen = null;
        this.aim = away;
        return;
      }
    }
    // Smaller turns just keep up with whatever is moving in the scene being shown.
    if (near && farBetween(looking, near) > NEAR) this.aim = near;
  }

  /** The next bit of the pan, or null while there is none: it starts gently, keeps a steady pace and slows into its place. */
  step(from: Aim, passed: number, time: number): Aim | null {
    if (!this.aim) { this.speed = 0; return null; }
    const turn = shortTurn(from.yaw, this.aim.yaw), rise = this.aim.pitch - from.pitch;
    const far = Math.hypot(turn, rise);
    if (far < 0.004) {
      if (this.switching) this.arrivedAt = time;
      this.aim = null;
      this.switching = false;
      this.speed = 0;
      return null;
    }
    const seconds = Math.min(0.1, passed);
    this.speed = Math.min(this.speed + PICKUP * seconds, PACE, Math.max(0.03, far * 1.6));
    const share = Math.min(far, this.speed * seconds) / far;
    return { yaw: from.yaw + turn * share, pitch: from.pitch + rise * share };
  }
}

/** The phone with the 360 camera sends an all-black picture while its video is switched off. */
export const isBlack = (small: Uint8Array) => small.length > 0 && small.every((square) => square <= 17);
