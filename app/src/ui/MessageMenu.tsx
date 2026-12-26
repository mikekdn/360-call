import * as Clipboard from 'expo-clipboard';
import { Pressable, StyleSheet, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { app } from '../app/app';
import { cards } from '../app/cards';
import { fetched, share } from '../app/files';
import { idOf } from '../app/kept';
import type { RoomModel } from '../app/room';
import type { ChatMessage } from '../core/models';
import { LIKES, REACTION_NAMES, REACTIONS } from '../core/words';
import type { IconName } from './icons';
import { Icon, Like, Panel, Words } from './look';

/** A message's menu, from a long press: the reactions, and what can be done with the message along the bottom. */
export function MessageMenu({ room, message }: { room: RoomModel; message: ChatMessage }) {
  const edges = useSafeAreaInsets();
  const close = () => room.set({ menuFor: null });
  const mine = room.isMine(message);
  const words = !message.file && !!message.text;
  const others = app.state.rooms.filter((one) => idOf(one) !== room.id);

  const actions: [IconName, string, () => unknown, string?][] = [['reply', 'Reply', () => room.reply(message)]];
  if (words) actions.push(['copy', 'Copy', () => Clipboard.setStringAsync(message.text).then(() => room.say('Copied.'))]);
  if (message.file) actions.push(['save', 'Save', () => fetched(room.client, message.file!).then((uri) => share(uri, message.file!.type)).catch(() => room.say('Could not get that file.'))]);
  if (others.length) actions.push(['forward', 'Forward', () => cards.show({ title: 'Forward to', choices: [...others.slice(0, 12).map((other) => ({ label: other.title, press: () => { cards.close(); void room.forward(message, other); } })), { label: 'Cancel', press: () => cards.close() }] })]);
  if (mine && words && !LIKES.includes(message.text)) actions.push(['edit', 'Edit', () => room.edit(message)]);
  if (mine) actions.push(['delete', 'Delete', () => room.remove(message), '#FF3B30']);

  return (
    <View style={StyleSheet.absoluteFill}>
      <Pressable accessibilityLabel="Close" style={[StyleSheet.absoluteFill, { backgroundColor: 'rgba(0, 0, 0, 0.45)' }]} onPress={close} />
      <View pointerEvents="box-none" style={{ flex: 1, justifyContent: 'flex-end', gap: 14 }}>
        <Panel style={{ alignSelf: 'center', flexDirection: 'row', gap: 2, padding: 6 }}>
          {REACTIONS.map((kind, at) => (
            <Pressable key={kind} testID={`react${at}`} accessibilityRole="button" accessibilityLabel={REACTION_NAMES[at]} onPress={() => { room.react(message, kind); close(); }}
              style={{ width: 46, height: 46, borderRadius: 23, alignItems: 'center', justifyContent: 'center', backgroundColor: message.reactions?.[app.state.name] === kind ? 'rgba(255, 255, 255, 0.3)' : undefined }}><Like like={kind} size={30} /></Pressable>
          ))}
        </Panel>
        <Panel style={{ flexDirection: 'row', borderRadius: 0, paddingTop: 12, paddingBottom: edges.bottom + 12 }}>
          {actions.map(([icon, label, act, color = '#5B9BFF']) => (
            <Pressable key={label} testID={`menu${label}`} accessibilityRole="button" accessibilityLabel={label} onPress={() => { close(); void act(); }} style={{ flex: 1, alignItems: 'center', gap: 4 }}><Icon name={icon} size={28} color={color} /><Words size={14}>{label}</Words></Pressable>
          ))}
        </Panel>
      </View>
    </View>
  );
}
