import { useState } from 'react';
import { FlatList, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { log } from '../core/log';
import { shareLog } from './logFile';
import { colors, Pill, Words } from './look';

/** What the app did, newest first, to read here or to send to someone who can help. */
export function LogScreen({ onClose }: { onClose: () => void }) {
  const [lines] = useState(() => log.text().split('\n').reverse());
  return (
    <SafeAreaView style={{ flex: 1, backgroundColor: colors.back }}>
      <View style={{ flexDirection: 'row', alignItems: 'center', gap: 8, padding: 10 }}>
        <Pill id="closeLog" label="Back" onPress={onClose} />
        <Text style={{ flex: 1, color: '#fff', fontSize: 20, fontWeight: '700' }}>Log</Text>
        <Pill id="shareLog" label="Share" tint={colors.blue} onPress={() => void shareLog().catch(() => {})} />
      </View>
      <View style={{ paddingHorizontal: 14, paddingBottom: 6 }}><Words faint>No passwords, messages, names, pictures or addresses are in it.</Words></View>
      <FlatList testID="log" data={lines} keyExtractor={(_, index) => String(index)} contentContainerStyle={{ padding: 14, gap: 4 }}
        renderItem={({ item }) => <Text style={{ color: '#fff', fontSize: 12 }}>{item}</Text>} />
    </SafeAreaView>
  );
}
