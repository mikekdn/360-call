import { create } from 'qrcode';
import { useMemo } from 'react';
import { View } from 'react-native';
import Svg, { Path } from 'react-native-svg';

/** A QR code, black on white with the quiet edge that cameras need. */
export function QrCode({ text, size }: { text: string; size: number }) {
  const { count, path } = useMemo(() => {
    const { modules } = create(text, { errorCorrectionLevel: 'M' });
    let path = '';
    for (let y = 0; y < modules.size; y++) for (let x = 0; x < modules.size; x++) if (modules.get(y, x)) path += `M${x} ${y}h1v1h-1z`;
    return { count: modules.size, path };
  }, [text]);
  return (
    <View accessibilityLabel="QR code to join this call" style={{ backgroundColor: '#fff', borderRadius: 20, padding: 16 }}>
      <Svg width={size} height={size} viewBox={`0 0 ${count} ${count}`}><Path d={path} fill="#000" /></Svg>
    </View>
  );
}
