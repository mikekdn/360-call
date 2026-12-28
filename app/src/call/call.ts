import type { MediaStreamTrack } from 'react-native-webrtc';
import { isTestServer, PLACES, streams } from '../core/address';
import type { RoomClient } from '../core/client';
import { clampPitch, LookAround, MotionAim, SharedLook, type Aim, type LookPost } from '../core/look';
import type { LooksState } from '../core/models';
import { ACROSS, DOWN, EVERY_MS, Follower, HANDS_OFF_MS, isBlack, whereItMoves, type Person as Seen } from '../core/movement';
import { log } from '../core/log';
import { company, namesIn } from '../core/words';
import { add, AlertWatch, ArrivalWatch, judge, none, since, type Count, type Quality } from '../core/watch';
import { sendTo, Watcher, type Link, type LinkState } from './link';
import { Sender360, standIn, type Camera360, type SharpCut } from './sender360';
import { webrtc } from './webrtc';

type Stream = InstanceType<typeof webrtc.MediaStream>;
/** What the 360 view needs to find a track's picture on the phone's own side. */
export type TrackRef = { link: number; id: string };

export type Person = { place: number; name: string; stream: Stream; sound?: MediaStreamTrack; picture?: MediaStreamTrack; seen: boolean; quality: Quality; /** The picture's width by its height, once known. */ shape: number | null };
/** Which picture fills the screen: the 360 camera, a place, or this phone's own. */
export type Big = 'around' | 'me' | number | null;

export type CallState = {
  people: Person[];
  /** The 360 camera's small picture of everything, and the sharp one of the part being looked at. */
  around: TrackRef | null;
  sharp: TrackRef | null;
  /** The sharp picture as an ordinary one, for the small window over other apps. */
  flat: Stream | null;
  link360: LinkState | 'nobody';
  talking: boolean;
  camera: boolean;
  front: boolean;
  motion: boolean;
  /** The view turns by itself to where something moves. */
  following: boolean;
  /** The 360 camera's video is switched off: sound only. */
  black360: boolean;
  /** How many devices are in the call, this one too. */
  live: number;
  /** Who else is in the call, in a few words; '' for no one, null until the server has said. */
  company: string | null;
  /** Everyone else is heard. */
  sound: boolean;
  /** The connection is too poor for pictures. */
  soundOnly: boolean;
  /** What someone tapped to see large; null lets the call choose. */
  chosen: Big;
  /** Nothing is drawn, which saves most of what a call costs. */
  dark: boolean;
  alertOnSound: boolean;
  alertOnMovement: boolean;
  mine: Stream | null;
  /** This phone sends from the 360 camera linked with it. */
  sending360: 'off' | 'starting' | 'on';
  /** This phone, which has the 360 camera, keeps the view to itself. */
  locked: boolean;
  place: number;
  sending: LinkState | 'off';
  status: string;
};

/** What the call needs of the phone itself: modules/pano-view, or a stand-in in the tests. */
export type Phone = {
  startSound(): void;
  stopSound(): void;
  /** Lets the call go on while the app is not on screen: the room's name, or null once it is over. */
  keepCall?(title: string | null): void;
  camera360?: Camera360 | null;
  sharpCut?: SharpCut;
  startMotion(hear: (back: { x: number; y: number; z: number }) => void): () => void;
};

/** What of the state goes in the log. (Never the status: it can hold a name.) */
const NOTED = ['link360', 'sending', 'sending360', 'locked', 'place', 'talking', 'camera', 'motion', 'following', 'black360', 'live', 'sound', 'soundOnly', 'dark'] as const;

const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const seconds = () => Date.now() / 1000;
export const refer = (track?: MediaStreamTrack): TrackRef | null =>
  track ? { link: (track as unknown as { _peerConnectionId?: number })._peerConnectionId ?? -1, id: track.id } : null;

/**
 * The call of one room. The phone with the 360 camera sends to "<room>". Everyone else who talks or
 * shares a camera takes a numbered place, "<room>-p1" to "<room>-p6", and sends there. Everyone
 * receives all the places but their own.
 */
export class Call {
  state: CallState = {
    people: [], around: null, sharp: null, flat: null, link360: 'nobody', talking: false, camera: false, front: true, motion: false,
    following: false, black360: false, live: 1, company: null, sound: true, soundOnly: false, chosen: null, dark: false, alertOnSound: false, alertOnMovement: false, mine: null, sending360: 'off', locked: false, place: 0, sending: 'off', status: 'Joining the call…',
  };
  readonly view = new LookAround();
  touching = false;
  screen = { width: 1, height: 1 };
  /** Set by the 360 view: how light its whole picture is, made small. */
  glance: ((across: number, down: number) => Promise<Uint8Array>) | null = null;
  /** The people around where the view looks, for Follow movement. */
  findPeople: ((looking: Aim) => Promise<Seen[]>) | null = null;
  private handsAt = 0;

  private readonly listeners = new Set<() => void>();
  private readonly viewer = Math.random().toString(36).slice(2, 12).padEnd(10, '0');
  private readonly shared = new SharedLook(this.viewer);
  private motion = new MotionAim();
  private stopMotion: (() => void) | null = null;
  private readonly over = new AbortController();
  private readonly camera360: Watcher;
  private readonly sharpWatcher: Watcher;
  private readonly places = new Map<number, Watcher>();
  private names: Record<string, string> = {};
  private link: Link | null = null;
  private tracks: { audio?: MediaStreamTrack; video?: MediaStreamTrack } = {};
  /** Counts the tries at sending, so that an overtaken one stops. */
  private attempt = 0;

  constructor(private readonly client: RoomClient, private readonly myName: string, private readonly phone: Phone,
    private readonly title = '360 Call') {
    this.camera360 = new Watcher(client, streams.camera(client.room), {
      arrived: ({ picture, sound }) => { this.sounds.set(0, sound); this.hearAll(); this.set({ around: refer(picture), link360: 'connecting' }); },
      state: (state) => this.set({ link360: state, ...(state === 'connected' ? { status: '360 camera live. Drag to look around.' } : {}) }),
      gone: () => this.lose360(),
    }, { retry: 2000 });
    this.sharpWatcher = new Watcher(client, streams.sharp(client.room), {
      arrived: ({ picture, stream }) => this.set({ sharp: refer(picture), flat: stream }),
      gone: () => this.set({ sharp: null, flat: null }),
    }, { sound: false });
    for (const place of PLACES) {
      this.places.set(place, new Watcher(client, streams.place(place, client.room), {
        arrived: ({ stream, sound, picture }) => {
          this.sounds.set(place, sound);
          this.hearAll();
          const person: Person = { place, name: this.names[place] ?? '', stream, sound, picture, seen: !!picture && !picture.muted, quality: 'good', shape: null };
          picture?.addEventListener('unmute', () => this.changePerson(place, { seen: true }));
          picture?.addEventListener('mute', () => this.changePerson(place, { seen: false }));
          this.set({ people: [...this.state.people.filter((one) => one.place !== place), person].sort((a, b) => a.place - b.place) });
        },
        gone: () => this.forget(place),
      }));
    }
  }

  get server() { return this.client.server; }

  // For the screen: subscribe, and read the state.
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  read = () => this.state;
  private set(change: Partial<CallState>) {
    if (this.over.signal.aborted) return;
    const news = NOTED.filter((one) => one in change && change[one] !== this.state[one]).map((one) => `${one} ${change[one]}`);
    if (news.length) log.note('call', news.join(', '));
    this.state = { ...this.state, ...change };
    this.listeners.forEach((listener) => listener());
  }
  private changePerson(place: number, change: Partial<Person>) {
    this.set({ people: this.state.people.map((one) => (one.place === place ? { ...one, ...change } : one)) });
  }
  private forget(place: number) { this.set({ people: this.state.people.filter((one) => one.place !== place) }); }
  private lose360() {
    this.set({ around: null, sharp: null, link360: 'nobody', black360: false, following: false, status: 'The 360 camera stopped.' });
    this.setMotion(false);
  }

  // Joining and leaving. People start muted with the camera off.

  join(as: { talking?: boolean; camera?: boolean } = {}) {
    this.phone.startSound();
    this.phone.keepCall?.(this.title);
    log.note('call', 'joined');
    this.note('joined');
    this.set({ status: 'In the call. Waiting for the 360 camera or other people.' });
    this.camera360.start();
    this.places.forEach((watcher) => watcher.start());
    void this.followWho();
    void this.followLooks();
    void this.keepLooking();
    void this.keepWatchingForMovement();
    void this.keepMeasuring();
    void this.keepListeningForAlerts();
    if (as.talking || as.camera) void this.share(as);
  }

  /** Written in the chat so that the others can be told. The apps look for these exact closing words. */
  private note(what: 'joined' | 'left') {
    return this.client.say(`${this.myName} ${what} the room`, this.myName, { kind: 'info' }).catch(() => {});
  }

  async leave() {
    if (this.over.signal.aborted) return; // (left already, so it is said once)
    log.note('call', 'left');
    this.setMotion(false);
    this.attempt += 1;
    this.over.abort();
    [this.camera360, this.sharpWatcher, ...this.places.values()].forEach((watcher) => watcher.stop());
    Object.values(this.tracks).forEach((track) => track?.stop());
    this.camera?.stop();
    await this.sender?.stop();
    this.phone.stopSound();
    this.phone.keepCall?.(null);
    await this.link?.close(this.client);
    await this.client.leaveCall(this.viewer).catch(() => {});
    await this.note('left');
  }

  private async followWho() {
    while (!this.over.signal.aborted) {
      const answer = await this.client.here(this.state.place, this.myName, this.viewer).catch(() => null);
      if (answer) {
        this.names = answer.names;
        if (answer.live !== this.state.live) this.set({ live: answer.live });
        const others = namesIn({ ...answer, names: Object.fromEntries(Object.entries(answer.names).filter(([place]) => Number(place) !== this.state.place)) });
        const who = company(others, answer.live - 1);
        if (who !== this.state.company) this.set({ company: who });
        if (this.state.people.some((one) => one.name !== (answer.names[one.place] ?? ''))) {
          this.set({ people: this.state.people.map((one) => ({ ...one, name: answer.names[one.place] ?? '' })) });
        }
      }
      await wait(3000);
    }
  }

  // Talking and sharing the camera.

  async toggleTalking() {
    if (!this.sender) return this.share({ talking: !this.state.talking });
    this.set({ talking: !this.state.talking });
    if (this.tracks.audio) this.tracks.audio.enabled = this.state.talking;
  }
  async toggleCamera() {
    if (!this.sender || !this.picture360) return this.share({ camera: !this.state.camera });
    this.picture360.enabled = !this.state.camera; // (off: everyone sees black, and the camera runs on)
    this.set({ camera: !this.state.camera });
  }

  flipCamera() {
    const front = !this.state.front;
    this.set({ front });
    void this.tracks.video?.applyConstraints({ facingMode: front ? 'user' : 'environment' });
  }

  private async track(kind: 'audio' | 'video', on: boolean) {
    if (!on) { this.tracks[kind]?.stop(); delete this.tracks[kind]; return; }
    if (this.tracks[kind]) return;
    const asked = kind === 'audio' ? { audio: true } : { video: { facingMode: this.state.front ? 'user' : 'environment', width: 1280, height: 720, frameRate: 30 } };
    const [track] = (await webrtc.mediaDevices.getUserMedia(asked)).getTracks();
    this.tracks[kind] = track;
  }

  // Sending from a 360 camera linked with this phone. Its microphone goes along with the 360
  // picture, so meanwhile this phone needs no place.

  private sender: Sender360 | null = null;
  private picture360: MediaStreamTrack | null = null;
  /** How the camera is linked with this phone; null where it cannot be. */
  get canSend360() { return this.camera?.how ?? null; }
  private get camera() { return this.phone.camera360 ?? (this.phone.sharpCut && isTestServer(this.server) ? standIn : null); }

  async start360() {
    const camera360 = this.camera;
    if (!camera360 || this.state.sending360 !== 'off') return;
    if (this.state.link360 !== 'nobody') return this.set({ status: 'Someone else is sending from a 360 camera already.' });
    this.set({ sending360: 'starting', status: 'Looking for the 360 camera…' });
    const { talking } = this.state;
    try {
      const picture = await camera360.start({ width: 1920, height: 960 }, (status) => this.set({ status }), (why) => void this.stop360(why));
      if (this.over.signal.aborted) return camera360.stop();
      this.picture360 = picture;
      await this.share({ talking: false, camera: false });
      await this.track('audio', true).catch(() => {}); // (without a microphone, the picture alone)
      if (this.tracks.audio) this.tracks.audio.enabled = talking;
      if (this.over.signal.aborted) return void this.stop360('');
      this.camera360.stop();
      this.sharpWatcher.stop();
      this.phone.keepCall?.(this.title);
      this.set({ sending360: 'on', talking: talking && !!this.tracks.audio, camera: true, around: refer(picture), sharp: null, flat: null, link360: 'connecting', status: 'Sending from the 360 camera…' });
      this.sender = new Sender360(this.client, picture, this.tracks.audio, this.phone.sharpCut, (link360) => this.set({ link360, ...(link360 === 'connected' ? { status: 'You are sending from the 360 camera.' } : link360 === 'interrupted' ? { status: 'Connection lost. Sending again…' } : {}) }));
    } catch (problem) {
      const why = (problem as Error)?.message || 'unknown';
      log.note('call', `no 360 camera: ${why}`);
      camera360.stop();
      this.set({ sending360: 'off', status: why });
    }
  }

  async stop360(why = 'No longer sending from the 360 camera.') {
    if (this.state.sending360 === 'off') return;
    const { sender } = this, { talking } = this.state;
    if (this.state.locked) this.tell({ lock: false });
    this.sender = this.picture360 = null;
    this.camera?.stop();
    await sender?.stop();
    if (this.over.signal.aborted) return;
    await this.track('audio', false);
    this.lose360();
    this.set({ sending360: 'off', locked: false, talking: false, camera: false, status: why });
    this.camera360.start();
    if (talking) await this.share({ talking: true });
  }

  /** The phone with the camera can keep the view to itself; the server lets no other phone. */
  toggleLock() { if (this.sender) this.tell({ lock: !this.state.locked }); }

  /** (Re)starts the outgoing link with whatever is switched on now. */
  private async share(change: { talking?: boolean; camera?: boolean }) {
    const mine = ++this.attempt;
    const overtaken = () => mine !== this.attempt || this.over.signal.aborted;
    this.set(change);
    for (const [kind, on, what] of [['audio', this.state.talking, 'microphone'], ['video', this.state.camera, 'camera']] as const) {
      try { await this.track(kind, on); } catch (problem) {
        log.note('call', `no ${what}: ${(problem as Error)?.name ?? ''} ${(problem as Error)?.message ?? ''}`);
        this.set(kind === 'audio' ? { talking: false, status: `The ${what} is not allowed.` } : { camera: false, status: `The ${what} is not allowed.` });
      }
      if (overtaken()) return;
    }
    this.phone.keepCall?.(this.title); // (the microphone or camera may just have been allowed)
    this.set({ mine: this.tracks.video ? new webrtc.MediaStream([this.tracks.video]) : null });

    const { link } = this;
    const freed = this.state.place;
    this.link = null;
    // The old session ends first, so that this phone does not meet its own picture there.
    await link?.close(this.client);
    const sent = [this.tracks.audio, this.tracks.video].filter((track) => !!track);
    if (overtaken()) return;
    if (!sent.length) {
      this.set({ place: 0, sending: 'off' });
      if (freed) this.places.get(freed)?.start();
      return;
    }

    let place = freed;
    if (!place) {
      // Taking a place someone is using would cut them off, so every place is looked at first.
      for (let n = 0; n < 80 && [...this.places.values()].some((watcher) => !watcher.checked); n++) await wait(100);
      // (Someone who took a place a moment ago is known to the server before their stream is seen here.)
      const taken = (await this.client.here(0, this.myName, this.viewer).catch(() => null))?.names ?? {};
      if (overtaken()) return;
      place = PLACES.find((one) => !this.places.get(one)!.isLive && !taken[one]) ?? 0;
      if (!place) return void this.set({ talking: false, camera: false, status: `The call is full: ${PLACES.length} people are already talking or sharing.` });
      this.places.get(place)!.stop();
      this.forget(place);
    }
    this.set({ place, sending: 'connecting' });
    if (!freed) await this.client.here(place, this.myName, this.viewer).catch(() => {});
    try {
      const made = await sendTo(this.client, streams.place(place, this.client.room), sent, this.over.signal);
      if (overtaken()) return void made.close(this.client);
      this.link = made;
      this.set({ sending: made.state });
      made.onState = (state) => this.set({ sending: state });
      await made.untilOver(this.over.signal);
      if (overtaken()) return;
      this.set({ status: 'Connection lost. Joining again…' });
    } catch {
      if (overtaken()) return;
      this.set({ sending: 'interrupted', status: 'Could not reach the media server. Trying again…' });
    }
    await wait(2000);
    if (!overtaken()) await this.share({});
  }

  // Sound and pictures, as far as the connection carries them.

  private readonly sounds = new Map<number, MediaStreamTrack | undefined>();
  private readonly arrival = new ArrivalWatch();
  toggleSound() { this.set({ sound: !this.state.sound }); this.hearAll(); }
  private hearAll() { this.sounds.forEach((track) => { if (track) track.enabled = this.state.sound; }); }

  private get watchers(): [number, Watcher][] { return [[0, this.camera360], [-1, this.sharpWatcher], ...this.places]; }

  /** How well things arrive, from what the links have lost lately: each person's edge, and whether there is room for pictures at all. */
  private async keepMeasuring() {
    let before = new Map<Link, { sound: Count; picture: Count }>();
    const judged = new Map<number, Count>();
    for (let looks = 1; ; looks++) {
      await wait(ArrivalWatch.EVERY * 1000);
      if (this.over.signal.aborted) return;
      const now: typeof before = new Map();
      let [sound, picture] = [none, none];
      for (const [place, { link, isLive }] of this.watchers) {
        const came = isLive && link ? await link.arrivals() : null;
        if (!came || !link) continue;
        now.set(link, came);
        const last = before.get(link);
        if (last) { sound = add(sound, since(came.sound, last.sound)); picture = add(picture, since(came.picture, last.picture)); }
        const { shape } = came;
        if (shape && this.state.people.some((one) => one.place === place && one.shape !== shape)) this.changePerson(place, { shape });
        if (place < 1 || looks % 2) continue;
        const [all, was] = [add(came.sound, came.picture), judged.get(place)];
        judged.set(place, all);
        const quality = was ? judge(since(all, was)) : 'good';
        if (this.state.people.some((one) => one.place === place && one.quality !== quality)) this.changePerson(place, { quality });
      }
      before = now;
      if (this.arrival.look(sound, picture, now.size > 0, seconds())) this.askForPictures(!this.arrival.soundOnly);
    }
  }
  private askForPictures(on: boolean) {
    this.set({ soundOnly: !on, ...(on || this.sender ? {} : { around: null, sharp: null, flat: null }), status: on ? 'Asking for video again…' : 'Poor connection: sound only.' });
    this.camera360.setPictures(on); // (what this phone sends itself goes on)
    this.places.forEach((watcher) => watcher.setPictures(on));
  }
  /** The person wants pictures now, whatever the connection is like. */
  tryPictures() { if (this.state.soundOnly) { this.arrival.tryPictures(); this.askForPictures(true); } }

  enlarge(chosen: Big) { this.set({ chosen }); }
  setDark(dark: boolean) { this.set({ dark }); }

  /** For a phone left to watch over something: at most one alert a minute, here and in the chat. */
  onAlert: (what: string) => void = () => {};
  setAlerts(alertOnSound: boolean, alertOnMovement: boolean) { this.set({ alertOnSound, alertOnMovement }); }
  private async keepListeningForAlerts() {
    let watch = new AlertWatch();
    for (let looks = 0; ; looks++) {
      await wait(500);
      if (this.over.signal.aborted) return;
      const { alertOnSound, alertOnMovement, around } = this.state;
      if (!alertOnSound && !alertOnMovement) { watch = new AlertWatch(); continue; }
      let level: number | null = null;
      if (alertOnSound) for (const [, { link }] of this.watchers) level = Math.max(level ?? 0, (await link?.arrivals())?.level ?? 0);
      const picture = alertOnMovement && around && looks % 2 ? await this.glance?.(ACROSS, DOWN).catch(() => null) : null;
      const what = watch.look(level, picture?.length ? picture : null, seconds());
      if (what) this.onAlert(what);
    }
  }

  // Looking around. Everyone looks the same way, and one person at a time turns the view.

  /** Asked by the 360 view before each drawing. */
  aim() {
    const now = seconds();
    this.view.follow(this.shared.follows(now, this.touching) ? this.shared.aim : null, now);
    return { ...this.looking(), tanV: this.view.drawnTanV };
  }
  private looking() { return this.motion.looking(this.view); }

  drag(x: number, y: number) {
    if (this.shared.someoneElseSteers) return this.set({ status: `${this.shared.holder!.name} is turning the view.` });
    this.handsAt = Date.now();
    this.shared.turnedByMe = true;
    this.view.drag(x, y, this.screen.height);
  }
  recentre() {
    if (this.shared.someoneElseSteers) return this.set({ status: `${this.shared.holder!.name} is turning the view.` });
    this.setMotion(false);
    this.turnTo({ yaw: 0, pitch: 0 });
    this.view.fov = new LookAround().fov;
  }
  /** Turns the view, for everyone. */
  turnTo(aim: Aim) {
    if (this.shared.someoneElseSteers) return this.set({ status: `${this.shared.holder!.name} is turning the view.` });
    this.handsAt = Date.now();
    this.shared.turnedByMe = true;
    Object.assign(this.view, aim);
  }
  get aimNow(): Aim { return this.looking(); }
  /** Zoom is each person's own. */
  pinch(spread: number) { this.view.pinch(spread); }

  toggleMotion() { this.setMotion(!this.state.motion); }
  private setMotion(on: boolean) {
    if (on === this.state.motion) return;
    if (!on) {
      Object.assign(this.view, this.looking()); // keep looking where the phone was pointing
      this.stopMotion?.();
      this.stopMotion = null;
      this.motion = new MotionAim();
      this.set({ motion: false });
      // Switching motion off hands the controls back, unless someone else already has them.
      if (!this.shared.someoneElseSteers) this.tell({ release: true });
      return;
    }
    // Switching motion on takes the controls, also from whoever has them now.
    this.shared.willClaim(seconds());
    this.stopMotion = this.phone.startMotion((back) => this.motion.hear(back, this.view));
    this.set({ motion: true });
    this.tell({ claim: true });
  }

  private tell(post: LookPost) {
    const ready = this.shared.begin(post, seconds());
    if (ready) void this.deliver(ready);
  }
  private async deliver(post: LookPost) {
    const { width, height } = this.screen;
    const state = await this.client.look(this.viewer, this.myName, this.view.tanH(width, height), this.view.tanV, this.sender ? { host: true, ...post } : post).catch(() => null);
    if (this.over.signal.aborted) return;
    if (state) this.hear(state);
    const next = this.shared.finished(seconds());
    if (next) await this.deliver(next);
  }
  private hear(state: LooksState) {
    this.sender?.hear(state);
    const locked = !!this.sender && state.holder?.id === this.viewer && !!state.holder.locked;
    if (locked !== this.state.locked) this.set({ locked, status: locked ? 'You have locked the view.' : 'The view is unlocked.' });
    const { stopMotion, say } = this.shared.hear(state, seconds(), this.state.motion);
    if (stopMotion) this.setMotion(false);
    if (say && this.state.around) this.set({ status: say });
  }
  private async followLooks() {
    while (!this.over.signal.aborted) {
      const state = await this.client.followLooks(this.shared.version, this.over.signal).catch(() => null);
      if (this.over.signal.aborted) return;
      if (state) this.hear(state); else await wait(3000);
    }
  }
  private async keepLooking() {
    while (!this.over.signal.aborted) {
      await wait(100);
      const live = this.state.link360 === 'connected';
      if (live && !this.sender && !this.sharpWatcher.running) this.sharpWatcher.start();
      if (!live && this.sharpWatcher.running) { this.sharpWatcher.stop(); this.set({ sharp: null }); }
      const post = live ? this.shared.tick(seconds(), this.looking(), this.state.motion && this.motion.heard) : null;
      if (post?.yaw !== undefined && post.pitch !== undefined) this.sender?.aim({ yaw: post.yaw, pitch: post.pitch });
      if (post) void this.deliver(post);
    }
  }

  // Follow movement: the view glides to where something moves, for everyone. It holds still while
  // someone turns the view by hand, here or elsewhere.

  toggleFollowing() {
    const following = !this.state.following;
    this.set({ following, status: following ? 'Following movement: the view turns to where something moves, for everyone.' : 'No longer following movement.' });
  }

  private async keepWatchingForMovement() {
    let last: Uint8Array | null = null;
    const follower = new Follower();
    const free = () => this.state.following && this.state.link360 === 'connected' && !this.shared.someoneElseSteers
      && !this.state.motion && !this.touching && Date.now() - this.handsAt > HANDS_OFF_MS;
    void (async () => {
      // The turn itself, a little at a time; said to the others as any turn is.
      for (let then = seconds(); !this.over.signal.aborted; await wait(16)) {
        const now = seconds(), passed = now - then;
        then = now;
        const next = free() ? follower.step(this.view, passed, now) : null;
        if (!next) { if (!this.state.following) await wait(200); continue; }
        this.view.yaw = next.yaw;
        this.view.pitch = clampPitch(next.pitch);
        this.shared.turnedByMe = true;
      }
    })();
    // The view is held on a scene only while a person moves in it. A person not found again for a while is forgotten.
    let people: Seen[] = [], peopleAt = 0;
    void (async () => {
      for (; !this.over.signal.aborted; await wait(1000)) {
        const found = this.state.following && free() ? await this.findPeople?.(this.looking()).catch(() => null) : null;
        if (found?.length) { people = found; peopleAt = seconds(); }
      }
    })();
    let blacks = 0; // (looks in a row; the very first pictures of a camera that has just come can be black)
    for (; !this.over.signal.aborted; await wait(EVERY_MS)) {
      const now = this.state.around && await this.glance?.(ACROSS, DOWN).catch(() => null);
      if (!now?.length) { last = null; continue; }
      blacks = isBlack(now) ? blacks + 1 : 0;
      const black360 = blacks > 0 && (blacks >= 4 || this.state.black360);
      if (black360 !== this.state.black360) this.set({ black360, status: black360 ? "The 360 camera's video is off; sound only." : '360 camera live. Drag to look around.' });
      if (!free()) { last = null; follower.letGo(); continue; }
      const found = last && whereItMoves(now, last, this.looking(), seconds() - peopleAt < 2.5 ? people : []);
      last = now;
      follower.hear(found, this.looking(), seconds());
    }
  }
}
