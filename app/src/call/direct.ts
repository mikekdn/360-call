import type { MediaStreamTrack } from 'react-native-webrtc';

import { CallError, type RoomClient } from '../core/client';
import { log } from '../core/log';
import { Store } from '../core/store';
import { refer, type Phone, type TrackRef } from './call';
import { limit, preferH264 } from './link';
import { webrtc } from './webrtc';

type Stream = InstanceType<typeof webrtc.MediaStream>;
type Line = { id: number; name: string; text: string; mine: boolean };
export type DirectState = {
  /** What is going on, in words; '' while the call is simply there. */
  words: string;
  /** The six digits that the other phone types. */
  code: string | null;
  /** What the QR code to scan says. */
  scan: string | null;
  connected: boolean;
  over: boolean;
  talking: boolean;
  camera: boolean;
  lines: Line[];
  theirs: Stream | null;
  /** They are sending a picture. */
  seen: boolean;
  mine: Stream | null;
  /** The picture is a whole 360 one, to look around in: theirs, or this phone's own from the camera linked with it. */
  around: TrackRef | null;
  sending360: 'off' | 'starting' | 'on';
};

/** What a hosting phone's QR code says: where it can be reached on this Wi-Fi, and a one-off key. */
export type HostCode = { address: string; port: number; key: string };
const PREFIX = 'x6call-direct:';
export const hostCodeText = ({ address, port, key }: HostCode) => `${PREFIX}${address}:${port}:${key}`;
export function readHostCode(text: string): HostCode | null {
  const [, address, port, key] = /^x6call-direct:((?:\d{1,3}\.){3}\d{1,3}):(\d{1,5}):([^:\s]+)$/.exec(text) ?? [];
  if (!key || Number(port) < 1 || Number(port) > 65535 || address.split('.').some((one) => Number(one) > 255)) return null;
  return { address, port: Number(port), key };
}
/** The phone's own side of that (modules/pano-view). */
export type SameWifi = {
  /** Null when this phone is on no Wi-Fi. */
  host(offer: string, answered: (answer: string) => void): Promise<(HostCode & { stop(): void }) | null>;
  open(host: HostCode): Promise<string>;
  answer(answer: string): Promise<void>;
};

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const LASTS_MS = 10 * 60_000;
export const readCode = (typed: string) => { const code = typed.replace(/\s/g, ''); return /^\d{6}$/.test(code) ? code : null; };

/**
 * A call straight between two phones: sound, pictures and chat go from one to the other and through
 * no server. A room's server only passes the introduction, under a six-digit code; on one Wi-Fi the
 * phones do that themselves, by a QR code. The web page's and the other apps' "Phone to Phone" speak
 * the same way.
 */
export class DirectCall extends Store<DirectState> {
  private readonly pc: InstanceType<typeof webrtc.RTCPeerConnection>;
  private closeWifi: (() => void) | null = null;
  private answered = false;
  private channel: any = null;
  private readonly over = new AbortController();
  private tracks: { audio?: MediaStreamTrack; video?: MediaStreamTrack } = {};
  private count = 0;
  private theirPicture: MediaStreamTrack | null = null;

  private constructor(private readonly myName: string, private readonly phone: Phone, anywhere: boolean) {
    super({ words: 'Getting ready…', code: null, scan: null, connected: false, over: false, talking: false, camera: false, lines: [], theirs: null, seen: false, mine: null, around: null, sending360: 'off' });
    // The two phones may be anywhere, so each has to learn its own public address. On one Wi-Fi nothing outside is asked.
    this.pc = new webrtc.RTCPeerConnection({ iceServers: anywhere ? [{ urls: 'stun:stun.l.google.com:19302' }] : [] });
    phone.startSound();
    phone.keepCall?.('Phone to Phone');
    this.pc.addEventListener('iceconnectionstatechange', () => {
      const now = this.pc.iceConnectionState;
      log.note('link', `phone to phone: ${now}`);
      if (this.over.signal.aborted) return;
      if (now === 'connected' || now === 'completed') { this.doneWithWifi(); this.set({ connected: true, words: '', code: null }); }
      else if (now === 'disconnected') this.set({ words: 'Connection interrupted. Waiting for it to come back…' });
      else if (now === 'failed' || now === 'closed') this.set({ over: true, words: this.state.connected ? 'The call has ended.' : 'The two phones could not reach each other. Some networks do not allow it: use a room instead.' });
    });
    this.pc.addEventListener('track', ({ track }) => {
      if (!track) return;
      this.set({ theirs: new webrtc.MediaStream([...(this.state.theirs?.getTracks() ?? []), track]) });
      if (track.kind !== 'video') return;
      this.theirPicture = track;
      this.set({ seen: !track.muted });
      track.addEventListener('unmute', () => this.set({ seen: true }));
      track.addEventListener('mute', () => this.set({ seen: false }));
    });
    this.pc.addEventListener('datachannel', ({ channel }) => { if (channel) this.use(channel); });
  }

  /** Waits for whoever types the code in the same room, or scans the QR code on the same Wi-Fi. */
  static host(client: RoomClient | null, myName: string, phone: Phone, wifi?: SameWifi) { return DirectCall.run(myName, phone, true, (call) => call.host(client, wifi)); }
  /** Joins the phone that made the code, which one of these rooms' servers holds. */
  static join(code: string, clients: RoomClient[], myName: string, phone: Phone) { return DirectCall.run(myName, phone, true, (call) => call.join(code, clients)); }
  /** Joins the phone on this Wi-Fi whose QR code was scanned. */
  static scanned(host: HostCode, myName: string, phone: Phone, wifi: SameWifi) { return DirectCall.run(myName, phone, false, (call) => call.joinWifi(host, wifi)); }
  private static run(myName: string, phone: Phone, anywhere: boolean, work: (call: DirectCall) => Promise<void>) {
    const call = new DirectCall(myName || 'Someone', phone, anywhere);
    void work(call).catch((problem) => {
      log.note('link', `phone to phone: ${(problem as { why?: string })?.why ?? (problem as Error)?.message}`);
      if (!call.over.signal.aborted && !call.state.connected) call.set({ words: 'Could not connect.', code: null });
    });
    return call;
  }

  private async gathered() {
    for (const until = Date.now() + 4000; this.pc.iceGatheringState !== 'complete' && Date.now() < until;) await wait(50);
    return this.pc.localDescription!.sdp;
  }

  private doneWithWifi() { this.closeWifi?.(); this.closeWifi = null; this.set({ scan: null }); }

  /** The answer to this phone's offer has come, by either way; only the first one counts. */
  private async take(answer: string) {
    if (this.answered || this.over.signal.aborted) return;
    this.answered = true;
    this.doneWithWifi();
    this.set({ words: 'Connecting…', code: null });
    await this.pc.setRemoteDescription({ type: 'answer', sdp: answer });
  }

  private async host(client: RoomClient | null, wifi?: SameWifi) {
    this.pc.addTransceiver('audio', { direction: 'sendrecv' });
    preferH264(this.pc.addTransceiver('video', { direction: 'sendrecv' }));
    this.use(this.pc.createDataChannel('chat'));
    await this.pc.setLocalDescription(await this.pc.createOffer({}));
    const offer = await this.gathered();
    // Same Wi-Fi, no server: whoever scans the QR code comes here for the offer.
    const place = await wifi?.host(offer, (answer) => void this.take(answer).catch(() => {})).catch(() => null);
    if (place) { if (this.over.signal.aborted) return place.stop(); this.closeWifi = place.stop; this.set({ scan: hostCodeText(place), words: '' }); }
    if (!client) { if (!place) this.set({ words: 'Connect this phone to Wi-Fi first, or join a room to host from anywhere.' }); return; }
    // From anywhere: the offer waits on the server under a code made up here.
    let code = '';
    for (let tries = 0; !code && !this.over.signal.aborted; tries++) {
      const made = String(100_000 + Math.floor(Math.random() * 900_000));
      try { await client.leaveIntro('offer', made, offer); code = made; } catch (problem) {
        if (!(problem instanceof CallError && problem.status === 409) || tries > 2) return this.set({ words: place ? '' : 'The server did not take the call. Check the connection and host again.' }); // (409: that code is taken.)
      }
    }
    this.set({ code, words: 'Waiting for the other phone' });
    // The server holds each question for a while; asked again until the code runs out.
    for (const until = Date.now() + LASTS_MS; !this.over.signal.aborted && !this.answered && Date.now() < until;) {
      try {
        const answer = await client.collectIntro('answer', code, this.over.signal);
        if (!answer) continue;
        return await this.take(answer);
      } catch (problem) {
        if ((problem as CallError).why === 'notFound') break;
        if ((problem as CallError).why !== 'unreachable') throw problem;
        await wait(2000);
      }
    }
    if (!this.over.signal.aborted && !this.answered) this.set({ code: null, words: place ? 'The typed code has run out. The QR code still works on this Wi-Fi.' : 'Nobody joined. Host again for a new code.' });
  }

  private async join(code: string, clients: RoomClient[]) {
    this.set({ words: 'Connecting…' });
    let reached = false;
    for (const client of clients) {
      let offer = '';
      try { offer = await client.collectIntro('offer', code, this.over.signal); reached = true; } catch (problem) { if ((problem as CallError).why !== 'unreachable') reached = true; }
      if (this.over.signal.aborted) return;
      if (!offer) continue;
      const answer = await this.answerTo(offer);
      try { await client.leaveIntro('answer', code, answer); } catch { this.set({ words: 'The host is no longer waiting. Ask them to host again.' }); }
      return;
    }
    this.set({ words: reached ? 'No phone is waiting with that code in the rooms on your list. Codes last 10 minutes and work once.' : 'The server could not be reached.' });
  }

  private async answerTo(offer: string) {
    await this.pc.setRemoteDescription({ type: 'offer', sdp: offer });
    // Able to send from the start, with nothing sent until the buttons switch something on.
    for (const lane of this.pc.getTransceivers()) lane.direction = 'sendrecv';
    await this.pc.setLocalDescription(await this.pc.createAnswer());
    return this.gathered();
  }

  private async joinWifi(host: HostCode, wifi: SameWifi) {
    this.set({ words: 'Connecting…' });
    try { await wifi.answer(await this.answerTo(await wifi.open(host))); } catch (problem) {
      log.note('link', `same Wi-Fi: ${(problem as Error)?.message}`);
      if (!this.over.signal.aborted) this.set({ words: 'The hosting phone could not be reached. Both have to be on the same Wi-Fi.' });
    }
  }

  toggleTalking() { return this.send('audio', !this.state.talking); }
  async toggleCamera() { if (this.state.sending360 !== 'off') await this.stop360(''); return this.send('video', !this.state.camera); }

  // The 360 camera linked with this phone, for a baby cam that needs no server and no internet. The
  // other phone is told, on the chat's channel, that the picture is one to look around in.

  get canSend360() { return this.phone.camera360?.how ?? null; }
  async start360() {
    const { camera360 } = this.phone;
    if (!camera360 || this.state.sending360 !== 'off') return;
    if (this.state.camera) await this.send('video', false);
    this.set({ sending360: 'starting', words: 'Looking for the 360 camera…' });
    try {
      const picture = await camera360.start({ width: 1920, height: 960 }, (words) => this.set({ words }), (why) => void this.stop360(why));
      if (this.over.signal.aborted) return camera360.stop();
      await this.lane('video')?.sender.replaceTrack(picture);
      await limit(this.pc, 6_000_000, 1, true);
      this.set({ sending360: 'on', around: refer(picture), words: this.state.connected ? '' : this.state.words });
      this.tellAround();
    } catch (problem) {
      camera360.stop();
      this.set({ sending360: 'off', words: (problem as Error)?.message || 'The 360 camera could not be used.' });
    }
  }
  async stop360(words = '') {
    if (this.state.sending360 === 'off') return;
    this.set({ sending360: 'off', around: null, words });
    await this.lane('video')?.sender.replaceTrack(null);
    this.phone.camera360?.stop();
    this.tellAround();
  }
  private tellAround() { if (this.channel?.readyState === 'open') this.channel.send(JSON.stringify({ around: this.state.sending360 === 'on' })); }

  private async send(kind: 'audio' | 'video', on: boolean) {
    const name = kind === 'audio' ? 'talking' : 'camera';
    this.set({ [name]: on });
    try {
      if (on) [this.tracks[kind]] = (await webrtc.mediaDevices.getUserMedia(kind === 'audio' ? { audio: true } : { video: { facingMode: 'user', width: 1280, height: 720, frameRate: 30 } })).getTracks();
      else { this.tracks[kind]?.stop(); delete this.tracks[kind]; }
    } catch { return this.set({ [name]: false, words: `The ${kind === 'audio' ? 'microphone' : 'camera'} is not allowed.` }); }
    if (this.over.signal.aborted) return this.tracks[kind]?.stop();
    this.phone.keepCall?.('Phone to Phone'); // (it may just have been allowed)
    if (kind === 'video') this.set({ mine: this.tracks.video ? new webrtc.MediaStream([this.tracks.video]) : null });
    await this.lane(kind)?.sender.replaceTrack(this.tracks[kind] ?? null);
  }
  private lane(kind: 'audio' | 'video') { return this.pc.getTransceivers().find((one) => one.receiver.track?.kind === kind); }

  // Chat, straight to the other phone.

  private use(channel: any) {
    this.channel = channel;
    channel.addEventListener('open', () => { if (this.state.sending360 === 'on') this.tellAround(); });
    channel.addEventListener('message', ({ data }: { data: unknown }) => {
      try {
        const { name, text, around } = JSON.parse(typeof data === 'string' ? data : new TextDecoder().decode(data as ArrayBuffer)) as { name?: string; text?: string; around?: boolean };
        if (typeof around === 'boolean' && this.state.sending360 === 'off') this.set({ around: around && this.theirPicture ? refer(this.theirPicture) : null });
        if (typeof text === 'string' && text) this.add({ name: String(name || 'Them').slice(0, 40), text: text.slice(0, 2000), mine: false });
      } catch { /* not a chat line */ }
    });
  }
  private add(line: Omit<Line, 'id'>) { this.set({ lines: [...this.state.lines.slice(-99), { id: ++this.count, ...line }] }); }

  say(text: string): boolean {
    if (this.channel?.readyState !== 'open') { this.set({ words: 'Chat works once the call is connected.' }); return false; }
    this.channel.send(JSON.stringify({ name: this.myName, text }));
    this.add({ name: '', text, mine: true });
    return true;
  }

  end() {
    if (this.over.signal.aborted) return;
    this.over.abort();
    this.doneWithWifi();
    this.tracks.audio?.stop();
    this.tracks.video?.stop();
    this.phone.camera360?.stop();
    this.pc.close();
    this.phone.stopSound();
    this.phone.keepCall?.(null);
  }
}
