import { useKeepAwake } from 'expo-keep-awake';
import { useMemo, useState } from 'react';
import { KeyboardAvoidingView, Share, StyleSheet, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { RTCView } from 'react-native-webrtc';

import type { DirectCall } from '../call/direct';
import { LookAround } from '../core/look';
import { useStore } from '../core/store';
import { cards } from '../app/cards';
import { Around, type Looking } from './CallScreen';
import { QrCode } from './QrCode';
import { RoundVideo } from './Video';
import { colors, Field, Pill, RoundButton, Words } from './look';

/** Between two phones each looks around the 360 picture for itself. */
class OwnLook implements Looking {
  server = '';
  view = new LookAround();
  touching = false;
  screen = { width: 1, height: 1 };
  glance = null;
  findPeople = null;
  aim() { return { yaw: this.view.yaw, pitch: this.view.pitch, tanV: this.view.tanV }; }
  drag(x: number, y: number) { this.view.drag(x, y, this.screen.height); }
  pinch(spread: number) { this.view.pinch(spread); }
}

const askFor360 = (call: DirectCall) => cards.show({ title: 'Baby cam with the 360 camera', text: `${call.canSend360 ?? ''} The other phone can look around in the picture.`, choices: [
  { label: 'Start', style: 'main', press: () => { cards.close(); void call.start360(); } }, { label: 'Cancel', press: () => cards.close() }] });

/** A call straight between two phones, on a screen of its own. */
export function DirectScreen({ call, onEnd }: { call: DirectCall; onEnd: () => void }) {
  useKeepAwake();
  const { words, code, scan, connected, talking, camera, lines, theirs, seen, mine, around, sending360 } = useStore(call);
  const look = useMemo(() => new OwnLook(), []);
  const [typed, setTyped] = useState('');
  const [chat, setChat] = useState(true);
  const send = () => { const text = typed.trim(); if (text && call.say(text)) setTyped(''); };
  return (
    <View style={{ flex: 1, backgroundColor: '#0B0F1E' }}>
      {around && (seen || sending360 === 'on') ? <Around call={look} around={around} sharp={null} top={0} main onTouch={() => {}} /> : theirs && seen && <RTCView streamURL={theirs.toURL()} objectFit="contain" style={StyleSheet.absoluteFill} />}
      <SafeAreaView style={{ flex: 1 }} pointerEvents="box-none">
        <KeyboardAvoidingView behavior="padding" pointerEvents="box-none" style={{ flex: 1, padding: 14, gap: 12 }}>
          <View pointerEvents="none" style={{ minHeight: 40, alignItems: 'flex-end' }}>{mine && <View style={{ width: 120, height: 160, borderRadius: 16, overflow: 'hidden' }}><RoundVideo url={mine.toURL()} mirror /></View>}</View>
          <View pointerEvents="box-none" style={{ flex: 1, alignItems: 'center', justifyContent: 'center', gap: 14 }}>
            {!!code && <Words id="code" bold size={40}>{`${code.slice(0, 3)} ${code.slice(3)}`}</Words>}
            {!!scan && <><QrCode text={scan} size={190} /><Words faint size={14} style={{ textAlign: 'center' }}>On the same Wi-Fi: press Join under Phone to Phone, then scan this.</Words></>}
            {!!words && <Words id="directWords" size={18} style={{ textAlign: 'center' }}>{words}</Words>}
            {!!code && <Pill label="Share the code" onPress={() => void Share.share({ message: `Join my 360 Call: open the app, press Join under Phone to Phone, and type the code ${code}.` })} />}
          </View>
          {connected && chat && <View style={{ gap: 6, maxWidth: 360 }}>
            {lines.slice(-6).map((line) => <Words key={line.id} size={14} style={{ alignSelf: line.mine ? 'flex-end' : 'flex-start', borderRadius: 18, overflow: 'hidden', paddingHorizontal: 13, paddingVertical: 7, backgroundColor: line.mine ? colors.blue : '#3C4050' }}>{line.mine ? line.text : `${line.name}: ${line.text}`}</Words>)}
            <Field testID="directMessage" placeholder="Message" maxLength={2000} value={typed} onChangeText={setTyped} onSubmitEditing={send} submitBehavior="submit" returnKeyType="send" />
          </View>}
          <View style={{ flexDirection: 'row', justifyContent: 'center' }}>
            <RoundButton id="directTalk" icon={talking ? 'mic' : 'micOff'} word={talking ? 'Mute' : 'Unmute'} style={{ width: 68 }} label={talking ? 'Stop talking' : 'Talk'} off={!talking} onPress={() => void call.toggleTalking()} />
            <RoundButton icon={camera ? 'camera' : 'cameraOff'} word={camera ? 'Camera' : 'Camera off'} style={{ width: 68 }} label={camera ? 'Stop camera' : 'Share camera'} off={!camera} onPress={() => void call.toggleCamera()} />
            {!!call.canSend360 && sending360 !== 'starting' && <RoundButton id="direct360" icon="motion" word="360 camera" style={{ width: 68 }} label={sending360 === 'on' ? 'Stop the 360 camera' : 'Send from the 360 camera'} fill={sending360 === 'on' ? colors.blue : undefined} onPress={() => (sending360 === 'on' ? void call.stop360() : askFor360(call))} />}
            {connected && <RoundButton icon="chat" word="Chat" style={{ width: 68 }} label={chat ? 'Hide the chat' : 'Show the chat'} onPress={() => setChat(!chat)} />}
            <RoundButton id="directEnd" icon="endCall" word="Leave" style={{ width: 68 }} label="End the call" fill={colors.end} onPress={onEnd} />
          </View>
        </KeyboardAvoidingView>
      </SafeAreaView>
    </View>
  );
}
