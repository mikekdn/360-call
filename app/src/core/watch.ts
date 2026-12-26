/** Packets since the last look. */
export type Count = { lost: number; got: number };
export const none: Count = { lost: 0, got: 0 };
export const add = (a: Count, b: Count): Count => ({ lost: a.lost + b.lost, got: a.got + b.got });
/** What has come since [before]. (A count can go down when a link is made again.) */
export const since = (now: Count, before: Count): Count => ({ lost: Math.max(0, now.lost - before.lost), got: Math.max(0, now.got - before.got) });
/** The part that was lost, or null with too little to judge by. */
const share = ({ lost, got }: Count) => (lost + got >= 20 ? lost / (lost + got) : null);

/**
 * Decides when a connection is too poor for pictures. While a tenth or more of what arrives is lost,
 * only sound is asked for. Pictures are tried again once the sound has been clean and a wait has
 * passed; the wait doubles, up to a few minutes, each time they have to be given up again soon after.
 * (The same figures as the web page and the Android app.) Times are in seconds.
 */
export class ArrivalWatch {
  static readonly EVERY = 2;
  soundOnly = false;
  private poor = 0;
  private fine = 0;
  private from = 0;
  private backAt: number | null = null;
  private wait = 20;

  /** Takes one look. True if soundOnly changed. */
  look(sound: Count, picture: Count, anyone: boolean, now: number): boolean {
    if (!this.soundOnly) {
      // (Only worth doing while pictures are arriving at all.)
      this.poor = (share(add(sound, picture)) ?? 0) >= 0.1 && picture.lost + picture.got > 0 ? this.poor + 1 : 0;
      if (this.poor < 3) return false;
      // Given up again soon after pictures came back: wait longer before the next try.
      this.wait = this.backAt !== null && now - this.backAt < 60 ? Math.min(this.wait * 2, 160) : 20;
      this.from = now;
      this.soundOnly = true;
    } else {
      const lost = share(sound);
      if (lost !== null) this.fine = lost <= 0.03 ? this.fine + 1 : 0;
      // (With nobody left to hear there is nothing to judge by, so pictures are asked for again.)
      if ((this.fine < 3 && anyone) || now - this.from < this.wait) return false;
      this.backAt = now;
      this.soundOnly = false;
    }
    this.poor = this.fine = 0;
    return true;
  }
  /** The person asked for pictures now, whatever the connection was like. */
  tryPictures() { Object.assign(this, { soundOnly: false, poor: 0, fine: 0, backAt: null, wait: 20 }); }
}

export type Quality = 'good' | 'weak' | 'poor';
export const judge = ({ lost, got }: Count): Quality => {
  const part = lost + got > 0 ? lost / (lost + got) : 1; // nothing arriving at all is poor
  return part > 0.12 ? 'poor' : part > 0.03 ? 'weak' : 'good';
};

/** Decides when to tell someone that the other side got loud or that something moved there: at most once a minute. */
export class AlertWatch {
  private loud = 0;
  private before: Uint8Array | null = null;
  private told = -Infinity;
  /** Takes one look, twice a second for the sound and about once a second for the picture. Gives what to say, if anything. */
  look(level: number | null, picture: Uint8Array | null, now: number): string {
    let seen = '';
    // Loud on two looks running, so that a single click or bump does not count.
    this.loud = (level ?? 0) > 0.12 ? this.loud + 1 : 0;
    if (this.loud >= 2) { this.loud = 0; seen = 'Sound heard'; }
    if (picture) {
      const { before } = this;
      const moved = before?.length === picture.length ? picture.filter((light, at) => Math.abs(light - before[at]) > 255 * 28 / 219).length : 0;
      if (moved > picture.length * 0.02) seen ||= 'Movement seen';
      this.before = picture;
    }
    if (!seen || now - this.told < 60) return '';
    this.told = now;
    return seen;
  }
}
