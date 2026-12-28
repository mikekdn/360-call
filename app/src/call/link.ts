import type { MediaStreamTrack } from 'react-native-webrtc';
import { CallError, type RoomClient } from '../core/client';
import { log } from '../core/log';
import { none, type Count } from '../core/watch';
import { Meter } from './meter';
import { webrtc } from './webrtc';

export type LinkState = 'connecting' | 'connected' | 'interrupted' | 'over';
/** Limits the picture going out: bits a second, and how many times smaller it is sent. [whole]: rather fewer pictures than smaller ones. */
export async function limit(pc: InstanceType<typeof webrtc.RTCPeerConnection>, bits: number, smaller: number, whole: boolean) {
  try {
    const sender = pc.getSenders().find((one) => one.track?.kind === 'video');
    if (!sender) return false;
    const now = sender.getParameters();
    now.encodings.forEach((one) => { one.maxBitrate = bits; one.scaleResolutionDownBy = Math.max(1, smaller); });
    if (whole) now.degradationPreference = 'maintain-resolution';
    await sender.setParameters(now);
    return true;
  } catch (problem) { log.note('link', `the picture going out could not be limited: ${(problem as Error)?.message}`); return false; }
}
/** What the log calls a stream: never the room's name. */
const called = (stream: string) => { const end = /-(p|v)(\d)$/.exec(stream); return !end ? '360' : end[1] === 'v' ? 'sharp' : `place ${end[2]}`; };
type Kind = 'audio' | 'video';

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));

/**
 * One WebRTC connection. Its offer and answer cross in a plain web request, all at once, so this
 * side first gathers its network addresses.
 */
class Link {
  state: LinkState = 'connecting';
  onState: (state: LinkState) => void = () => {};
  readonly pc = new webrtc.RTCPeerConnection({});
  session: string | null = null;

  private readonly meter: Meter;

  /** [label] is what the log calls it: "360 in", "place 2 out". */
  constructor(private readonly label: string) {
    this.meter = new Meter(label, this.pc);
    this.pc.addEventListener('iceconnectionstatechange', () => {
      if (this.state !== 'over') log.note('link', `${label}: ${this.pc.iceConnectionState}`);
      const now = this.pc.iceConnectionState;
      const next: LinkState | null = now === 'connected' || now === 'completed' ? 'connected'
        : now === 'disconnected' ? 'interrupted' : now === 'failed' || now === 'closed' ? 'over' : null;
      if (next && next !== this.state && this.state !== 'over') { this.state = next; this.onState(next); }
    });
  }

  async setUp(client: RoomClient, way: 'whep' | 'whip', stream: string, signal: AbortSignal) {
    await this.pc.setLocalDescription(await this.pc.createOffer({}));
    // The server needs only the first addresses, so a slow one is not waited for.
    for (const until = Date.now() + 2000; this.pc.iceGatheringState !== 'complete' && Date.now() < until;) await wait(30);
    if (this.pc.iceGatheringState !== 'complete') log.note('link', `${this.label}: went on with the first addresses`);
    const reply = await client.setUp(way, stream, this.pc.localDescription!.sdp, signal);
    this.session = reply.session;
    await this.pc.setRemoteDescription({ type: 'answer', sdp: reply.answer });
  }

  /** Returns when the link is over, or has been interrupted for longer than a gap that heals by itself. */
  async untilOver(signal: AbortSignal) {
    const started = Date.now();
    let gap = 0;
    while (this.state !== 'over' && !signal.aborted) {
      await wait(250);
      void this.meter.read();
      if (this.state === 'interrupted') { gap ||= Date.now(); if (Date.now() - gap > 5000) { log.note('link', `${this.label}: given up after 5 s without a connection`); return; } } else gap = 0;
      if (this.state === 'connecting' && Date.now() - started > 20000) { log.note('link', `${this.label}: no connection in 20 s`); return; }
    }
  }

  /** What has arrived so far, how loud the sound is now, and the picture's width by its height. Null once closed. */
  async arrivals(): Promise<{ sound: Count; picture: Count; level: number; shape: number | null } | null> {
    try {
      const all: Map<string, Record<string, any>> = await this.pc.getStats();
      const now = { sound: none, picture: none, level: 0, shape: null as number | null };
      all.forEach((one) => {
        if (one.type !== 'inbound-rtp') return;
        const isSound = (one.kind ?? one.mediaType) === 'audio';
        now[isSound ? 'sound' : 'picture'] = { lost: one.packetsLost ?? 0, got: one.packetsReceived ?? 0 };
        if (isSound) now.level = one.audioLevel ?? 0; else if (one.frameWidth && one.frameHeight) now.shape = one.frameWidth / one.frameHeight;
      });
      return now;
    } catch { return null; }
  }

  /** What the connection can carry just now, in bits a second, as WebRTC works it out; null while it does not know. */
  async room(): Promise<number | null> {
    try {
      let most: number | null = null;
      ((await this.pc.getStats()) as Map<string, Record<string, any>>).forEach((one) => {
        if (one.type === 'candidate-pair' && one.availableOutgoingBitrate) most = Math.max(most ?? 0, one.availableOutgoingBitrate);
      });
      return most;
    } catch { return null; }
  }

  limit(bits: number, smaller: number, whole: boolean) { return limit(this.pc, bits, smaller, whole); }

  async close(client: RoomClient) {
    this.onState = () => {};
    this.state = 'over';
    this.pc.close();
    const session = this.session;
    this.session = null;
    if (session) await client.end(session);
  }
}

export type Arrived = { picture?: MediaStreamTrack; sound?: MediaStreamTrack; stream: InstanceType<typeof webrtc.MediaStream> };

/** Keeps trying to receive one stream of the room for as long as it runs. People come and go. */
export class Watcher {
  isLive = false;
  /** The stream has been asked for at least once since this was started. */
  checked = false;
  /** The link that is up, if any. */
  link: Link | null = null;
  private stopper: AbortController | null = null;
  /** Ends the one try that is going on, so that the next begins at once. */
  private again: AbortController | null = null;
  private pictures = true;

  constructor(private readonly client: RoomClient, private readonly stream: string,
    private readonly tell: { arrived(what: Arrived): void; state?(state: LinkState): void; gone(): void },
    private readonly options: { sound?: boolean; retry?: number } = {}) {}

  get running() { return !!this.stopper; }

  start() {
    if (this.stopper) return;
    const stopper = this.stopper = new AbortController();
    void (async () => {
      while (!stopper.signal.aborted) {
        const again = this.again = new AbortController();
        const over = () => again.abort();
        stopper.signal.addEventListener('abort', over);
        await this.once(again.signal);
        stopper.signal.removeEventListener('abort', over);
        if (stopper.signal.aborted) return;
        this.checked = true;
        if (!again.signal.aborted) await wait(this.options.retry ?? 3000);
      }
    })();
  }

  /** Asks for the picture too, or for the sound alone, which a poor connection can still carry. */
  setPictures(on: boolean) {
    if (on === this.pictures) return;
    this.pictures = on;
    if (this.isLive) this.again?.abort();
  }

  stop() {
    this.stopper?.abort();
    this.stopper = null;
    this.isLive = false;
    this.checked = false;
  }

  private async once(signal: AbortSignal) {
    const label = `${called(this.stream)} in`;
    const link = new Link(label);
    try {
      const kinds: Kind[] = this.options.sound === false ? ['video'] : this.pictures ? ['audio', 'video'] : ['audio'];
      for (const kind of kinds) link.pc.addTransceiver(kind, { direction: 'recvonly' });
      const got: Partial<Record<Kind, MediaStreamTrack>> = {};
      link.pc.addEventListener('track', ({ track }) => { if (track) got[track.kind as Kind] = track; });
      await link.setUp(this.client, 'whep', this.stream, signal);
      if (signal.aborted) return;
      this.isLive = this.checked = true;
      this.link = link;
      log.note('link', `${label}: arrived with ${Object.keys(got).join(' and ') || 'nothing'}`);
      link.onState = (state) => this.tell.state?.(state);
      this.tell.arrived({ picture: got.video, sound: got.audio, stream: new webrtc.MediaStream(Object.values(got)) });
      this.tell.state?.(link.state); // (it may have connected before anyone was listening)
      await link.untilOver(signal);
      if (!signal.aborted) { this.isLive = false; this.tell.gone(); }
    } catch (problem) {
      if (!(problem instanceof CallError) && !signal.aborted) log.note('link', `${label}: ${(problem as Error)?.message}`);
      // Nobody is sending it (yet), or the server could not be asked. Tried again in a moment.
    } finally {
      if (this.link === link) this.link = null;
      void link.close(this.client);
    }
  }
}

/** Sends this phone's tracks to one stream. Resolves with the running link, or throws. */
export async function sendTo(client: RoomClient, stream: string, tracks: MediaStreamTrack[], signal: AbortSignal): Promise<Link> {
  const link = new Link(`${called(stream)} out`);
  try {
    for (const track of tracks) {
      const lane = link.pc.addTransceiver(track, { direction: 'sendonly' });
      if (track.kind === 'video') preferH264(lane);
    }
    await link.setUp(client, 'whip', stream, signal);
    return link;
  } catch (problem) {
    log.note('link', `${called(stream)} out: ${(problem as { why?: string })?.why ?? (problem as Error)?.message}`);
    void link.close(client);
    throw problem;
  }
}

/** H.264 is encoded by the phone's own hardware and plays in every browser, Safari included. */
export function preferH264(lane: ReturnType<InstanceType<typeof webrtc.RTCPeerConnection>['addTransceiver']>) {
  const all = webrtc.RTCRtpSender?.getCapabilities('video')?.codecs ?? [];
  const h264 = all.filter((codec) => /h264/i.test(codec.mimeType));
  if (h264.length) lane.setCodecPreferences([...h264, ...all.filter((codec) => !h264.includes(codec))]);
}

export type { Link };
