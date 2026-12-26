import { useEffect, useMemo, useRef, useState } from 'react';
import { Animated, FlatList, Image, Linking, Pressable, StyleSheet, Text, View } from 'react-native';

import { app } from '../app/app';
import type { RoomModel } from '../app/room';
import { isNote, type ChatRow } from '../core/chatLog';
import type { ChatMessage } from '../core/models';
import { useStore } from '../core/store';
import { GROWS, isPicture, LARGEST, LIKES, likeSize, pieces, SHAKES, stamp, typingWords } from '../core/words';
import { Attachment } from './Attachment';
import { ChatBox } from './ChatBox';
import { colors, Like, Panel, Words } from './look';

/** A room's chat: the messages, and the box to write in. */
export function ChatView({ room }: { room: RoomModel }) {
  const state = useStore(room);
  const { name } = useStore(app);
  const [away, setAway] = useState(false);
  /** Since when the like button has been held. */
  const [held, setHeld] = useState<number | null>(null);
  const list = useRef<FlatList<ChatRow>>(null);
  const rows = useMemo(() => room.rows().reverse(), [room, state.log, state.seen, state.timesShown, name]); // eslint-disable-line react-hooks/exhaustive-deps

  // A room opened with unread messages starts at the "New messages" line.
  const loaded = state.log.loaded;
  useEffect(() => {
    if (!loaded || state.log.firstNew === undefined) return;
    const at = rows.findIndex((row) => row.is === 'new');
    if (at > 0) setTimeout(() => list.current?.scrollToIndex({ index: at, viewPosition: 1, animated: false }), 100);
  }, [loaded]); // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (state.goTo === null) return;
    const at = rows.findIndex((row) => row.key === `m${state.goTo}`);
    room.set({ goTo: null });
    if (at >= 0) list.current?.scrollToIndex({ index: at, viewPosition: 0.5 });
  }, [state.goTo]); // eslint-disable-line react-hooks/exhaustive-deps

  const typing = typingWords(state.typing);
  return (
    <Panel style={{ flex: 1, paddingHorizontal: 12, paddingVertical: 10 }}>
      <FlatList ref={list} testID="chat" inverted data={rows} keyExtractor={(row) => row.key} keyboardShouldPersistTaps="handled" keyboardDismissMode="interactive"
        contentContainerStyle={{ gap: 3, paddingVertical: 4 }} initialNumToRender={30} maintainVisibleContentPosition={{ minIndexForVisible: 0, autoscrollToTopThreshold: 60 }}
        onScroll={({ nativeEvent }) => { const now = nativeEvent.contentOffset.y > 60; room.setAtEnd(!now); if (now !== away) setAway(now); }} scrollEventThrottle={100}
        onEndReached={() => void room.loadOlder()} onEndReachedThreshold={0.5}
        onScrollToIndexFailed={({ index, averageItemLength }) => { list.current?.scrollToOffset({ offset: index * averageItemLength, animated: false }); setTimeout(() => list.current?.scrollToIndex({ index, viewPosition: 0.5 }), 200); }}
        ListHeaderComponent={held !== null ? <GrowingLike like={room.room.like} since={held} /> : null}
        renderItem={({ item }) => <Row room={room} row={item} blinking={item.is === 'message' && item.message.id === state.blinking} />} />
      {loaded && !state.log.messages.length && <View pointerEvents="none" style={[StyleSheet.absoluteFill, styles.middle]}><Words faint>No messages yet.</Words></View>}
      {away && (
        <Pressable accessibilityRole="button" onPress={() => list.current?.scrollToOffset({ offset: 0 })} style={styles.latest}><Words size={13}>↓ Latest messages</Words></Pressable>
      )}
      {(!!typing || !state.reached) && <Words faint size={12} style={{ paddingLeft: 12, paddingTop: 4 }}>{state.reached ? typing : 'Could not reach the server. Trying again…'}</Words>}
      <ChatBox room={room} onHold={setHeld} />
    </Panel>
  );
}

/** The like while its button is held: it grows where it will be once sent, then shakes. */
function GrowingLike({ like, since }: { like: string; since: number }) {
  const [, again] = useState(0);
  useEffect(() => { let frame = 0; const next = () => { again((n) => n + 1); frame = requestAnimationFrame(next); }; next(); return () => cancelAnimationFrame(frame); }, []);
  const held = (Date.now() - since) / 1000;
  const shaking = Math.min(held - GROWS, SHAKES);
  return <View style={{ alignSelf: 'flex-end', transform: [{ rotate: `${shaking > 0 ? 10 * Math.sin(shaking * 1000 / 35) : 0}deg` }] }}><Like like={like} size={40 * likeSize(held)} /></View>;
}

function Row({ room, row, blinking }: { room: RoomModel; row: ChatRow; blinking: boolean }) {
  switch (row.is) {
    case 'time': return <Words faint size={11} style={styles.note}>{stamp(row.time).toUpperCase()}</Words>;
    case 'new': return <View style={{ paddingVertical: 6, alignItems: 'center', gap: 4 }}><View style={{ alignSelf: 'stretch', height: 1, backgroundColor: '#FF6B6B' }} /><Words size={12} style={{ color: colors.problem }}>New messages</Words></View>;
    case 'who': return <View style={{ flexDirection: 'row', alignItems: 'center', gap: 5, paddingTop: 6, paddingLeft: 12 }}><Face room={room} by={row.by} /><Words faint size={12}>{row.name}</Words></View>;
    case 'seen': return (
      <View accessibilityLabel={`Seen by ${row.names.join(', ')}`} style={{ flexDirection: 'row', justifyContent: 'flex-end', gap: 2, paddingRight: 6 }}>
        {row.names.slice(0, 8).map((name) => <View key={name} style={[styles.middle, { width: 16, height: 16, borderRadius: 8, backgroundColor: 'rgba(255, 255, 255, 0.28)' }]}><Words size={10}>{name.slice(0, 1).toUpperCase()}</Words></View>)}
      </View>
    );
    case 'message': return isNote(row.message) ? <Words faint size={13} style={styles.note}>{row.message.text}</Words> : <Message room={room} message={row.message} mine={row.mine} blinking={blinking} />;
  }
}

/** Someone's profile picture, if their device has one. */
function Face({ room, by }: { room: RoomModel; by?: string }) {
  const [there, setThere] = useState(true);
  if (!by || !there) return null;
  const { url, headers } = room.client.picture(by);
  return <Image source={{ uri: url, headers }} onError={() => setThere(false)} style={{ width: 18, height: 18, borderRadius: 9 }} />;
}

function Message({ room, message, mine, blinking }: { room: RoomModel; message: ChatMessage; mine: boolean; blinking: boolean }) {
  const light = useRef(new Animated.Value(0)).current;
  useEffect(() => { Animated.timing(light, { toValue: blinking ? 1 : 0, duration: 400, useNativeDriver: true }).start(); }, [blinking, light]);
  const menu = () => { if (!message.deleted) room.set({ menuFor: message }); };
  const { file, reply, text } = message;
  const given = Object.entries(message.reactions ?? {}).sort(([a], [b]) => a.localeCompare(b)).map(([, kind]) => kind);

  const quote = reply && (
    <Pressable onPress={() => void room.jump(reply.id)} style={{ flexDirection: 'row', alignItems: 'center', gap: 4, borderLeftWidth: 2, borderLeftColor: 'rgba(255, 255, 255, 0.6)', paddingLeft: 8 }}>
      <Words faint size={13} lines={1} style={{ flexShrink: 1 }}>{`${reply.name}: ${LIKES.includes(reply.text) ? '' : reply.text}`}</Words>
      {LIKES.includes(reply.text) && <Like like={reply.text} size={14} />}
    </Pressable>
  );
  const words = message.deleted ? (
    <View style={[styles.bubble, { borderWidth: 1, borderColor: 'rgba(255, 255, 255, 0.25)' }]}><Words faint size={14} style={{ fontStyle: 'italic' }}>{mine ? 'You deleted a message' : `${message.name} deleted a message`}</Words></View>
  ) : !file && LIKES.includes(text) ? (
    <View accessibilityLabel={text} style={{ alignItems: mine ? 'flex-end' : 'flex-start', gap: 4 }}>{quote}<Like like={text} size={40 * Math.min(LARGEST, Math.max(1, message.size ?? 1))} /></View>
  ) : (
    <View style={[styles.bubble, { backgroundColor: mine ? colors.blue : 'rgba(255, 255, 255, 0.19)' }, isPicture(file) && { paddingHorizontal: 4, paddingVertical: 4 }]}>
      {quote}
      {file ? <Attachment room={room} file={file} onHold={menu} /> : (
        <Text style={{ color: '#fff', fontSize: 16 }}>
          {pieces(text).map((one, at) => (one.link ? <Text key={at} style={{ textDecorationLine: 'underline' }} onPress={() => void Linking.openURL(one.text).catch(() => {})} onLongPress={menu}>{one.text}</Text> : one.text))}
          {message.edited && <Text style={{ fontSize: 11, color: colors.faint }}>{'  edited'}</Text>}
        </Text>
      )}
      {!file && <Preview room={room} text={text} />}
    </View>
  );
  return (
    <View style={{ alignItems: mine ? 'flex-end' : 'flex-start', [mine ? 'paddingLeft' : 'paddingRight']: 48 }}>
      <Animated.View style={{ transform: [{ scale: light.interpolate({ inputRange: [0, 1], outputRange: [1, 1.06] }) }] }}>
        <Pressable onPress={() => { if (!file) room.toggleTime(message.id); }} onLongPress={menu} delayLongPress={350}>{words}</Pressable>
      </Animated.View>
      {!!given.length && (
        <Pressable accessibilityLabel={`Reactions from ${Object.keys(message.reactions!).join(', ')}`} onPress={menu} style={styles.reactions}>
          {[...new Set(given)].map((kind) => <Like key={kind} like={kind} size={14} />)}
          {given.length > 1 && <Words size={12}>{given.length}</Words>}
        </Pressable>
      )}
    </View>
  );
}

const titles = new Map<string, Promise<{ title: string; site: string } | null>>();
/** The title of the first web page a message names. */
function Preview({ room, text }: { room: RoomModel; text: string }) {
  const address = useMemo(() => pieces(text).find((one) => one.link)?.text, [text]);
  const [page, setPage] = useState<{ title: string; site: string } | null>(null);
  useEffect(() => {
    if (!address) return;
    if (!titles.has(address)) titles.set(address, room.client.pageTitle(address).catch(() => null));
    let gone = false;
    void titles.get(address)!.then((found) => { if (!gone && found?.title) setPage(found); });
    return () => { gone = true; };
  }, [address, room]);
  if (!page || !address) return null;
  return (
    <Pressable accessibilityRole="link" onPress={() => void Linking.openURL(address).catch(() => {})} style={{ borderRadius: 8, paddingHorizontal: 10, paddingVertical: 6, backgroundColor: 'rgba(0, 0, 0, 0.18)' }}>
      <Words size={13} bold lines={2}>{page.title}</Words><Words faint size={12}>{page.site}</Words>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  middle: { alignItems: 'center', justifyContent: 'center' },
  note: { textAlign: 'center', paddingVertical: 6 },
  bubble: { borderRadius: 20, paddingHorizontal: 14, paddingVertical: 8, gap: 4 },
  latest: { position: 'absolute', bottom: 72, alignSelf: 'center', borderRadius: 16, paddingHorizontal: 14, paddingVertical: 7, backgroundColor: colors.blue },
  reactions: { flexDirection: 'row', alignItems: 'center', gap: 3, borderRadius: 12, paddingHorizontal: 7, paddingVertical: 3, marginTop: -6, marginHorizontal: 10, backgroundColor: '#2B3270', borderWidth: 1, borderColor: 'rgba(255, 255, 255, 0.25)' },
});
