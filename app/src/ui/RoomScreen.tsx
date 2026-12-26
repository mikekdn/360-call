import { File, Paths } from 'expo-file-system';
import { useEffect } from 'react';
import { BackHandler, KeyboardAvoidingView, Platform, Pressable, Share, StyleSheet, useWindowDimensions, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { setSoundRoute, snapshot, soundRoutes } from '../../modules/pano-view';
import { app } from '../app/app';
import { cards } from '../app/cards';
import { share, shareText } from '../app/files';
import type { RoomModel } from '../app/room';
import type { Call } from '../call/call';
import { shareLink } from '../core/address';
import { useStore } from '../core/store';
import { LIKE_NAMES, LIKES, namesIn } from '../core/words';
import { CallScreen } from './CallScreen';
import { ChildLock } from './ChildLock';
import { ChatView } from './ChatView';
import { colors, Icon, Pill, RoundButton, Words } from './look';
import { MessageMenu } from './MessageMenu';

/** A room: its chat with the two green call buttons above it, or its call. */
export function RoomScreen({ room }: { room: RoomModel }) {
  const { width, height } = useWindowDimensions();
  const inWindow = Platform.OS === 'android' && width < 260 && height < 400; // (the small window over other apps)
  const { call, chatOnly: chatShown, live, inCall, around, status, menuFor, childLock } = useStore(room);
  useStore(app); // (its title and like are kept there)
  const { title } = room.room;
  useEffect(() => {
    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      if (room.state.childLock) return true;
      if (room.state.menuFor) room.set({ menuFor: null }); else if (room.state.call && !room.state.chatOnly) room.showChat(true); else if (!room.state.call) app.leaveScreen(); else return false;
      return true;
    });
    return () => back.remove();
  }, [room]);

  const chatOnly = chatShown && !(call && inWindow);
  const line = call || !inCall ? null : `In the call: ${inCall}`;
  return (
    <View style={{ flex: 1 }}>
      {chatOnly && (
        <SafeAreaView style={{ flex: 1 }}>
          <KeyboardAvoidingView behavior="padding" style={{ flex: 1, width: '100%', maxWidth: 780, alignSelf: 'center', padding: 8, gap: 8 }}>
            <View style={{ flexDirection: 'row', alignItems: 'center', gap: 8 }}>
              {!call && <RoundButton id="back" icon="back" label="Back to the list of rooms" size={44} onPress={app.leaveScreen} />}
              <Pressable testID="roomMenu" accessibilityRole="button" accessibilityLabel="This room: who is in the call, sharing and more" onPress={() => showMenu(room)}
                style={{ flexShrink: 1, minHeight: 44, borderRadius: 22, paddingHorizontal: 18, justifyContent: 'center', backgroundColor: 'rgba(255, 255, 255, 0.3)' }}>
                <View style={{ flexDirection: 'row', alignItems: 'center', gap: 8 }}>
                  <Words id="title" bold size={16} lines={1} style={{ flexShrink: 1 }}>{title}</Words>
                  {/* How many people have the room open, this one included. The names are in the menu. */}
                  {around && <View accessibilityLabel={around.length ? `In this room now: you, ${around.join(', ')}` : 'Only you are here'} style={{ flexDirection: 'row', alignItems: 'center', gap: 2 }}>
                    <Icon name="person" size={16} color={around.length ? '#7FE39A' : colors.faint} /><Words id="here" bold size={14} style={{ color: around.length ? '#7FE39A' : colors.faint }}>{around.length + 1}</Words></View>}
                </View>
                {!!line && <Words id="who" size={11} lines={1}>{line}</Words>}
              </Pressable>
              <View style={{ flex: 1 }} />
              {call ? <Pill id="toCall" label="Back to the call" bold tint={colors.live} style={{ minHeight: 44 }} onPress={() => room.showChat(false)} /> : (
                <View style={{ flexDirection: 'row', gap: 8, borderRadius: 26, padding: live ? 4 : 0, backgroundColor: live ? colors.live : undefined }}>
                  <RoundButton id="callVideo" icon="camera" label="Join the call with voice and video" size={44} fill={colors.join} onPress={() => room.join(true)} />
                  <RoundButton id="call" icon="call" label="Join the call with voice" size={44} fill={colors.join} onPress={() => room.join(false)} />
                </View>
              )}
            </View>
            <ChatView room={room} />
          </KeyboardAvoidingView>
        </SafeAreaView>
      )}
      {/* The call stays while its chat fills the screen, as a small picture, so nothing of it is lost. */}
      {call && <CallScreen room={room} call={call} small={chatOnly} onMenu={() => showMenu(room)} />}
      {!!status && <View pointerEvents="none" style={[StyleSheet.absoluteFill, { alignItems: 'center', justifyContent: 'flex-end', paddingBottom: 130 }]}><View style={{ borderRadius: 18, paddingHorizontal: 16, paddingVertical: 8, marginHorizontal: 20, backgroundColor: 'rgba(0, 0, 0, 0.65)' }}><Words id="said" size={14}>{status}</Words></View></View>}
      {menuFor && <MessageMenu room={room} message={menuFor} />}
      {call && childLock && <ChildLock onOpen={() => room.set({ childLock: false })} />}
    </View>
  );
}

const cancel = { label: 'Cancel', press: () => cards.close() };

function showMenu(room: RoomModel) {
  const { call } = room.state;
  const { has360 } = { has360: call?.state.link360 === 'connected' };
  const close = (then: () => unknown) => () => { cards.close(); void then(); };
  const id = cards.show({ title: room.room.title, text: '…', choices: [
    { label: 'Share the link to this room', press: close(() => shareRoom(room)) },
    { label: 'Ring everyone', press: close(room.ringEveryone) },
    ...(call && has360 ? [{ label: 'Viewpoints', press: () => void showViewpoints(room, call) }] : []),
    ...(call && has360 ? [{ label: call.state.following ? 'Stop following movement' : 'Follow movement', press: close(() => call.toggleFollowing()) }] : []),
    ...(call?.canSend360 && call.state.sending360 !== 'starting' ? [call.state.sending360 === 'on' ? { label: 'Stop sending from the 360 camera', press: close(() => call.stop360()) } : { label: 'Send from the 360 camera', press: () => askFor360(call) }] : []),
    ...(call?.state.sending360 === 'on' ? [{ label: call.state.locked ? 'Unlock the view' : 'Lock the view', press: close(() => call.toggleLock()) }] : []),
    ...(call ? [{ label: 'Sound comes out of…', press: showRoutes }, { label: 'Monitor alerts', press: () => showAlerts(call) }, { label: 'Take a snapshot', press: close(() => takeSnapshot(room)) }, { label: 'Child lock', press: close(() => room.set({ childLock: true, chatOnly: false })) }] : []),
    { label: 'Search messages', press: () => askSearch(room) },
    { label: 'Save the chat to a file', press: close(async () => { try { await shareText(`chat-${room.client.room}.txt`, await room.client.wholeChat()); } catch { room.say('The chat could not be saved.'); } }) },
    { label: 'Change the like button', press: () => chooseLike(room) },
    { label: room.room.notify ? 'Turn notices off for this room' : 'Turn notices on for this room', press: close(() => app.update(room.id, { notify: !room.room.notify })) },
    cancel,
  ] });
  void room.client.people().then((people) => namesIn(people), () => null).then((names) => {
    if (cards.state.id !== id || !cards.state.card) return;
    const { around } = room.state;
    const here = !around ? '' : around.length ? `Here now: you, ${around.join(', ')}.\n` : 'Only you are here.\n';
    cards.set({ text: here + (!names ? 'Could not ask the server who is in the call.' : names.length ? `In the call: ${names.join(', ')}` : 'No one is in the call.') });
  });
}

const askFor360 = (call: Call) => cards.show({ title: 'Send from the 360 camera', text: call.canSend360 ?? '', choices: [
  { label: 'Start', style: 'main', press: () => { cards.close(); void call.start360(); } }, cancel] });

/** The menu goes first, so that it is not in the way. */
async function takeSnapshot(room: RoomModel) {
  const file = new File(Paths.cache, `360-call-${new Date().toISOString().slice(0, 19).replace(/[T:]/g, '-')}.jpg`);
  if (!await snapshot(decodeURIComponent(file.uri.replace('file://', ''))).catch(() => false)) return room.say('There is no picture to take yet.');
  cards.show({ title: 'Snapshot', text: file.name, choices: [
    { label: 'Save or share', style: 'main', press: () => { cards.close(); void share(file.uri, 'image/jpeg').catch(() => room.say('It could not be shared.')); } },
    { label: 'Send in the chat', press: () => { cards.close(); void room.sendFile({ uri: file.uri, name: file.name, type: 'image/jpeg' }); } },
    cancel,
  ] });
}

async function shareRoom(room: RoomModel) {
  try {
    const link = shareLink(room.client.server, room.client.room, await room.client.linkKey());
    await Share.share({ message: link });
  } catch { room.say('Could not reach the server.'); }
}

function askSearch(room: RoomModel) {
  cards.show({ title: 'Search messages', inputs: [{ hint: 'Words to find', longest: 80 }], choices: [
    { label: 'Search', style: 'main', press: ([words]) => cards.work(async () => {
      if (!words) return;
      const found = await room.client.search(words).catch(() => null);
      if (!found) return 'The server could not be reached.';
      if (!found.length) return 'Nothing found.';
      cards.show({ title: found.length === 1 ? '1 message' : `${found.length} messages`, choices: [
        ...found.slice(-50).reverse().map((one) => ({ label: `${one.name}: ${one.text || one.file?.name || ''}`.slice(0, 120), press: () => { cards.close(); void room.jump(one.id); } })), cancel] });
    }) }, cancel] });
}

const chooseLike = (room: RoomModel) => cards.show({ title: 'The like button', choices: LIKES.map((like, at) => ({ label: LIKE_NAMES[at], like, chosen: like === room.room.like, press: () => { app.update(room.id, { like }); cards.close(); } })) });

/** Speaker, earpiece or a headset. */
const showRoutes = () => cards.show({ title: 'Sound comes out of', choices: [...soundRoutes().map(({ id, name, on }) => ({ label: name, chosen: on, press: () => { setSoundRoute(id); cards.close(); } })), cancel] });

function showAlerts(call: Call) {
  const { alertOnSound: sound, alertOnMovement: movement } = call.state;
  const flip = (a: boolean, b: boolean) => () => { call.setAlerts(a, b); showAlerts(call); };
  cards.show({ title: 'Monitor alerts', text: 'Alerts this phone, and the chat, when the room being watched gets loud or something moves in the 360 picture. At most once a minute.', choices: [
    { label: `Alert on sound: ${sound ? 'on' : 'off'}`, chosen: sound, press: flip(!sound, movement) },
    { label: `Alert on movement: ${movement ? 'on' : 'off'}`, chosen: movement, press: flip(sound, !movement) },
    { label: 'Done', style: 'main', press: () => cards.close() },
  ] });
}

/** Saved directions of the 360 view. A tap turns the view there, for everyone. */
async function showViewpoints(room: RoomModel, call: Call) {
  const spots = await room.client.viewpoints().catch(() => null);
  if (!spots) return cards.problem('The server could not be reached.');
  cards.show({ title: 'Viewpoints', text: spots.length ? 'A tap turns the view there, for everyone.' : 'No directions are saved yet.', choices: [
    ...spots.map((spot) => ({ label: spot.name, press: () => { cards.close(); call.turnTo(spot); } })),
    { label: 'Save where the view looks now', press: () => cards.show({ title: 'Save this direction', inputs: [{ hint: 'Name, such as door', longest: 30 }], choices: [
      { label: 'Save', style: 'main', press: ([name]) => cards.work(async () => {
        if (!name) return 'Type a name for it.';
        try { await room.client.saveViewpoint({ name, ...call.aimNow }); } catch (problem) { return (problem as Error).message || 'It could not be saved.'; }
        await showViewpoints(room, call);
      }) }, cancel] }) },
    ...(spots.length ? [{ label: 'Remove one', style: 'danger' as const, press: () => cards.show({ title: 'Remove which?', choices: [
      ...spots.map((spot) => ({ label: spot.name, press: () => cards.work(async () => { await room.client.removeViewpoint(spot.name).catch(() => {}); await showViewpoints(room, call); }) })), cancel] }) }] : []),
    cancel,
  ] });
}

