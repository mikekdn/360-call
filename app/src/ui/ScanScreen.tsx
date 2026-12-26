import { CameraView, useCameraPermissions } from 'expo-camera';
import { useEffect, useRef, useState } from 'react';
import { StyleSheet, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { RoundButton, Words } from './look';

/** Points the camera at a code. [read] says what is wrong with one that is not meant, or '' once it is taken. */
export function ScanScreen({ hint, read, onBack }: { hint: string; read: (text: string) => string; onBack: () => void }) {
  const [allowed, ask] = useCameraPermissions();
  const [words, setWords] = useState(hint);
  const done = useRef(false);
  useEffect(() => { if (allowed && !allowed.granted) void ask().then((now) => { if (!now.granted) setWords('The camera is not allowed. Change it in the settings.'); }); }, [allowed?.granted]); // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <View style={{ flex: 1, backgroundColor: '#000' }}>
      {allowed?.granted && <CameraView style={StyleSheet.absoluteFill} facing="back" barcodeScannerSettings={{ barcodeTypes: ['qr'] }}
        onBarcodeScanned={({ data }) => { if (done.current) return; const wrong = read(data); if (wrong) setWords(wrong); else done.current = true; }} />}
      <SafeAreaView style={{ flex: 1, justifyContent: 'space-between', padding: 12 }}>
        <RoundButton icon="back" label="Back" size={44} onPress={onBack} />
        <Words style={{ textAlign: 'center', alignSelf: 'center', borderRadius: 18, overflow: 'hidden', paddingHorizontal: 16, paddingVertical: 10, marginBottom: 40, backgroundColor: 'rgba(0, 0, 0, 0.6)' }}>{words}</Words>
      </SafeAreaView>
    </View>
  );
}
