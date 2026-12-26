import { useEffect, useMemo, useRef, useState } from 'react';
import { PanResponder, StyleSheet, View, type GestureResponderEvent } from 'react-native';

import { opens } from '../core/childLock';
import { Words } from './look';

const HOLD_MS = 2000;

/** Child lock: the call goes on, and touches and the back button do nothing until two opposite corners are held together. */
export function ChildLock({ onOpen }: { onOpen: () => void }) {
  const [hint, setHint] = useState(1);
  const size = useRef({ width: 0, height: 0 });
  useEffect(() => { const gone = setTimeout(() => setHint(0), 4000); return () => clearTimeout(gone); }, [hint]);

  const fingers = useMemo(() => {
    let holding: ReturnType<typeof setTimeout> | null = null;
    const look = ({ nativeEvent: { touches } }: GestureResponderEvent) => {
      const held = opens(touches.map(({ pageX, pageY }) => ({ x: pageX, y: pageY })), size.current);
      if (held && !holding) holding = setTimeout(onOpen, HOLD_MS);
      else if (!held && holding) { clearTimeout(holding); holding = null; }
    };
    return PanResponder.create({
      onStartShouldSetPanResponderCapture: () => true,
      onMoveShouldSetPanResponderCapture: () => true,
      onPanResponderTerminationRequest: () => false,
      onPanResponderGrant: (event) => { setHint((n) => n + 1); look(event); },
      onPanResponderStart: look, onPanResponderMove: look, onPanResponderEnd: look, onPanResponderRelease: look, onPanResponderTerminate: look,
    });
  }, [onOpen]);

  return (
    <View testID="childLock" accessibilityLabel="Child lock is on" {...fingers.panHandlers} onLayout={({ nativeEvent: { layout } }) => { size.current = layout; }}
      style={[StyleSheet.absoluteFill, { alignItems: 'center', justifyContent: 'center' }]}>
      {hint > 0 && <View pointerEvents="none" style={{ borderRadius: 18, padding: 16, marginHorizontal: 30, backgroundColor: 'rgba(0, 0, 0, 0.7)' }}>
        <Words style={{ textAlign: 'center' }}>Locked. To unlock, hold two opposite corners of the screen together for two seconds.</Words></View>}
    </View>
  );
}
