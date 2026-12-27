import { useKeepAwake } from 'expo-keep-awake';
import { LinearGradient } from 'expo-linear-gradient';
import { StatusBar } from 'expo-status-bar';
import { useEffect, useMemo, useRef, useState } from 'react';
import { Animated, PanResponder, Platform, Pressable, ScrollView, StyleSheet, useWindowDimensions, View, type GestureResponderEvent, type ViewStyle } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { RTCPIPView, RTCView } from 'react-native-webrtc';

import { PanoView, smallWindow, type Numbers, type PanoViewRef } from '../../modules/pano-view';
import { app } from '../app/app';
import type { RoomModel } from '../app/room';
import type { Big, Call, Person } from '../call/call';
import { isTestServer } from '../core/address';
import { fills } from '../core/fit';
import { useStore } from '../core/store';
import { RoundVideo, WindowPicture } from './Video';
import { Backdrop, colorOf, colors, Icon, Panel, Pill, RoundButton, Words } from './look';

/** The test phones, whose server is the computer they run on, show some figures for the test to read. */
const isTest = (call: { server: string }) => isTestServer(call.server);

/**
 * The call: one picture fills the screen, the rest are tiles along the top (down the left when the
 * phone is on its side), with round buttons that fade away after a few seconds. [small]: a little
 * picture over the full-screen chat instead, and a tap goes back.
 */
export function CallScreen({ room, call, small, onMenu, onInvite }: { room: RoomModel; call: Call; small: boolean; onMenu: () => void; onInvite: () => void }) {
  useKeepAwake();
  const state = useStore(call);
  const { unread } = useStore(room);
  const edges = useSafeAreaInsets();
  const { width, height } = useWindowDimensions();
  const wide = width > height;

  // The controls fade out four seconds after the last touch. What is switched off stays in sight.
  const light = useRef(new Animated.Value(1)).current;
  const [shown, setShown] = useState(true);
  const [touched, setTouched] = useState(0);
  const touch = () => { if (!shown || Date.now() - touched > 500) setTouched(Date.now()); };
  useEffect(() => {
    setShown(true);
    Animated.timing(light, { toValue: 1, duration: 200, useNativeDriver: true }).start();
    const fade = setTimeout(() => { setShown(false); Animated.timing(light, { toValue: 0, duration: 300, useNativeDriver: true }).start(); }, 4000);
    return () => clearTimeout(fade);
  }, [touched, light, small]);

  // Two taps on a flat picture: whole, with black bands, or filling the screen.
  const [other, setOther] = useState(false);
  const tapped = useRef(0);
  const tap = () => { const now = Date.now(); if (now - tapped.current < 350) { setOther(!other); tapped.current = 0; } else tapped.current = now; touch(); };

  const has360 = !!state.around && state.link360 !== 'nobody' && !state.black360;
  const seen = state.people.filter((one) => one.seen);
  const can = (one: Big) => (one === 'around' ? has360 : one === 'me' ? !!state.mine : seen.some((person) => person.place === one));
  // The 360 camera fills the screen when there is one, then whoever shares a camera first, then this phone's own.
  const big: Big = state.chosen !== null && can(state.chosen) ? state.chosen : has360 ? 'around' : seen[0]?.place ?? (state.mine ? 'me' : null);
  useEffect(() => setOther(false), [big]);
  const tiles: Exclude<Big, null>[] = small ? [] : [...(has360 && big !== 'around' ? ['around' as const] : []), ...state.people.map((one) => one.place).filter((place) => place !== big), ...(state.mine && big !== 'me' ? ['me' as const] : [])];
  const person = state.people.find((one) => one.place === big);
  const others = !!state.company || state.people.length > 0 || state.link360 === 'connected';
  // Starting a call rings nobody by itself, so someone alone in it is offered to.
  const alone = state.company === '' && !others;
  const [met, setMet] = useState(false);
  const [aloneShut, setAloneShut] = useState(false);
  useEffect(() => { if (others) setMet(true); }, [others]);
  const offerRing = alone && !aloneShut;

  // Where a tile is drawn. The 360 view is one and the same wherever it is, so that its picture never has to start again.
  const strip = tiles.length > 1;
  const spot = (one: Exclude<Big, null>) => tiles.indexOf(one);
  const size = (one: Exclude<Big, null>) => (one === 'around' ? { width: 160, height: 90 } : strip ? { width: 96, height: 96 } : wide ? { width: 150, height: 112 } : { width: 112, height: 150 });
  const lonely = tiles.length === 1 ? tiles[0] : null;

  const tile = (one: Exclude<Big, null>) => (
    <Pressable key={one} accessibilityRole="button" accessibilityLabel={one === 'around' ? 'The 360 camera' : one === 'me' ? 'Your camera' : state.people.find((p) => p.place === one)?.name || `Place ${one}`}
      onPress={() => { touch(); if (can(one)) call.enlarge(one); }} style={[size(one), { borderRadius: 16, overflow: 'hidden', backgroundColor: '#000' }]}>
      {one === 'around' ? <Around call={call} around={state.around!} sharp={null} top={0} main={false} onTouch={touch} />
        : one === 'me' ? <><RoundVideo id="mine" url={state.mine!.toURL()} mirror={state.front} /><Words size={12} bold style={styles.name}>You</Words></>
          : <PersonTile person={state.people.find((p) => p.place === one)!} />}
    </Pressable>
  );

  // Left for another app, the call keeps its picture in a small window over it.
  const floats = big !== null && big !== 'me' && !state.dark;
  useEffect(() => { smallWindow(floats); return () => smallWindow(false); }, [floats]);
  const flat = big === 'around' ? state.flat : person?.seen ? person.stream : null;
  // A 360 picture that went black is out of sight but still looked at, or nothing would notice its coming back.
  const blackWatch = state.around && state.black360 && (
    <View pointerEvents="none" style={{ position: 'absolute', width: 2, height: 2, opacity: 0 }}><Around call={call} around={state.around} sharp={null} top={0} main={false} onTouch={touch} /></View>
  );
  // On an iPhone the picture brings its small window itself, from behind the one that is seen.
  const window = Platform.OS === 'ios' && flat && <RTCPIPView streamURL={flat.toURL()} objectFit="cover" iosPIP={{ enabled: true, startAutomatically: true, stopAutomatically: true, preferredSize: { width: 180, height: 240 } }}
    style={small ? StyleSheet.absoluteFill : { position: 'absolute', left: width / 2 - 45, top: height / 2 - 60, width: 90, height: 120 }} />;
  const inWindow = floats && <WindowPicture call={call} big={big} person={person} />;

  if (small) {
    return (<>
      <Pressable testID="smallCall" accessibilityRole="button" accessibilityLabel="Back to the call" onPress={() => room.showChat(false)} style={[styles.small, { top: edges.top + (wide ? 68 : 132) }]}>
        {blackWatch}
        {window}
        <View pointerEvents="none" style={{ flex: 1 }}><Picture call={call} big={big} person={person} others={others} top={0} main={false} onTouch={touch} tiny /></View>
      </Pressable>
      {inWindow}
    </>);
  }
  if (state.dark) return <Dark call={call} />;

  const faded = { opacity: light };
  const hidden = shown ? 'auto' : 'none';
  const off = (on: boolean) => (on ? faded : { opacity: 1 });
  // The names are below the buttons, or on a phone on its side, where they stand in a column, beside them.
  const named = (word: string) => ({ word, beside: wide, ...(wide ? {} : { style: { width: Math.min(72, (width - 16) / 5) } }) });
  const big5 = wide ? 52 : Math.min(60, (width - 16) / 5 - 8);
  const above = (word: string) => ({ word, style: { width: 64 } });
  return (
    <View style={{ flex: 1, backgroundColor: '#000' }}>
      <StatusBar style="light" hidden={!shown} />
      {blackWatch}
      {window}
      <Pressable style={StyleSheet.absoluteFill} onPress={tap} accessible={false}><Picture call={call} big={big} person={person} others={others} top={edges.top} main onTouch={touch} still={offerRing} fill={fills(big === 'me' ? null : person?.shape ?? null, width / height) !== other} /></Pressable>
      {big === 'around' && !isTest(call) && <LookHint />}

      {lonely && <Floating top={edges.top + (wide ? 12 : 88)} right={edges.right + (wide ? 160 : 12)}>{tile(lonely)}</Floating>}
      {strip && <ScrollView horizontal={!wide} showsHorizontalScrollIndicator={false} showsVerticalScrollIndicator={false} contentContainerStyle={{ gap: 6 }}
        style={[{ position: 'absolute', left: edges.left + 8, flexGrow: 0 }, wide ? { top: edges.top + 84, bottom: 8 } : { top: edges.top + 84, right: 8 }]}>{tiles.sort((a, b) => spot(a) - spot(b)).map(tile)}</ScrollView>}

      <View pointerEvents="box-none" style={{ position: 'absolute', top: edges.top + 8, left: edges.left + 6, right: edges.right + (wide ? 160 : 6), flexDirection: 'row' }}>
        {/* Unread messages turn the button blue and keep it on screen. */}
        <Animated.View style={off(!unread)} pointerEvents={unread ? 'auto' : hidden}><RoundButton id="toChat" icon="chat" {...above('Chat')} label={unread ? `Chat, ${unread} unread. The call keeps going.` : 'Chat. The call keeps going.'} size={46} badge={unread} fill={unread ? colors.blue : undefined} onPress={() => room.showChat(true)} /></Animated.View>
        <Animated.View style={[faded, { flex: 1, flexDirection: 'row' }]} pointerEvents={shown ? 'box-none' : 'none'}>
          {has360 && <RoundButton id="recentre" icon="recenter" {...above('Center')} label="Center the view" size={46} onPress={() => call.recentre()} />}
          {has360 && <RoundButton id="motion" icon="motion" {...above('Motion')} label={state.motion ? 'Stop turning the view with this phone' : 'Turn the view for everyone by moving this phone'} size={46} fill={state.motion ? colors.blue : undefined} onPress={() => call.toggleMotion()} />}
          <View style={{ flex: 1 }} pointerEvents="none" />
          <RoundButton id="callMenu" icon="more" {...above('More')} label="This room's menu" size={46} onPress={onMenu} />
        </Animated.View>
      </View>

      {!wide && <Animated.View pointerEvents="none" style={[faded, { position: 'absolute', left: 0, right: 0, bottom: 0 }]}><LinearGradient colors={['rgba(0, 0, 0, 0)', 'rgba(0, 0, 0, 0.6)']} style={{ height: edges.bottom + 120 }} /></Animated.View>}
      {offerRing && wide && <Alone room={room} met={met} onInvite={onInvite} onShut={() => setAloneShut(true)} style={{ position: 'absolute', left: edges.left + 14, bottom: 14, width: 340 }} />}
      <View pointerEvents="box-none" style={[{ position: 'absolute', gap: 10, alignItems: 'center' }, wide ? { right: edges.right + 14, top: 0, bottom: 0, justifyContent: 'center' } : { left: 0, right: 0, bottom: edges.bottom + 10 }]}>
        {offerRing && !wide && <Alone room={room} met={met} onInvite={onInvite} onShut={() => setAloneShut(true)} style={{ width: width - 28, maxWidth: 440, marginBottom: 6 }} />}
        {state.soundOnly && (
          <View style={{ flexDirection: 'row', alignItems: 'center', gap: 10, borderRadius: 22, paddingLeft: 16, padding: 6, backgroundColor: 'rgba(0, 0, 0, 0.6)' }}>
            <Words size={14}>Poor connection: sound only</Words><Pill label="Try video" tint={colors.blue} style={{ minHeight: 32, paddingVertical: 2 }} onPress={() => call.tryPictures()} />
          </View>
        )}
        {!wide && (!offerRing || state.sending === 'interrupted') && (
          <Animated.View pointerEvents="none" style={[state.company === '' ? { opacity: 1 } : faded, { borderRadius: 16, paddingHorizontal: 12, paddingVertical: 5, marginHorizontal: 16, backgroundColor: 'rgba(0, 0, 0, 0.45)' }]}>
            <Words id="status" size={13}>{state.sending === 'interrupted' ? 'Connection lost. Joining again…' : state.company === '' ? 'Only you are here' : state.company ? `With ${state.company}` : state.status}</Words>
          </Animated.View>
        )}
        {isTest(call) && <Words id="where" size={10}>{`${state.live} in the call · 360 camera: ${state.link360} · sending: ${state.sending}${state.place ? ` from place ${state.place}` : ''}`}</Words>}
        <View pointerEvents="box-none" style={{ flexDirection: wide ? 'column' : 'row', gap: wide ? 10 : 0, alignItems: wide ? 'flex-end' : 'flex-start' }}>
          <Animated.View style={off(state.talking)} pointerEvents={state.talking ? hidden : 'auto'}><RoundButton id="talk" icon={state.talking ? 'mic' : 'micOff'} {...named(state.talking ? 'Mute' : 'Unmute')} size={big5} label={state.talking ? 'Stop talking' : 'Talk'} off={!state.talking} onPress={() => { touch(); void call.toggleTalking(); }} /></Animated.View>
          <Animated.View style={off(state.camera)} pointerEvents={state.camera ? hidden : 'auto'}><RoundButton id="camera" icon={state.camera ? 'camera' : 'cameraOff'} {...named(state.camera ? 'Camera' : 'Camera off')} size={big5} label={state.camera ? 'Stop camera' : 'Share camera'} off={!state.camera} onPress={() => { touch(); void call.toggleCamera(); }} /></Animated.View>
          <Animated.View style={off(state.sound)} pointerEvents={state.sound ? hidden : 'auto'}><RoundButton id="sound" icon={state.sound ? 'sound' : 'soundOff'} {...named(state.sound ? 'Sound' : 'Sound off')} size={big5} label={state.sound ? 'Turn sound off' : 'Turn sound on'} off={!state.sound} onPress={() => { touch(); call.toggleSound(); }} /></Animated.View>
          {state.camera && state.sending360 !== 'on' && <Animated.View style={faded} pointerEvents={hidden}><RoundButton id="flip" icon="flip" {...named('Flip')} size={big5} label="Switch between front and back camera" onPress={() => { touch(); call.flipCamera(); }} /></Animated.View>}
          <Animated.View style={faded} pointerEvents={hidden}><RoundButton id="hangup" icon="endCall" {...named('Leave')} label="Leave the call" size={big5} fill={colors.end} onPress={room.endCall} /></Animated.View>
        </View>
      </View>
      {inWindow}
    </View>
  );
}

/** While nobody else is in the call: ring the others, or invite someone. */
function Alone({ room, met, onInvite, onShut, style }: { room: RoomModel; /** Someone was, before. */ met: boolean; onInvite: () => void; onShut: () => void; style: ViewStyle }) {
  const [rang, setRang] = useState<'no' | 'ringing' | 'once'>('no');
  useEffect(() => { if (rang !== 'ringing') return; const over = setTimeout(() => setRang('once'), 15_000); return () => clearTimeout(over); }, [rang]);
  const ring = () => { setRang('ringing'); void room.ringEveryone(true).then((sent) => { if (!sent) setRang('no'); }); };
  return (
    <Panel style={[{ padding: 18, gap: 10 }, style]}>
      <View style={{ flexDirection: 'row', alignItems: 'center' }}>
        <Words id="alone" size={20} bold style={{ flex: 1 }}>{met ? 'Everyone else has left' : 'Nobody else is here yet'}</Words>
        <Pressable testID="shutAlone" accessibilityRole="button" accessibilityLabel="Hide this" hitSlop={12} onPress={onShut}><Icon name="close" size={22} color={colors.faint} /></Pressable>
      </View>
      <Pill id="ringNow" icon="bell" bold tint={colors.go} disabled={rang === 'ringing'} style={{ minHeight: 54, borderRadius: 27 }} onPress={ring}
        label={rang === 'no' ? 'Ring everyone' : rang === 'ringing' ? 'Ringing everyone…' : 'Ring again'} />
      <Pill id="inviteNow" icon="share" label="Invite someone new" style={{ minHeight: 50, borderRadius: 25 }} onPress={onInvite} />
    </Panel>
  );
}

/** For a few seconds in each call, until this person has once turned the 360 view with a finger. */
function LookHint() {
  const { lookedAround } = useStore(app);
  const [over, setOver] = useState(false);
  useEffect(() => { const end = setTimeout(() => setOver(true), 10_000); return () => clearTimeout(end); }, []);
  if (lookedAround || over) return null;
  return (
    <View pointerEvents="none" style={[StyleSheet.absoluteFill, { alignItems: 'center', justifyContent: 'center' }]}>
      <View style={{ borderRadius: 24, paddingVertical: 14, paddingHorizontal: 20, backgroundColor: 'rgba(0, 0, 0, 0.66)', alignItems: 'center', gap: 4 }}>
        <View style={{ flexDirection: 'row', alignItems: 'center', gap: 12 }}><Icon name="back" size={26} /><Words id="hint" size={19} bold>Drag to look around</Words><View style={{ transform: [{ scaleX: -1 }] }}><Icon name="back" size={26} /></View></View>
        <Words size={15} style={{ color: 'rgba(255, 255, 255, 0.85)' }}>Pinch to zoom</Words>
      </View>
    </View>
  );
}

/** What fills the screen, or the small picture over the chat. */
function Picture({ call, big, person, others, top, main, onTouch, tiny, still, fill }: { call: Call; big: Big; person?: Person; others: boolean; top: number; main: boolean; onTouch: () => void; tiny?: boolean; /** Something else says already that nobody is here. */ still?: boolean; fill?: boolean }) {
  const { state } = call;
  if (big === 'around' && state.around) return <Around call={call} around={state.around} sharp={state.sharp} top={top} main={main} onTouch={onTouch} />;
  if (big === 'me' && state.mine) return <RTCView streamURL={state.mine.toURL()} mirror={state.front} objectFit={tiny || fill ? 'cover' : 'contain'} style={StyleSheet.absoluteFill} />;
  if (person) return <RTCView testID="big" streamURL={person.stream.toURL()} objectFit={tiny || fill ? 'cover' : 'contain'} style={StyleSheet.absoluteFill} />;
  return (
    <View style={[StyleSheet.absoluteFill, { alignItems: 'center', justifyContent: 'center', padding: 8, gap: 10 }]}>
      <Backdrop />
      {!still && <Words size={tiny ? 12 : 22} bold style={{ textAlign: 'center' }}>{others || state.soundOnly ? 'Sound only' : 'Waiting for participants'}</Words>}
      {!tiny && !still && <Words faint style={{ textAlign: 'center' }}>{!others ? 'Only you are here' : state.soundOnly ? 'Pictures come back when the connection is better' : state.link360 === 'connected' ? "The 360 camera's video is off" : 'Nobody is sharing a camera'}</Words>}
    </View>
  );
}

/** Black and still, which saves most of what a call costs. Two taps wake it; the microphone stays in reach. */
function Dark({ call }: { call: Call }) {
  const { talking } = useStore(call);
  const edges = useSafeAreaInsets();
  const last = useRef(0);
  const tap = () => { const now = Date.now(); if (now - last.current < 400) call.setDark(false); last.current = now; };
  return (
    <Pressable accessibilityLabel="Dark screen. Tap twice to wake it." onPress={tap} style={{ flex: 1, backgroundColor: '#000', alignItems: 'center', justifyContent: 'flex-end', paddingBottom: edges.bottom + 24, gap: 14 }}>
      <StatusBar hidden />
      <Words size={12} style={{ color: '#555' }}>Tap twice to wake the screen</Words>
      <RoundButton icon={talking ? 'mic' : 'micOff'} label={talking ? 'Stop talking' : 'Talk'} fill="#222" onPress={() => void call.toggleTalking()} />
    </Pressable>
  );
}

/** The only other picture floats over the large one and can be dragged. */
function Floating({ top, right, children }: { top: number; right: number; children: React.ReactNode }) {
  const at = useRef(new Animated.ValueXY()).current;
  const fingers = useMemo(() => PanResponder.create({
    onMoveShouldSetPanResponder: (_, { dx, dy }) => Math.hypot(dx, dy) > 8,
    onPanResponderGrant: () => at.extractOffset(),
    onPanResponderMove: Animated.event([null, { dx: at.x, dy: at.y }], { useNativeDriver: false }),
    onPanResponderRelease: () => at.flattenOffset(),
  }), [at]);
  return <Animated.View {...fingers.panHandlers} style={{ position: 'absolute', top, right, transform: at.getTranslateTransform() }}>{children}</Animated.View>;
}

/** Someone's picture, or the first letter of their name on their place's colour. The edge turns amber or red when they arrive badly. */
function PersonTile({ person }: { person: Person }) {
  const edge = person.quality === 'good' ? undefined : person.quality === 'poor' ? colors.end : colors.weak;
  const letter = person.name.trim().slice(0, 1).toUpperCase();
  return (
    <View testID={`tile${person.place}`} style={{ flex: 1, backgroundColor: person.seen ? undefined : colorOf(person.place), alignItems: 'center', justifyContent: 'center' }}>
      {person.seen ? <RoundVideo url={person.stream.toURL()} frame={edge} /> : letter ? <Words size={40} bold>{letter}</Words> : <Icon name="person" size={48} />}
      <Words size={12} bold lines={1} style={styles.name}>{person.name || `Place ${person.place}`}</Words>
      {edge && !person.seen && <View pointerEvents="none" style={[StyleSheet.absoluteFill, { borderWidth: 3, borderRadius: 16, borderColor: edge }]} />}
    </View>
  );
}

const styles = StyleSheet.create({ name: { position: 'absolute', left: 10, right: 10, bottom: 8, textShadowColor: '#000', textShadowRadius: 4 }, small: { position: 'absolute', right: 20, width: 120, height: 150, borderRadius: 18, overflow: 'hidden', borderWidth: 2, borderColor: colors.go, backgroundColor: '#000' } });

/** Who says where the 360 view looks: a room's call, or a phone on its own (DirectScreen). */
export type Looking = Pick<Call, 'server' | 'aim' | 'drag' | 'pinch' | 'view' | 'touching' | 'screen' | 'glance' | 'findPeople'>;

/** The 360 view with its fingers: one turns it, two zoom. Where it looks is worked out here, for both phones. */
export function Around({ call, around, sharp, top, main, onTouch }: Pick<Call['state'], 'sharp'> & { around: NonNullable<Call['state']['around']>; call: Looking; top: number; /** Fills the screen, and takes fingers. */ main: boolean; onTouch: () => void }) {
  const view = useRef<PanoViewRef>(null);
  const [last, setLast] = useState<Numbers | null>(null);
  const [aim, setAim] = useState('');

  useEffect(() => {
    let frame = 0;
    let shown = 0;
    const next = (now: number) => {
      const { yaw, pitch, tanV } = call.aim();
      void view.current?.look(yaw, pitch, tanV).catch(() => {});
      if (now - shown > 250) { shown = now; setAim(`yaw ${yaw.toFixed(3)} pitch ${pitch.toFixed(3)} fov ${((Math.atan(tanV) * 360) / Math.PI).toFixed(1)}`); }
      frame = requestAnimationFrame(next);
    };
    frame = requestAnimationFrame(next);
    call.glance = async (across, down) => (await view.current?.smallPicture(across, down)) ?? new Uint8Array();
    call.findPeople = async ({ yaw, pitch }) => (await view.current?.people(yaw, pitch)) ?? [];
    return () => { cancelAnimationFrame(frame); call.glance = call.findPeople = null; };
  }, [call]);

  const fingers = useMemo(() => {
    let before = { x: 0, y: 0, apart: 0, count: 0 };
    const where = ({ nativeEvent: { touches } }: GestureResponderEvent) => {
      const [a, b] = touches;
      return { x: a?.pageX ?? 0, y: a?.pageY ?? 0, apart: b ? Math.hypot(a.pageX - b.pageX, a.pageY - b.pageY) : 0, count: touches.length };
    };
    const done = () => { call.touching = false; };
    return PanResponder.create({
      onStartShouldSetPanResponder: () => true,
      onPanResponderGrant: (event) => { onTouch(); call.touching = true; before = where(event); },
      onPanResponderMove: (event) => {
        const now = where(event);
        if (now.count === before.count) {
          if (now.count === 1) { call.drag(now.x - before.x, now.y - before.y); if (now.x !== before.x || now.y !== before.y) app.lookedAround(); }
          else if (now.count > 1 && before.apart > 0) call.pinch(now.apart / before.apart);
        }
        before = now;
      },
      onPanResponderRelease: done,
      onPanResponderTerminate: done,
    });
  }, [call]); // eslint-disable-line react-hooks/exhaustive-deps

  return (
    <View testID="around" style={StyleSheet.absoluteFill} {...(main ? fingers.panHandlers : {})}
      onLayout={({ nativeEvent: { layout } }) => { if (main) call.screen = { width: layout.width, height: layout.height }; }}>
      <PanoView ref={view} around={around} sharp={sharp} onNumbers={({ nativeEvent }) => setLast(nativeEvent)} pointerEvents="none" style={{ flex: 1 }} />
      {/* For the test on the test phones, which reads where the view looks. */}
      {isTest(call) && main && <View pointerEvents="none" style={{ position: 'absolute', top: top + 84, left: 10 }}>
        <Words id="aim" size={11}>{aim}</Words>
        <Words id="numbers" size={11}>{last ? `${last.width}x${last.height}, ${last.arrived.toFixed(0)} frames/s in, ${last.drawn.toFixed(0)} drawn, sharp ${last.sharp ? 'on' : 'off'}` : 'no picture yet'}</Words>
      </View>}
    </View>
  );
}
