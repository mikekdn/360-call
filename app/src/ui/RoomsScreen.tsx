import { useEffect, useState } from 'react';
import { BackHandler, KeyboardAvoidingView, Pressable, RefreshControl, ScrollView, StyleSheet, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { app } from '../app/app';
import { cards } from '../app/cards';
import { idOf, type SavedRoom } from '../app/kept';
import { restartToUpdate, useWaitingUpdate } from '../app/updates';
import { readServer, shownServer } from '../core/address';
import { onlineLine } from '../core/online';
import { useStore } from '../core/store';
import { AdminPage } from './AdminPage';
import { colors, Field, Logo, Panel, Pill, RoundButton, Words } from './look';
import { Settings } from './Settings';

/** The rooms this phone has joined. */
export function RoomsScreen({ onLog }: { onLog: () => void }) {
  const { rooms, news, account, managed, waiting, serverRooms } = useStore(app);
  const update = useWaitingUpdate();
  const [settings, setSettings] = useState(false);
  const [managing, setManaging] = useState<SavedRoom | null>(null);
  const [asking, setAsking] = useState(false);
  const [otherWays, setOtherWays] = useState(false);
  useEffect(() => { void app.refresh(); const again = setInterval(() => void app.refresh(), 20_000); return () => clearInterval(again); }, []);
  const refresh = () => { setAsking(true); void app.refresh().finally(() => setAsking(false)); };
  const others = serverRooms.filter((one) => managed && !app.room(idOf({ server: managed, name: one.name })));

  /** Nothing to list yet: the app says what it is, and asks for the invite. */
  const first = !account && !rooms.length && !managed;

  const showOptions = (room: SavedRoom) => cards.show({ title: room.title, choices: [
    { label: room.notify ? 'Turn notices off for this room' : 'Turn notices on for this room', press: () => { app.update(idOf(room), { notify: !room.notify }); cards.close(); } },
    ...(managed === room.server ? [{ label: 'Manage room', press: () => { cards.close(); setManaging(room); } }] : []),
    { label: 'Leave room', style: 'danger' as const, press: () => cards.show({ title: `Leave ${room.title}?`, text: 'It goes from the list on this phone only. You need its link or password to come back.', choices: [
      { label: 'Leave room', style: 'danger', press: () => { cards.close(); app.forget(room); } }, { label: 'Stay', press: () => cards.close() }] }) },
    { label: 'Cancel', press: () => cards.close() },
  ] });

  return (
    <SafeAreaView style={{ flex: 1 }}>
      <View style={{ flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', gap: 8, padding: 12 }}>
        <RoundButton id="settings" icon="tune" label={managed && waiting ? `Settings. ${waiting} waiting to be approved` : 'Settings'} badge={managed ? waiting : 0} size={44} onPress={() => setSettings(true)} />
        <ServerSign />
        {first ? <View style={{ width: 44 }} /> : <RoundButton id="add" icon="add" label="Join a room" size={44} onPress={app.showAdd} />}
      </View>
      <KeyboardAvoidingView behavior="padding" style={{ flex: 1 }}>
        <ScrollView keyboardShouldPersistTaps="handled" refreshControl={<RefreshControl refreshing={asking} onRefresh={refresh} tintColor="#fff" />}
          contentContainerStyle={{ paddingHorizontal: 16, paddingBottom: 24, gap: 8, width: '100%', maxWidth: 552, alignSelf: 'center', ...(first ? { flexGrow: 1 } : {}) }}>
          {update && <Pill id="update" label="A new version is ready. Tap to restart the app." tint={colors.blue} onPress={() => void restartToUpdate()} />}
          {first ? <First onOther={() => setOtherWays(true)} /> : <>
            <Words id="rooms" size={24} bold style={{ padding: 6 }}>Rooms</Words>
            {!rooms.length && <Words faint style={{ paddingHorizontal: 6 }}>{account ? 'No rooms have been set for this account yet.' : 'No rooms yet.'}</Words>}
            {rooms.map((room, at) => <Row key={idOf(room)} at={at} room={room} news={news[idOf(room)]} onMore={() => showOptions(room)} />)}
            {!!others.length && <Words faint size={13} style={{ padding: 6 }}>Also on this server</Words>}
            {others.map((one) => <Pill key={one.name} left label={one.title ?? one.name} onPress={() => void app.add({ server: managed!, name: one.name }, one.title ?? one.name, one.password ?? '')} />)}
            {!!managed && <Pill id="create" label="Create a room" onPress={app.askNewRoom} style={{ marginTop: 8 }} />}
            <PhoneToPhone />
            {!account && <WithAccount onOther={() => setOtherWays(true)} />}
          </>}
        </ScrollView>
      </KeyboardAvoidingView>
      {otherWays && !account && <OtherWays onClose={() => setOtherWays(false)} />}
      {settings && <Settings onClose={() => { setSettings(false); void app.refresh(); }} onLog={onLog} />}
      {managing && (
        <View style={[StyleSheet.absoluteFill, { backgroundColor: 'rgba(0, 0, 0, 0.45)', padding: 12, paddingVertical: 60 }]}>
          <Panel style={{ flex: 1, padding: 16, gap: 10 }}>
            <Words size={20} bold>Manage room</Words>
            <AdminPage server={managing.server} room={managing.name} />
            <Pill label="Done" bold tint={colors.go} onPress={() => { setManaging(null); void app.refresh(); }} />
          </Panel>
        </View>
      )}
    </SafeAreaView>
  );
}

/** Whether the server answers, to see before trying to call. A tap says more. */
function ServerSign() {
  const { online } = useStore(app);
  const line = onlineLine(app.servers.map((server) => ({ name: shownServer(server), is: online[server] })));
  if (!line) return null;
  return (
    <Pressable testID="online" accessibilityRole="button" accessibilityLabel={`${line.text}. Tap for more.`} onPress={() => showServers()} hitSlop={8}
      style={({ pressed }) => ({ flexShrink: 1, minHeight: 32, borderRadius: 16, paddingHorizontal: 14, backgroundColor: colors.glass, flexDirection: 'row', alignItems: 'center', gap: 8, opacity: pressed ? 0.7 : 1 })}>
      <View style={{ width: 10, height: 10, borderRadius: 5, backgroundColor: line.is === 'online' ? colors.go : line.is === 'offline' ? colors.end : colors.faint }} />
      <Words size={14} lines={1} style={{ flexShrink: 1 }}>{line.text}</Words>
    </Pressable>
  );
}

function showServers() {
  const { online } = app.state;
  const off = app.servers.some((server) => online[server] === 'offline');
  cards.show({ title: app.servers.length === 1 ? 'Server' : 'Servers',
    text: app.servers.map((server) => `${shownServer(server)}: ${online[server] ?? 'checking…'}`).join('\n')
      + (off ? "\n\nOffline means that this phone gets no answer. The server's computer may be off, or this phone has no internet. Calls and chat work again once it answers." : ''),
    choices: [
      { label: 'Check again', press: () => cards.work(async () => { await app.askOnline(); showServers(); }) },
      { label: 'Done', style: 'main', press: () => cards.close() },
    ] });
}

function Row({ room, news, at, onMore }: { room: SavedRoom; news?: { last: string; unread: number; live: number }; at: number; onMore: () => void }) {
  return (
    <View style={{ flexDirection: 'row', gap: 8 }}>
      <Pressable testID={`room${at}`} accessibilityRole="button" accessibilityLabel={room.title} onPress={() => app.enter(room)} onLongPress={onMore}
        style={({ pressed }) => ({ flex: 1, minHeight: 56, borderRadius: 28, paddingHorizontal: 20, paddingVertical: 6, backgroundColor: colors.glass, flexDirection: 'row', alignItems: 'center', gap: 8, opacity: pressed ? 0.7 : 1 })}>
        <View style={{ flex: 1 }}>
          <Words size={18} lines={1}>{room.notify ? room.title : `${room.title} · notices off`}</Words>
          {news && news.live > 0 ? <Words size={12} bold style={{ color: colors.go }}>Call in progress</Words> : !!news?.last && <Words size={12} faint lines={1}>{news.last}</Words>}
        </View>
        {!!news?.unread && <View style={{ minWidth: 24, height: 24, borderRadius: 12, paddingHorizontal: 6, backgroundColor: colors.blue, alignItems: 'center', justifyContent: 'center' }}><Words size={12}>{news.unread > 99 ? '99+' : news.unread}</Words></View>}
      </Pressable>
      <RoundButton icon="more" label={`More about room ${room.title}`} size={56} fill={colors.glass} onPress={onMore} />
    </View>
  );
}

/** The first screen of someone new, who most often was sent a link. */
function First({ onOther }: { onOther: () => void }) {
  return (
    <>
      <View style={{ flexGrow: 1, alignItems: 'center', justifyContent: 'center', gap: 10, paddingVertical: 24 }}>
        <Logo size={92} />
        <Words size={30} bold>360 Call</Words>
        <Words faint size={17} style={{ textAlign: 'center' }}>Video calls where you can look all around</Words>
      </View>
      <Panel style={{ padding: 20, gap: 12 }}>
        <Words size={22} bold>Were you invited?</Words>
        <Words faint size={16}>Copy the link you were sent, then come back here.</Words>
        <Pill id="link" icon="copy" label="Paste my invite" bold tint={colors.go} style={{ minHeight: 56, borderRadius: 28 }} onPress={() => void app.pasteInvite()} />
      </Panel>
      <WithAccount onOther={onOther} />
    </>
  );
}

function WithAccount({ onOther }: { onOther: () => void }) {
  return (
    <View style={{ gap: 6, paddingTop: 14 }}>
      <Words faint style={{ textAlign: 'center', paddingBottom: 4 }}>Have an account?</Words>
      <Pill id="google" label="Sign in with Google" style={{ minHeight: 52, borderRadius: 26 }} onPress={app.signInWithGoogle} />
      <Pill id="otherWays" label="Other ways in" tint="transparent" onPress={onOther}><Words size={16} style={{ textDecorationLine: 'underline' }}>Other ways in</Words></Pill>
    </View>
  );
}

const PhoneToPhone = () => (
  <>
    <Words faint size={13} style={{ paddingHorizontal: 6, paddingTop: 14 }}>Phone to Phone</Words>
    <View style={{ flexDirection: 'row', gap: 8 }}>
      <Pill id="directHost" label="Host" style={{ flex: 1 }} onPress={app.hostDirect} />
      <Pill id="directJoin" label="Join" style={{ flex: 1 }} onPress={app.joinDirect} />
    </View>
  </>
);

/** Without an invite: a room's name and password, an account with a password, or straight between two phones. */
function OtherWays({ onClose }: { onClose: () => void }) {
  const { server } = useStore(app);
  const [typed, setTyped] = useState({ server: '', room: '', password: '' });
  const [problem, setProblem] = useState('');
  const [busy, setBusy] = useState(false);
  const change = (part: keyof typeof typed) => (text: string) => setTyped((now) => ({ ...now, [part]: text }));
  useEffect(() => { const back = BackHandler.addEventListener('hardwareBackPress', () => { onClose(); return true; }); return () => back.remove(); }, []); // eslint-disable-line react-hooks/exhaustive-deps

  const join = async () => {
    const place = server || typed.server;
    if (!readServer(place)) return setProblem("Type the server's address.");
    setBusy(true);
    setProblem(await app.joinRoom(place, typed.room.trim(), typed.password.trim()));
    setBusy(false);
  };

  return (
    <View style={StyleSheet.absoluteFill}>
      <Pressable accessibilityLabel="Close" style={[StyleSheet.absoluteFill, { backgroundColor: 'rgba(0, 0, 0, 0.45)' }]} onPress={onClose} />
      <KeyboardAvoidingView behavior="padding" pointerEvents="box-none" style={{ flex: 1, justifyContent: 'center', padding: 12, paddingTop: 60 }}>
        <Panel style={{ width: '100%', maxWidth: 520, maxHeight: '100%', alignSelf: 'center', opacity: busy ? 0.6 : 1 }}>
          <ScrollView keyboardShouldPersistTaps="handled" style={{ flexGrow: 0 }} contentContainerStyle={{ padding: 18, gap: 10 }}>
            <Words size={20} bold>Other ways in</Words>
            <Words faint size={13}>With a room's name and password</Words>
            {!server && <Field testID="server" placeholder="Server, such as call.example.org" keyboardType="url" value={typed.server} onChangeText={change('server')} />}
            <Field testID="room" placeholder="Room name" value={typed.room} onChangeText={change('room')} />
            <Field testID="password" placeholder="Room password" secureTextEntry textContentType="none" autoComplete="off" value={typed.password} onChangeText={change('password')} onSubmitEditing={() => void join()} />
            {!!problem && <Words id="problem" style={{ color: colors.problem }}>{problem}</Words>}
            <Pill id="join" label={busy ? 'Joining…' : 'Join room'} bold tint={colors.go} disabled={busy} onPress={() => void join()} />
            <Words faint size={13} style={{ paddingTop: 6 }}>With an account's name and password</Words>
            <View style={{ flexDirection: 'row', gap: 8 }}>
              <Pill id="signIn" label="Sign in" style={{ flex: 1 }} onPress={app.askSignIn} />
              <Pill id="register" label="Register" style={{ flex: 1 }} onPress={app.askRegister} />
            </View>
            {!app.state.rooms.length && <PhoneToPhone />}
            <Pill id="closeWays" label="Close" bold style={{ marginTop: 6 }} onPress={onClose} />
          </ScrollView>
        </Panel>
      </KeyboardAvoidingView>
    </View>
  );
}
