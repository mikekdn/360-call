export type Size = { width: number; height: number };
export type Sent = Size & { bits: number };

const at = (width: number, megabits: number): Sent => ({ width, height: width / 2, bits: megabits * 1_000_000 });
/** The sizes the whole 360 picture goes out at, and what each needs. (The Android app's own.) */
const SIZES = [at(1440, 4), at(1920, 6), at(2560, 8), at(3840, 12)];
/** While a sharp picture goes out too, this is enough for turning the view and for seeing movement. */
export const PREVIEW = at(960, 0.7);

/**
 * Steps down as soon as the connection cannot keep up, and back up once it has clearly recovered.
 * The size the camera gives is the largest it goes.
 */
export class FitSize {
  static readonly EVERY_MS = 2000;
  private readonly sizes: Sent[];
  private step: number;
  private good = 0;

  constructor(full: Size) {
    const fits = SIZES.filter((one) => one.width <= full.width);
    this.sizes = fits.length ? fits : [{ ...full, bits: SIZES[0].bits }];
    this.step = this.sizes.length - 1;
  }

  /** [room]: what the connection can carry now, in bits a second; null while that is not known. */
  look(room: number | null): Sent {
    const next = this.sizes[this.step + 1];
    if (room !== null && this.step > 0 && room < this.sizes[this.step].bits * 0.6) { this.step--; this.good = 0; }
    else if (room !== null && next && room > next.bits * 0.85) { if (++this.good >= 3) { this.step++; this.good = 0; } }
    else if (room !== null) this.good = 0;
    return this.sizes[this.step];
  }
}

/**
 * Whether a picture fills the screen, with its edges cut off, or shows whole, with black bands. It
 * fills while seven tenths of it or more stay in sight: a phone's picture on another phone held the
 * same way. [shape] and [screen] are width by height; a shape not known yet is taken for a phone's.
 */
export function fills(shape: number | null, screen: number): boolean {
  if (shape === null) return screen < 1;
  return Math.min(shape / screen, screen / shape) >= 0.7;
}
