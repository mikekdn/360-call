import { getRecordingPermissionsAsync, requestRecordingPermissionsAsync } from 'expo-audio';
import * as ImagePicker from 'expo-image-picker';
import * as Notifications from 'expo-notifications';
import { useEffect, useState } from 'react';
import { AppState, Image, KeyboardAvoidingView, Linking, Pressable, ScrollView, StyleSheet, View } from 'react-native';

import { app } from '../app/app';
import { running } from '../app/updates';
import { readServer, shownServer } from '../core/address';
import { useStore } from '../core/store';
import { AdminPage } from './AdminPage';
import { colors, Field, Icon, Panel, Pill, Words } from './look';
import { appVersion } from './logFile';

type Allowed = { granted: boolean; canAskAgain: boolean; status?: string };
const PERMISSIONS: { name: string; why: string; look: () => Promise<Allowed>; ask: () => Promise<Allowed> }[] = [
  { name: 'Microphone', why: 'to talk in a call and record voice messages', look: getRecordingPermissionsAsync, ask: requestRecordingPermissionsAsync },
  { name: 'Camera', why: 'to share your camera and send photos', look: ImagePicker.getCameraPermissionsAsync, ask: ImagePicker.requestCameraPermissionsAsync },
  { name: 'Notifications', why: 'to tell you about calls and messages', look: Notifications.getPermissionsAsync, ask: Notifications.requestPermissionsAsync },
];

/** This person's name and picture, the server, what the phone allows, the log, and for admins the server's accounts. */
export function Settings({ onClose, onLog }: { onClose: () => void; onLog: () => void }) {
  const { name, server, face, account, managed, waiting } = useStore(app);
  const [typed, setTyped] = useState({ name, server });
  const [note, setNote] = useState('');
  const [admin, setAdmin] = useState(false);
  const [allowed, setAllowed] = useState<(Allowed | null)[]>([]);
  const look = () => void Promise.all(PERMISSIONS.map((one) => one.look().catch(() => null))).then(setAllowed);
  useEffect(() => { look(); const watch = AppState.addEventListener('change', (now) => { if (now === 'active') look(); }); return () => watch.remove(); }, []);

  const keep = () => { app.rename(typed.name.trim()); app.keepServer(typed.server); };
  const close = () => { keep(); onClose(); };
  const pickFace = async () => {
    const picked = await ImagePicker.launchImageLibraryAsync({ mediaTypes: ['images'], allowsEditing: true, aspect: [1, 1] }).catch(() => null);
    const uri = picked?.assets?.[0]?.uri;
    if (uri) setNote(await app.setFace(uri) ? 'Your picture is set. Others see it beside your messages.' : 'That picture could not be used.');
  };
  // Asked once by the phone. After that the answer is changed only in the phone's own settings.
  const press = async (at: number) => {
    const now = allowed[at];
    if (now && !now.granted && now.canAskAgain) { await PERMISSIONS[at].ask().catch(() => {}); look(); } else { keep(); void Linking.openSettings(); }
  };

  return (
    <View style={StyleSheet.absoluteFill}>
      <Pressable accessibilityLabel="Close the settings" style={[StyleSheet.absoluteFill, { backgroundColor: 'rgba(0, 0, 0, 0.45)' }]} onPress={close} />
      <KeyboardAvoidingView behavior="padding" pointerEvents="box-none" style={{ flex: 1, padding: 12, paddingTop: 60 }}>
        <Panel style={[{ width: '100%', maxWidth: 520, maxHeight: '100%', alignSelf: 'center' }, admin && { flex: 1 }]}>
          {!!managed && (
            <View style={{ flexDirection: 'row', gap: 8, padding: 16, paddingBottom: 0 }}>
              <Pill label="Settings" style={{ flex: 1 }} tint={admin ? colors.glass : colors.blue} onPress={() => setAdmin(false)} />
              <Pill id="admin" label={waiting ? `Admin · ${waiting} to approve` : 'Admin'} style={{ flex: 1 }} tint={admin ? colors.blue : colors.glass} onPress={() => { keep(); setAdmin(true); }} />
            </View>
          )}
          {admin && managed ? <View style={{ flex: 1, padding: 16, gap: 10 }}><AdminPage server={managed} /><Pill label="Done" bold tint={colors.go} onPress={close} /></View> : (
            <ScrollView keyboardShouldPersistTaps="handled" style={{ flexGrow: 0 }} contentContainerStyle={{ padding: 20, gap: 10 }}>
              <Words size={20} bold>Settings</Words>
              <View style={{ flexDirection: 'row', gap: 12, alignItems: 'center' }}>
                <Pressable accessibilityRole="button" accessibilityLabel="Your picture. Tap to choose one." onPress={() => void pickFace()}
                  style={{ width: 80, height: 80, borderRadius: 40, overflow: 'hidden', backgroundColor: 'rgba(255, 255, 255, 0.3)', alignItems: 'center', justifyContent: 'center' }}>
                  {face ? <Image source={{ uri: face }} style={{ width: 80, height: 80 }} /> : <Icon name="person" size={44} />}
                </Pressable>
                <Field testID="myName" placeholder="Your name" autoCapitalize="words" maxLength={40} style={{ flex: 1 }} value={typed.name} onChangeText={(text) => setTyped({ ...typed, name: text })} />
              </View>
              <Field placeholder="Server, such as call.example.org" keyboardType="url" value={typed.server} onChangeText={(text) => setTyped({ ...typed, server: text })} />
              {typed.server && !readServer(typed.server) ? <Words style={{ color: colors.problem }}>That is not a server's address, so the one before is kept.</Words>
                : <Words faint size={13}>Used when you join a room by its name. Rooms already on your list stay on their own server.</Words>}
              {!!note && <Words>{note}</Words>}
              <Words faint size={13}>Permissions</Words>
              {PERMISSIONS.map((one, at) => (
                <Pill key={one.name} label={one.name} onPress={() => void press(at)}>
                  <View style={{ flex: 1 }}><Words>{one.name}</Words><Words faint size={12}>{one.why}</Words></View>
                  <Words size={14} style={{ color: allowed[at]?.granted ? '#5CD67A' : allowed[at]?.canAskAgain === false ? colors.problem : colors.faint }}>{allowed[at]?.granted ? 'Allowed' : allowed[at]?.canAskAgain === false ? 'Not allowed' : 'Not asked yet'}</Words>
                </Pill>
              ))}
              {!!account && <Words faint size={13}>{`Signed in as ${account.name} on ${shownServer(account.server)}`}</Words>}
              {!!account && <Pill id="signOut" label="Sign out" bold tint={colors.end} onPress={app.signOut} />}
              <Pill id="log" label="Log, to send when something goes wrong" onPress={() => { close(); onLog(); }} />
              <Pill id="done" label="Done" bold tint={colors.go} onPress={close} />
              <Words faint size={12} style={{ textAlign: 'center' }}>{`360 Call ${appVersion}, ${running}`}</Words>
            </ScrollView>
          )}
        </Panel>
      </KeyboardAvoidingView>
    </View>
  );
}
