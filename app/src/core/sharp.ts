/** What the sharp picture has to show: a direction, and how far the widest screen sees from it. */
export type SharpLook = { yaw: number; pitch: number; tanH: number; tanV: number };

/**
 * How the sharp picture is cut out of the whole one. The numbers are in the order that both phones'
 * drawing takes them (SharpCut in modules/pano-view).
 */
export type SharpPlan = [width: number, height: number, strip: number, yaw: number, pitch: number, tanX: number, tanY: number, first: number, second: number];

const clamp = (value: number, low: number, high: number) => Math.min(high, Math.max(low, value));
const FIRST_DEGREE = 20;
/** The picture reaches this much past the edge of the screens, so that a turn does not meet the small one at once. */
const MARGIN = 1.2;
const isOdd = (value: number) => { let odd = false; for (let left = value; left; left >>>= 1) if (left & 1) odd = !odd; return odd; };

/**
 * A strip along the top says where the picture was taken from, in 32 light and dark blocks: 12 of
 * direction, 11 up-down, 7 of width, and two check blocks. Everything is rounded to what the strip
 * can carry and drawn rounded, so that a viewer puts the picture exactly where it was taken.
 */
export function planSharp({ yaw, pitch, tanH, tanV }: SharpLook): SharpPlan {
  // Shaped like the screens watching: wide, tall, or square when there are both kinds.
  const shape = tanH / Math.max(0.01, tanV);
  const [width, height] = shape > 1.3 ? [1280, 720] : shape < 0.77 ? [720, 1280] : [1040, 1040];
  const strip = height / 40, seen = height - strip;
  const wanted = MARGIN * Math.max(tanH, (tanV * width) / seen);
  const degrees = clamp(Math.ceil((2 * Math.atan(wanted) * 180) / Math.PI) - FIRST_DEGREE, 0, 127);
  const tanX = Math.tan(((degrees + FIRST_DEGREE) * Math.PI) / 360);
  const turn = (yaw + Math.PI) / (2 * Math.PI);
  const yawSteps = Math.round((turn - Math.floor(turn)) * 4096) % 4096;
  const pitchSteps = clamp(Math.round(((pitch + Math.PI / 2) / Math.PI) * 2047), 0, 2047);
  const checks = (isOdd(yawSteps) ? 0 : 2) + (isOdd((pitchSteps << 7) | degrees) ? 0 : 1);
  return [width, height, strip, (yawSteps / 4096) * 2 * Math.PI - Math.PI, (pitchSteps / 2047) * Math.PI - Math.PI / 2, tanX, (tanX * seen) / width,
    (yawSteps << 4) | (pitchSteps >> 7), ((pitchSteps & 127) << 9) | (degrees << 2) | checks];
}
