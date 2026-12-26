import { LinearGradient } from 'expo-linear-gradient';
import { useRef, type ReactNode } from 'react';
import { Pressable, StyleSheet, Text, TextInput, View, type StyleProp, type TextInputProps, type ViewStyle } from 'react-native';
import Svg, { Defs, Path, RadialGradient, Rect, Stop } from 'react-native-svg';

import { ICONS, LIKE_PATHS, type IconName } from './icons';

/** Colours and shapes of the web page. */
export const colors = {
  back: '#10142B', faint: 'rgba(255, 255, 255, 0.65)', glass: 'rgba(255, 255, 255, 0.15)', blue: '#0A84FF', go: '#34C759', join: '#31A24C', live: '#1F7A37',
  end: '#F02849', problem: '#FF9C94', weak: '#F5B83D', line: 'rgba(255, 255, 255, 0.2)',
};
/** The colour of a person's tile goes with their place, so everyone in the call sees the same ones. */
const PLACE_COLORS = ['#0A84FF', '#30A46C', '#E5484D', '#F08C00', '#8E4EC6', '#12A594'];
export const colorOf = (place: number) => PLACE_COLORS[Math.max(0, place - 1) % PLACE_COLORS.length];

/** The soft backdrop behind the list of rooms and an empty call. */
export const Backdrop = () => (
  <Svg pointerEvents="none" style={StyleSheet.absoluteFill} width="100%" height="100%">
    <Defs>
      <RadialGradient id="a" cx="90%" cy="90%" r="70%"><Stop offset="0" stopColor="#7B2FF7" /><Stop offset="1" stopColor="#7B2FF7" stopOpacity="0" /></RadialGradient>
      <RadialGradient id="b" cx="20%" cy="10%" r="70%"><Stop offset="0" stopColor="#3B4CCA" /><Stop offset="1" stopColor="#3B4CCA" stopOpacity="0" /></RadialGradient>
    </Defs>
    <Rect width="100%" height="100%" fill={colors.back} /><Rect width="100%" height="100%" fill="url(#a)" /><Rect width="100%" height="100%" fill="url(#b)" />
  </Svg>
);

/** Deep navy running to purple, behind the cards and the chat. */
export const Panel = ({ children, style }: { children: ReactNode; style?: StyleProp<ViewStyle> }) => (
  <LinearGradient colors={['#202A63F5', '#2A1B5CF5']} start={{ x: 0, y: 0 }} end={{ x: 1, y: 1 }} style={[styles.panel, style]}>{children}</LinearGradient>
);

export const Icon = ({ name, size = 24, color = '#fff' }: { name: IconName; size?: number; color?: string }) => (
  <Svg width={size} height={size} viewBox="0 0 24 24" pointerEvents="none"><Path d={ICONS[name]} fill={color} /></Svg>
);

/** The page's own like, or for a reaction with a face the phone's emoji. */
export function Like({ like, size = 24 }: { like: string; size?: number }) {
  const path = like === '❤️' ? LIKE_PATHS.heart : like === '💔' ? LIKE_PATHS.broken : like === '👍' || like === '👎' ? LIKE_PATHS.thumb : null;
  if (!path) return <Text style={{ fontSize: size * 0.85, lineHeight: size * 1.15 }}>{like}</Text>;
  const color = path === LIKE_PATHS.thumb ? '#3F5FFF' : '#FF3B6B';
  return (
    <Svg width={size} height={size} viewBox="-1 -1 26 26" pointerEvents="none" style={like === '👎' ? { transform: [{ scaleY: -1 }] } : undefined}>
      <Path d={path} fill={color} stroke={color} strokeWidth={1.3} strokeLinejoin="round" />
    </Svg>
  );
}

type Press = { id?: string; onPress: () => void };

/** A round button: a picture on a translucent disc, white with a dark picture when what it does is switched off. */
export function RoundButton({ id, icon, label, onPress, size = 52, off, fill, badge = 0, style }: Press & { icon: IconName; label: string; size?: number; off?: boolean; fill?: string; badge?: number; style?: StyleProp<ViewStyle> }) {
  return (
    <Pressable testID={id} accessibilityRole="button" accessibilityLabel={label} onPress={onPress} hitSlop={4}
      style={({ pressed }) => [styles.middle, { width: size, height: size, borderRadius: size / 2, backgroundColor: off ? '#fff' : fill ?? 'rgba(255, 255, 255, 0.3)', opacity: pressed ? 0.7 : 1 }, style]}>
      <Icon name={icon} size={size * 0.47} color={off ? '#111' : '#fff'} />
      {badge > 0 && <View style={styles.badge}><Text style={{ color: '#fff', fontSize: 12 }}>{badge > 99 ? '99+' : badge}</Text></View>}
    </Pressable>
  );
}

/** A wide rounded button with words. */
export function Pill({ id, label, onPress, tint = colors.glass, bold, disabled, left, children, style }: Press & { label: string; tint?: string; bold?: boolean; disabled?: boolean; left?: boolean; children?: ReactNode; style?: StyleProp<ViewStyle> }) {
  return (
    <Pressable testID={id} accessibilityRole="button" accessibilityLabel={label} onPress={onPress} disabled={disabled}
      style={({ pressed }) => [styles.pill, { backgroundColor: tint, opacity: disabled ? 0.4 : pressed ? 0.7 : 1, justifyContent: left ? 'flex-start' : 'center' }, style]}>
      {children ?? <Text numberOfLines={2} style={{ color: '#fff', fontSize: 16, fontWeight: bold ? '600' : '400', textAlign: left ? 'left' : 'center' }}>{label}</Text>}
    </Pressable>
  );
}

/** A box to type in. A tap beside the words goes in too. */
export function Field(props: TextInputProps) {
  const box = useRef<TextInput>(null);
  return <TextInput ref={box} placeholderTextColor="rgba(255, 255, 255, 0.6)" autoCapitalize="none" autoCorrect={false} accessibilityLabel={props.placeholder} {...props} style={[styles.field, props.style]} />;
}

export const Words = ({ children, faint, id, size = 15, bold, style, lines }: { children: ReactNode; faint?: boolean; id?: string; size?: number; bold?: boolean; style?: object; lines?: number }) => (
  <Text testID={id} numberOfLines={lines} style={[{ color: faint ? colors.faint : '#fff', fontSize: size, fontWeight: bold ? '700' : '400' }, style]}>{children}</Text>
);

const styles = StyleSheet.create({
  middle: { alignItems: 'center', justifyContent: 'center' },
  panel: { borderRadius: 28, borderWidth: 1, borderColor: colors.line, overflow: 'hidden' },
  badge: { position: 'absolute', top: -3, right: -3, minWidth: 18, height: 18, borderRadius: 9, paddingHorizontal: 5, backgroundColor: '#FF3B30', alignItems: 'center', justifyContent: 'center' },
  pill: { minHeight: 48, borderRadius: 24, paddingHorizontal: 20, paddingVertical: 8, flexDirection: 'row', alignItems: 'center' },
  field: { minHeight: 48, borderRadius: 24, paddingHorizontal: 18, paddingVertical: 10, backgroundColor: colors.glass, color: '#fff', fontSize: 16 },
});
