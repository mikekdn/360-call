import { useEffect, useRef } from 'react';
import { AppState, Platform, StyleSheet, View } from 'react-native';
import { RTCView } from 'react-native-webrtc';

import { PanoView, type PanoViewRef } from '../../modules/pano-view';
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
 * cover the rest there. The app cannot switch to it at that moment: React Native puts nothing new on
 * the screen while the app is not in front, which is what it counts as then. Only sizes are still
 * worked out again. So the picture is always there, a dot in the screen's corner, and the sizes
 * alone make it fill the window: the spacer leaves it no room in its row until the row is too narrow
 * for both. Then the picture gets a row to itself, above the spacer's.
 */
export function WindowPicture({ call, big, person }: { call: Call; big: Big; person?: Person }) {
  if (Platform.OS !== 'android') return null;
  const { state } = call;
  const flat = person?.seen ? person.stream : null;
  return (
    <View pointerEvents="none" collapsable={false} importantForAccessibility="no-hide-descendants" style={styles.rows}>
      <View collapsable={false} style={styles.spacer} />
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
