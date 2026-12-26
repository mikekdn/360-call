import { log } from '../core/log';
import type { webrtc } from './webrtc';

type Flow = { size: string; codec: string; frames: number; bytes: number; sound: number; lost: number; at: number };
type Said = Record<string, any>;

const EVERY = 5000;

/**
 * Says in the log what really comes over a link: size, frames a second, speed, losses, and whether
 * sound comes. Only when that has changed enough to matter, so that a good call takes few lines.
 */
export class Meter {
  private before: Flow | null = null;
  private said = { what: '', frames: -1, speed: 0, losing: false };
  private next = Date.now() + 2000;
  private way = '';

  constructor(private readonly label: string, private readonly pc: InstanceType<typeof webrtc.RTCPeerConnection>) {}

  async read() {
    if (Date.now() < this.next) return;
    this.next = Date.now() + EVERY;
    try {
      const all: Map<string, Said> = await this.pc.getStats();
      const now: Flow = { size: '', codec: '', frames: 0, bytes: 0, sound: 0, lost: 0, at: Date.now() };
      all.forEach((one) => {
        if (one.type === 'candidate-pair' && one.nominated && one.state === 'succeeded') {
          const [here, there] = [all.get(one.localCandidateId), all.get(one.remoteCandidateId)];
          const way = `${here?.candidateType} to ${there?.candidateType} over ${here?.protocol}`; // (never the addresses)
          if (here && there && way !== this.way) { this.way = way; log.note('link', `${this.label}: goes ${way}`); }
        }
        if (one.type !== 'inbound-rtp' && one.type !== 'outbound-rtp') return;
        const bytes = one.bytesReceived ?? one.bytesSent ?? 0;
        now.lost += one.packetsLost ?? 0;
        if ((one.kind ?? one.mediaType) === 'audio') { now.sound += bytes; return; }
        now.bytes += bytes;
        now.frames += one.framesDecoded ?? one.framesEncoded ?? 0;
        if (one.frameWidth) now.size = `${one.frameWidth}x${one.frameHeight}`;
        now.codec = String(all.get(one.codecId)?.mimeType ?? '').replace('video/', '');
      });
      const { before, said } = this;
      this.before = now;
      if (!before) return;
      const time = (now.at - before.at) / 1000;
      const frames = (now.frames - before.frames) / time;
      const speed = (now.bytes - before.bytes) * 8 / time / 1e6;
      const losing = now.lost - before.lost > 20;
      const what = `${now.size ? `${now.size} ${now.codec}` : 'no picture'}, ${now.sound - before.sound > 500 ? 'sound' : 'no sound'}`;
      if (what === said.what && Math.abs(frames - said.frames) < Math.max(5, said.frames * 0.3) && speed < said.speed * 2 + 0.5 && speed > said.speed / 2 - 0.5 && losing === said.losing) return;
      this.said = { what, frames, speed, losing };
      log.note('link', `${this.label}: ${what}, ${frames.toFixed(0)} frames/s, ${speed.toFixed(1)} Mbit/s${losing ? `, ${now.lost - before.lost} packets lost` : ''}`);
    } catch { /* closed meanwhile */ }
  }
}
