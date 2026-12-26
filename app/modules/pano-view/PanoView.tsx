import { NativeModule, requireNativeModule, requireNativeView } from 'expo';
import type { ComponentType, Ref } from 'react';
import type { ViewProps } from 'react-native';

import type { SameWifi } from '../../src/call/direct';
import type { Phone, TrackRef } from '../../src/call/call';
import type { Person } from '../../src/core/movement';

/** What the view last did, once a second. */
export type Numbers = { drawn: number; arrived: number; width: number; height: number; sharp: boolean };

export type PanoViewRef = {
  /** Where to look: yaw and pitch in radians, and the tangent of half the view's height. */
  look(yaw: number, pitch: number, tanV: number): Promise<void>;
  /** How light the whole 360 picture is, made small, one byte a square, top row first. */
  smallPicture(across: number, down: number): Promise<Uint8Array>;
  /** The people around where the view looks. */
  people(yaw: number, pitch: number): Promise<Person[]>;
};

type Props = ViewProps & {
  ref?: Ref<PanoViewRef>;
  around: TrackRef | null;
  sharp: TrackRef | null;
  onNumbers?: (event: { nativeEvent: Numbers }) => void;
};

type Back = { x: number; y: number; z: number };
declare class PanoModule extends NativeModule<{ onMotion(back: Back): void; onOpened(by: Opened): void; onWifiAnswer(by: { answer: string }): void }> {
  startSound(): void;
  stopSound(): void;
  startMotion(): void;
  stopMotion(): void;
  soundRoutes(): SoundRoute[];
  setSoundRoute(id: string): void;
  keepCall(title: string | null): void;
  lastEnds(): PhoneEnd[];
  smallWindow(on: boolean): void;
  snapshot(path: string): Promise<boolean>;
  hostWifi(offer: string): Promise<HostPlace | null>;
  openWifi(address: string, port: number, key: string): Promise<string>;
  answerWifi(answer: string): Promise<void>;
  stopWifi(): void;
  listen(on: boolean): void;
  ring(room: string, title: string, text: string): void;
  stopRinging(): void;
  overLockScreen(on: boolean): void;
  opened(): Opened | null;
}
/** The app was opened by a room's ringing notice; answer: by its "Answer". */
export type Opened = { room: string; answer: boolean };
type HostPlace = { address: string; port: number; key: string };
/** A place the sound can come out, such as the speaker or a headset. */
export type SoundRoute = { id: string; name: string; on: boolean };
/** A run of the app that ended in a crash or a freeze, as Android remembers it. */
export type PhoneEnd = { at: number; kind: string; what: string; trace: string };
const native = requireNativeModule<PanoModule>('PanoView');

export const phone: Phone = {
  startSound: () => native.startSound(),
  stopSound: () => native.stopSound(),
  keepCall: (title) => native.keepCall(title),
  startMotion(hear) {
    const listening = native.addListener('onMotion', hear);
    native.startMotion();
    return () => { listening.remove(); native.stopMotion(); };
  },
};

export const soundRoutes = () => native.soundRoutes();
export const setSoundRoute = (id: string) => native.setSoundRoute(id);
/** While on, leaving the app keeps the call's picture in a small window over the other apps (Android). */
export const smallWindow = (on: boolean) => native.smallWindow(on);
export const lastEnds = () => native.lastEnds();

/** Two phones on one Wi-Fi swapping what a call needs to begin, with no server. */
export const sameWifi: SameWifi = {
  async host(offer, answered) {
    const place = await native.hostWifi(offer);
    if (!place) return null;
    const hearing = native.addListener('onWifiAnswer', ({ answer }) => answered(answer));
    return { ...place, stop() { hearing.remove(); native.stopWifi(); } };
  },
  open: ({ address, port, key }) => native.openWifi(address, port, key),
  answer: (answer) => native.answerWifi(answer),
};

/** Keeps a still of the largest moving picture on the screen, as a JPEG. False if there is none. */
export const snapshot = (path: string) => native.snapshot(path);

/** Android: the app may go on listening to its rooms while it is not on screen, with a standing notice. */
export const listen = (on: boolean) => native.listen(on);
/** Android: rings with the phone's own ringtone, over the lock screen too. */
export const ring = (room: string, title: string, text: string) => native.ring(room, title, text);
export const stopRinging = () => { native.stopRinging(); native.overLockScreen(false); };
export const onOpened = (hear: (by: Opened) => void) => { const first = native.opened(); if (first) hear(first); return native.addListener('onOpened', hear); };

export default requireNativeView<Props>('PanoView') as ComponentType<Props>;
