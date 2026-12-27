import { useEffect, useState } from 'react';
import { AppState, View } from 'react-native';
import { StatusBar } from 'expo-status-bar';
import { SafeAreaProvider } from 'react-native-safe-area-context';

import { app } from './src/app/app';
import { listener } from './src/app/listener';
import { lookLater } from './src/app/later';
import { notices } from './src/app/notices';
import { startUpdates } from './src/app/updates';
import { useStore } from './src/core/store';
import { CardLayer } from './src/ui/CardLayer';
import { DirectScreen } from './src/ui/DirectScreen';
import { sendCrash } from './src/ui/logFile';
import { LogScreen } from './src/ui/LogScreen';
import { Backdrop } from './src/ui/look';
import { RoomScreen } from './src/ui/RoomScreen';
import { RoomsScreen } from './src/ui/RoomsScreen';
import { ScanScreen } from './src/ui/ScanScreen';

export default function App() {
  const { ready, open, rooms, direct, scanning } = useStore(app);
  const [showLog, setShowLog] = useState(false);
  useEffect(() => {
    void app.readyOnce().then(() => { listener.start(); void lookLater(); });
    void notices.start();
    startUpdates();
    const watch = AppState.addEventListener('change', (now) => { if (now === 'active') { notices.clear(); if (!app.state.open) void app.refresh(); } });
    return () => watch.remove();
  }, []);
  // A crash is told to the server of the first room there is.
  const known = rooms.length > 0;
  useEffect(() => { if (ready && known) void sendCrash(app.client(app.state.rooms[0])); }, [ready, known]);

  return (
    <SafeAreaProvider>
      <StatusBar style="light" />
      <View style={{ flex: 1, backgroundColor: '#10142B' }}>
        <Backdrop />
        {!ready ? null : direct ? <DirectScreen call={direct} onEnd={app.endDirect} /> : scanning ? <ScanScreen hint="Point at the code on the hosting phone" read={app.scanned} onBack={() => app.set({ scanning: false })} /> : showLog ? <LogScreen onClose={() => setShowLog(false)} /> : open ? <RoomScreen key={open.id} room={open} /> : <RoomsScreen onLog={() => setShowLog(true)} />}
        <CardLayer />
      </View>
    </SafeAreaProvider>
  );
}
