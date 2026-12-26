import type { LooksState } from './models';

/** Which way a screen looks into the 360 picture. Yaw: positive looks right. Pitch: positive looks up. */
export type Aim = { yaw: number; pitch: number };

const WIDEST = 120;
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
  pinch(spread: number) { if (spread > 0) this.fov = clamp(this.fov / spread, 30, WIDEST); }

  private drawnAt = 0;
  /** How far the pan under way has come, and how far the view has drawn back for it (0 to 1). */
  private travelled = 0;
  private back = 0;
  /** What is drawn, which can reach a little further than this screen's own zoom while it follows a long pan. */
  get drawnTanV() { return Math.tan((Math.min(WIDEST, this.fov * (1 + PAN.wider * this.back)) * Math.PI) / 360); }

  /**
   * Before each drawing: glides to where someone else has turned the view, the short way round, or
   * (null) stays. The direction arrives in steps, a fraction of a second apart. Each is spread
   * evenly over the time until the next is due, so a pan is one steady movement and not a run of
   * lunges. A long pan is watched from a little further back. (The same as in viewer/index.html.)
   */
  follow(to: Heard | null, now: number) {
    const frame = clamp(now - (this.drawnAt || now), 0.001, 0.1);
    this.drawnAt = now;
    if (!to || now - to.changedAt > PAN.over) this.travelled = 0;
    const wanted = to ? clamp((this.travelled - PAN.from) / PAN.fully, 0, 1) : 0;
    this.back += (wanted - this.back) * (1 - Math.exp(-frame / PAN.ease));
    if (!to) return;
    const whole = 2 * Math.PI;
    const turn = ((((to.yaw - this.yaw + Math.PI) % whole) + whole) % whole) - Math.PI;
    const rise = to.pitch - this.pitch;
    const left = to.arriveAt - now;
    const part = left <= frame ? 1 : frame / left;
    this.yaw += turn * part;
    this.pitch += rise * part;
    this.travelled += Math.hypot(turn, rise) * part;
  }
}

/** The room's direction, when it last changed, and when a screen that follows it is to have got there. */
export type Heard = Aim & { changedAt: number; arriveAt: number };
/** In radians and seconds: a pan is watched from further back once it has come [from] far, wholly after [fully] more; it is over after [over] without a new direction. */
const PAN = { from: 0.2, fully: 0.3, wider: 0.4, ease: 0.35, over: 0.6 };
const GLIDE = { least: 0.12, most: 0.5 };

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
  aim: Heard | null = null;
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
    if (this.aim?.yaw !== state.yaw || this.aim.pitch !== state.pitch) {
      // The next step is likely to take about as long to come as this one did.
      const gap = clamp((now - (this.aim?.changedAt ?? -Infinity)) * 1.15, GLIDE.least, GLIDE.most);
      this.aim = { yaw: state.yaw, pitch: state.pitch, changedAt: now, arriveAt: now + gap };
    }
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
