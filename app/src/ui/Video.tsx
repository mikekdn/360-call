import { useEffect, useRef, useState } from 'react';
import { AppState, Platform, StyleSheet, View } from 'react-native';
import { RTCView } from 'react-native-webrtc';

import { onSmallWindow, PanoView, type PanoViewRef } from '../../modules/pano-view';
import type { Big, Call, Person } from '../call/call';

/** How wide the frame has to be for a corner to lie under a curve of [ROUND]: 0.3 times that. */
const ROUND = 16;
const FRAME = 5;

/**
 * Someone's video with round corners, filling the box it is in. Android shows a video on a surface
 * of its own behind the app's window, which no round box cuts: over another video its corners
 * stay square. So there it lies inside a frame that the window draws, round outside and inside.
 */
export function RoundVideo({ id, url, mirror, frame }: { id?: string; url: string; mirror?: boolean; /** Its colour, if it is to be seen on every phone. */ frame?: string }) {
  if (Platform.OS !== 'android') {
    return <><RTCView testID={id} streamURL={url} mirror={mirror} zOrder={1} objectFit="cover" style={StyleSheet.absoluteFill} />
      {!!frame && <View pointerEvents="none" style={[StyleSheet.absoluteFill, { borderWidth: 3, borderRadius: ROUND, borderColor: frame }]} />}</>;
  }
  return (
    <View style={[StyleSheet.absoluteFill, { borderRadius: ROUND, backgroundColor: frame ?? DARK }]}>
      <RTCView testID={id} streamURL={url} mirror={mirror} zOrder={1} objectFit="cover" style={{ position: 'absolute', top: FRAME, left: FRAME, right: FRAME, bottom: FRAME }} />
      <View pointerEvents="none" style={[StyleSheet.absoluteFill, { borderWidth: FRAME, borderRadius: ROUND, borderColor: frame ?? DARK }]} />
    </View>
  );
}
const DARK = '#0B0F1E';

/** The app's window is this wide or wider on every phone, and narrower as the small window over other apps. */
const NARROWEST = 300;
/** (A video wants some size, or its surface comes and goes. The 360 picture is happy with none.) */
const DOT = 2;

/**
 * Android's small window over other apps is the whole app made small, so the call's picture has to
 * cover the rest there. It is always there, as a dot in the screen's corner, and the sizes alone make
 * it fill a narrow window: the spacer leaves it no room in its row until the row is too narrow for
 * both, and then the picture gets a row to itself, above the spacer's. So it is right from the first
 * moment, before the app hears of the window. Once it has, that settles it, also for a wide window.
 */
export function WindowPicture({ call, big, person }: { call: Call; big: Big; person?: Person }) {
  const { state } = call;
  const [open, setOpen] = useState(false);
  useEffect(() => { const hearing = Platform.OS === 'android' ? onSmallWindow(setOpen) : null; return () => hearing?.remove(); }, []);
  const flat = person?.seen ? person.stream : null;
  if (Platform.OS !== 'android') return null;
  return (
    <View pointerEvents="none" collapsable={false} importantForAccessibility="no-hide-descendants" style={styles.rows}>
      <View collapsable={false} style={[styles.spacer, open && { flexBasis: '100%' }]} />
      {big === 'around' && state.around ? <View collapsable={false} style={[styles.picture, { overflow: 'hidden', backgroundColor: '#000' }]}><StillAround call={call} /></View>
        : flat && <RTCView streamURL={flat.toURL()} zOrder={2} objectFit="cover" style={[styles.picture, { minWidth: DOT }]} />}
    </View>
  );
}

/** The 360 picture as the view was last turned. */
function StillAround({ call }: { call: Call }) {
  const view = useRef<PanoViewRef>(null);
  useEffect(() => {
    const look = () => { const { yaw, pitch, tanV } = call.aim(); void view.current?.look(yaw, pitch, tanV).catch(() => {}); };
    const often = setInterval(look, 500);
    const left = AppState.addEventListener('change', look);
    return () => { clearInterval(often); left.remove(); };
  }, [call]);
  return <PanoView ref={view} around={call.state.around} sharp={null} pointerEvents="none" style={{ flex: 1 }} />;
}

const styles = StyleSheet.create({
  rows: { position: 'absolute', top: 0, left: 0, right: 0, flexDirection: 'row', flexWrap: 'wrap-reverse', alignItems: 'flex-start' },
  spacer: { flexBasis: NARROWEST - DOT, flexGrow: 1e6, flexShrink: 0, height: 0 },
  // (The window is 3 to 4. A hair taller, so that rounding leaves no gap.)
  picture: { flexBasis: 0, flexGrow: 1, flexShrink: 0, aspectRatio: 0.745 },
});
