import type { MediaStreamTrack } from 'react-native-webrtc';

import { streams } from '../core/address';
import type { RoomClient } from '../core/client';
import { log } from '../core/log';
import type { Aim } from '../core/look';
import type { LooksState } from '../core/models';
import type { SharpLook } from '../core/sharp';
import { FitSize, PREVIEW, type Size } from '../core/fit';
import type { Link, LinkState } from './link';
import { sendTo } from './link';
import { webrtc } from './webrtc';

/**
 * A 360 camera linked with this phone: by cable on Android, over the camera's Wi-Fi on an iPhone.
 * The part that speaks to the camera needs its maker's own software and is added when the app is
 * built (Android: modules/x6-camera) or signed (iPhone: Camera360Part.framework, see
 * modules/pano-view/ios/Camera360.swift); without it there is no such camera here.
 */
export type Camera360 = {
  /** How the camera is linked, in words for someone about to do it. */
  how: string;
  /** The whole picture laid flat, twice as wide as it is tall. [over] is told if the camera goes away. */
  start(size: Size, step: (words: string) => void, over: (why: string) => void): Promise<MediaStreamTrack>;
  stop(): void;
};
/** Cuts the sharp picture out of the whole one (modules/pano-view). */
export type SharpCut = { start(of: MediaStreamTrack): Promise<MediaStreamTrack>; look(at: SharpLook | null): void; stop(): void };

/** For the test phones, which have no 360 camera: the phone's own, taken for a whole 360 picture. */
let ownCamera: MediaStreamTrack | undefined;
export const standIn: Camera360 = {
  how: "This test phone's own camera stands in for a 360 camera.",
  async start() { [ownCamera] = (await webrtc.mediaDevices.getUserMedia({ video: { facingMode: 'user', width: 1280, height: 720, frameRate: 15 } })).getTracks(); return ownCamera; },
  stop() { ownCamera?.stop(); ownCamera?.release(); ownCamera = undefined; },
};

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const SHARP_BITS = 3_000_000;
const AIM_HOLDS_MS = 1500;

/**
 * This phone has the 360 camera. It sends the whole picture, with the microphone, to "<room>", and
 * a sharp picture of the part being looked at to "<room>-v1" while anyone watches. Meanwhile the
 * whole one is sent small, since it only has to be good enough for turning the view.
 */
export class Sender360 {
  private readonly over = new AbortController();
  private look: SharpLook | null = null;
  private sharpOut = false;
  private aimedAt = 0;
  private link: Link | null = null;

  constructor(private readonly client: RoomClient, private readonly around: MediaStreamTrack, private readonly voice: MediaStreamTrack | undefined,
    private readonly cut: SharpCut | undefined, private readonly tell: (state: LinkState) => void) {
    void this.keepSending();
    if (cut) void this.keepSendingSharp(cut);
  }

  /** The room's view, each time it changes. (For a moment after this phone turned it, the server's word on where is an older one.) */
  hear(state: LooksState) {
    const { yaw, pitch } = this.look && Date.now() - this.aimedAt < AIM_HOLDS_MS ? this.look : state;
    this.look = state.viewers ? { yaw, pitch, tanH: state.tanH ?? 1, tanV: state.tanV ?? 1 } : null;
    this.cut?.look(this.look);
  }

  /** This phone turns the view itself: the sharp part goes there at once, not when the server says so. */
  aim({ yaw, pitch }: Aim) {
    this.aimedAt = Date.now();
    if (!this.look) return;
    this.look = { ...this.look, yaw, pitch };
    this.cut?.look(this.look);
  }

  async stop() {
    this.over.abort();
    const { link } = this;
    this.link = null;
    await link?.close(this.client);
  }

  private async keepSending() {
    while (!this.over.signal.aborted) {
      this.tell('connecting');
      const link = await sendTo(this.client, streams.camera(this.client.room), [...(this.voice ? [this.voice] : []), this.around], this.over.signal).catch(() => null);
      if (this.over.signal.aborted) return void link?.close(this.client);
      if (link) {
        this.link = link;
        this.tell(link.state);
        link.onState = this.tell;
        void this.keepFitting(link);
        await link.untilOver(this.over.signal);
        if (this.over.signal.aborted) return;
        this.link = null;
        void link.close(this.client);
      }
      this.tell('interrupted');
      await wait(2000);
    }
  }

  /** The whole picture goes out at a size the connection carries, or small under the sharp one. */
  private async keepFitting(link: Link) {
    const full = { width: this.around.getSettings().width ?? 1920, height: this.around.getSettings().height ?? 960 };
    const fit = new FitSize(full);
    let set = '';
    while (link === this.link) {
      const size = this.sharpOut ? PREVIEW : fit.look(await link.room());
      if (`${size.width} ${size.bits}` !== set && await link.limit(size.bits, full.width / size.width, true)) {
        set = `${size.width} ${size.bits}`;
        log.note('link', `360 out: sent ${size.width} wide${this.sharpOut ? ', under the sharp one' : ''}`);
      }
      await wait(FitSize.EVERY_MS);
    }
  }

  private async keepSendingSharp(cut: SharpCut) {
    while (!this.over.signal.aborted) {
      if (!this.look) { await wait(500); continue; }
      let link: Link | null = null;
      try {
        const track = await cut.start(this.around);
        cut.look(this.look);
        link = await sendTo(this.client, streams.sharp(this.client.room), [track], this.over.signal);
        await link.limit(SHARP_BITS, 1, false);
        this.sharpOut = true;
        // Until the link fails, or nobody has been watching for a little while.
        const idle = new AbortController();
        const stop = () => idle.abort();
        this.over.signal.addEventListener('abort', stop);
        void (async () => { for (let quiet = 0; quiet < 10 && !idle.signal.aborted; await wait(500)) quiet = this.look ? 0 : quiet + 1; stop(); })();
        await link.untilOver(idle.signal);
        stop();
        this.over.signal.removeEventListener('abort', stop);
      } catch (problem) { log.note('link', `sharp out: ${(problem as Error)?.message}`); }
      this.sharpOut = false;
      cut.stop();
      void link?.close(this.client);
      await wait(2000);
    }
  }
}
