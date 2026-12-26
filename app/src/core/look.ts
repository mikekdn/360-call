import type { LooksState } from './models';

/** Which way a screen looks into the 360 picture. Yaw: positive looks right. Pitch: positive looks up. */
export type Aim = { yaw: number; pitch: number };

const STEEPEST = Math.PI / 2 - 0.01;
const clamp = (value: number, low: number, high: number) => Math.min(high, Math.max(low, value));
export const clampPitch = (pitch: number) => clamp(pitch, -STEEPEST, STEEPEST);

/** Direction and zoom of this screen's view, and how fingers change them. */
export class LookAround {
  yaw = 0;
  pitch = 0;
  /** Degrees from the top of the screen to the bottom. */
  fov = 90;

  get tanV() { return Math.tan((this.fov * Math.PI) / 360); }
  tanH(width: number, height: number) { return (this.tanV * width) / Math.max(1, height); }

  /** A drag moves the picture with the finger, so the view turns the opposite way. */
  drag(x: number, y: number, height: number) {
    const radiansPerPoint = (this.fov * Math.PI) / 180 / Math.max(1, height);
    this.yaw -= x * radiansPerPoint;
    this.pitch = clampPitch(this.pitch + y * radiansPerPoint);
  }

  /** [spread] is how much further apart the fingers are than a moment ago (above 1 zooms in). */
  pinch(spread: number) { if (spread > 0) this.fov = clamp(this.fov / spread, 30, 120); }

  /** Glides towards where someone else has turned the view, the short way round. */
  glide(to: Aim) {
    const whole = 2 * Math.PI;
    const turn = ((((to.yaw - this.yaw + Math.PI) % whole) + whole) % whole) - Math.PI;
    this.yaw += Math.abs(turn) < 0.0005 ? turn : turn * 0.2;
    this.pitch += (to.pitch - this.pitch) * 0.2;
  }
}

/**
 * Looking around by moving the phone. The phone-specific part (modules/pano-view) reports where the
 * phone's back points: two directions along the ground, and up. Everything after that is shared.
 */
export class MotionAim {
  private x = 0;
  private y = 1;
  private z = 0;
  private ahead = 0;
  heard = false;

  private get aim(): Aim { return { yaw: Math.atan2(this.x, this.y), pitch: Math.asin(clamp(this.z, -1, 1)) }; }

  /** Takes a reading. The first one changes [view] so that what is on screen stays put. */
  hear(back: { x: number; y: number; z: number }, view: LookAround) {
    if (!this.heard) {
      Object.assign(this, { x: back.x, y: back.y, z: back.z, heard: true });
      this.ahead = this.aim.yaw;
      view.pitch = clampPitch(view.pitch - this.aim.pitch);
      return;
    }
    this.x += (back.x - this.x) * 0.35;
    this.y += (back.y - this.y) * 0.35;
    this.z += (back.z - this.z) * 0.35;
  }

  looking(view: LookAround): Aim {
    if (!this.heard) return { yaw: view.yaw, pitch: view.pitch };
    return { yaw: view.yaw + this.aim.yaw - this.ahead, pitch: clampPitch(view.pitch + this.aim.pitch) };
  }
}

/** What to tell the server beyond "still watching". */
export type LookPost = Partial<Aim> & { claim?: true; release?: true; /** Only from the phone with the 360 camera: nobody else can turn the view. */ lock?: boolean };

/**
 * The room's shared view as this device knows it. Everyone looks the same way, and one person at a
 * time turns the view: whoever switched motion on last, or, while nobody has, whoever swiped first.
 * The server keeps the direction and who has the controls; this decides what to tell it, and when.
 * Times are in seconds.
 */
export class SharedLook {
  version = 0;
  holder: LooksState['holder'] = null;
  /** The room's direction, as last heard; null until the server has said. */
  aim: Aim | null = null;
  /** A swipe here has yet to be sent. */
  turnedByMe = false;

  private sent = '';
  private postedAt = -Infinity;
  private posting = false;
  private waiting: LookPost | null = null;
  private mineUntil = -Infinity;
  private claimingUntil = -Infinity;

  constructor(readonly viewer: string) {}

  get someoneElseSteers() { return !!this.holder && this.holder.id !== this.viewer; }
  /** True from this device's own turn until the server has had time to say so itself. */
  iSteer(now: number) { return !this.someoneElseSteers && (!!this.holder || now < this.mineUntil); }
  /** Whether this screen should glide after the room's direction rather than keep its own. */
  follows(now: number, touching: boolean) {
    return !!this.aim && !this.iSteer(now) && !this.turnedByMe && !(touching && !this.someoneElseSteers);
  }

  hear(state: LooksState, now: number, motion: boolean): { stopMotion?: true; say?: string } {
    const was = this.holder;
    this.version = state.version;
    this.holder = state.holder ?? null;
    this.aim = { yaw: state.yaw, pitch: state.pitch };
    if (!this.someoneElseSteers || !this.holder) return {};
    const { name, locked = false, id } = this.holder;
    if (motion && (locked || now > this.claimingUntil)) {
      return { stopMotion: true, say: locked ? `${name} has locked the view.` : `${name} is turning the view now.` };
    }
    if (was?.id !== id || (was?.locked ?? false) !== locked) {
      return { say: locked ? `${name} has locked the view.` : `${name} is turning the view.` };
    }
    return {};
  }

  /** Switching motion on takes the controls, also from whoever has them now. */
  willClaim(now: number) { this.claimingUntil = now + 4; }

  /** Asked ten times a second: what to send now, if anything. [looking] is where the screen looks. */
  tick(now: number, looking: Aim, motion: boolean): LookPost | null {
    if (this.posting) return null;
    const place = `${looking.yaw.toFixed(3)} ${looking.pitch.toFixed(3)}`;
    if (motion && !this.someoneElseSteers) {
      // With motion on this phone holds the controls, and takes them back if the server forgot.
      if (!this.iSteer(now)) return this.begin({ ...looking, claim: true }, now);
      if (place !== this.sent) { this.sent = place; return this.begin({ ...looking }, now); }
    } else if (this.turnedByMe && !this.someoneElseSteers) {
      this.turnedByMe = false;
      this.sent = place;
      return this.begin({ ...looking }, now);
    }
    this.turnedByMe = false;
    return now - this.postedAt > 1 ? this.begin({}, now) : null;
  }

  /** Marks a post as on its way. Taking or giving back the controls waits for one already in flight. */
  begin(post: LookPost, now: number): LookPost | null {
    if (this.posting) {
      if (post.claim || post.release || post.lock !== undefined) this.waiting = post;
      return null;
    }
    this.posting = true;
    this.postedAt = now;
    if (post.claim) this.claimingUntil = Math.max(this.claimingUntil, now + 2);
    if (post.yaw !== undefined) this.mineUntil = now + 1.5;
    return post;
  }

  /** The post has been answered, or has failed. Gives the next one if one was waiting. */
  finished(now: number): LookPost | null {
    this.posting = false;
    const next = this.waiting;
    this.waiting = null;
    return next && this.begin(next, now);
  }
}
