import { useKeepAwake } from 'expo-keep-awake';
import { useState } from 'react';
import { KeyboardAvoidingView, Share, StyleSheet, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { RTCView } from 'react-native-webrtc';

import type { DirectCall } from '../call/direct';
import { useStore } from '../core/store';
import { QrCode } from './QrCode';
import { colors, Field, Pill, RoundButton, Words } from './look';

/** A call straight between two phones, on a screen of its own. */
export function DirectScreen({ call, onEnd }: { call: DirectCall; onEnd: () => void }) {
  useKeepAwake();
  const { words, code, scan, connected, talking, camera, lines, theirs, seen, mine } = useStore(call);
  const [typed, setTyped] = useState('');
  const [chat, setChat] = useState(true);
  const send = () => { const text = typed.trim(); if (text && call.say(text)) setTyped(''); };
  return (
    <View style={{ flex: 1, backgroundColor: '#0B0F1E' }}>
      {theirs && seen && <RTCView streamURL={theirs.toURL()} objectFit="contain" style={StyleSheet.absoluteFill} />}
      <SafeAreaView style={{ flex: 1 }}>
        <KeyboardAvoidingView behavior="padding" style={{ flex: 1, padding: 14, gap: 12 }}>
          <View style={{ minHeight: 40, alignItems: 'flex-end' }}>{mine && <RTCView streamURL={mine.toURL()} mirror zOrder={1} objectFit="cover" style={{ width: 120, height: 160, borderRadius: 16 }} />}</View>
          <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center', gap: 14 }}>
            {!!code && <Words id="code" bold size={40}>{`${code.slice(0, 3)} ${code.slice(3)}`}</Words>}
            {!!scan && <><QrCode text={scan} size={190} /><Words faint size={14} style={{ textAlign: 'center' }}>On the same Wi-Fi: press Join under Phone to Phone, then scan this.</Words></>}
            {!!words && <Words id="directWords" size={18} style={{ textAlign: 'center' }}>{words}</Words>}
            {!!code && <Pill label="Share the code" onPress={() => void Share.share({ message: `Join my 360 Call: open the app, press Join under Phone to Phone, and type the code ${code}.` })} />}
          </View>
          {connected && chat && <View style={{ gap: 6, maxWidth: 360 }}>
            {lines.slice(-6).map((line) => <Words key={line.id} size={14} style={{ alignSelf: line.mine ? 'flex-end' : 'flex-start', borderRadius: 18, overflow: 'hidden', paddingHorizontal: 13, paddingVertical: 7, backgroundColor: line.mine ? colors.blue : '#3C4050' }}>{line.mine ? line.text : `${line.name}: ${line.text}`}</Words>)}
            <Field testID="directMessage" placeholder="Message" maxLength={2000} value={typed} onChangeText={setTyped} onSubmitEditing={send} submitBehavior="submit" returnKeyType="send" />
          </View>}
          <View style={{ flexDirection: 'row', justifyContent: 'center', gap: 12 }}>
            <RoundButton id="directTalk" icon={talking ? 'mic' : 'micOff'} label={talking ? 'Stop talking' : 'Talk'} off={!talking} onPress={() => void call.toggleTalking()} />
            <RoundButton icon={camera ? 'camera' : 'cameraOff'} label={camera ? 'Stop camera' : 'Share camera'} off={!camera} onPress={() => void call.toggleCamera()} />
            {connected && <RoundButton icon="chat" label={chat ? 'Hide the chat' : 'Show the chat'} onPress={() => setChat(!chat)} />}
            <RoundButton id="directEnd" icon="endCall" label="End the call" fill={colors.end} onPress={onEnd} />
          </View>
        </KeyboardAvoidingView>
      </SafeAreaView>
    </View>
  );
}
