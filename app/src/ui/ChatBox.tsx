import { AudioModule, AudioQuality, getRecordingPermissionsAsync, IOSOutputFormat, requestRecordingPermissionsAsync, setAudioModeAsync, type RecordingOptions } from 'expo-audio';
import * as DocumentPicker from 'expo-document-picker';
import * as ImagePicker from 'expo-image-picker';
import { useMemo, useRef, useState } from 'react';
import { PanResponder, View } from 'react-native';

import type { Outgoing } from '../app/files';
import type { RoomModel } from '../app/room';
import { sounds } from '../app/sounds';
import { log } from '../core/log';
import { useStore } from '../core/store';
import { GROWS, SHAKES } from '../core/words';
import { cards } from '../app/cards';
import { colors, Field, Icon, Like, RoundButton, Words } from './look';

/** Speech, small, in the form every phone and browser plays. */
const SPEECH: RecordingOptions = {
  extension: '.m4a', sampleRate: 44100, numberOfChannels: 1, bitRate: 64000,
  android: { outputFormat: 'mpeg4', audioEncoder: 'aac' },
  ios: { outputFormat: IOSOutputFormat.MPEG4AAC, audioQuality: AudioQuality.MEDIUM, linearPCMBitDepth: 16, linearPCMIsBigEndian: false, linearPCMIsFloat: false },
  web: {},
};
const stamp = () => new Date().toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15);

/** The box to write in, with what can be attached beside it. One button does two jobs: a like while nothing is typed, Send once there is text. */
export function ChatBox({ room, onHold }: { room: RoomModel; onHold: (since: number | null) => void }) {
  const { draft, editing, replyingTo } = useStore(room);
  const [writing, setWriting] = useState(false);
  const hasText = !!draft.trim();

  const sendPicked = async (picked: ImagePicker.ImagePickerResult) => {
    for (const one of picked.assets ?? []) {
      const video = one.type === 'video';
      const type = one.mimeType ?? (video ? 'video/mp4' : 'image/jpeg');
      await room.sendFile({ uri: one.uri, type, name: one.fileName ?? `${stamp()}.${type.split('/')[1].replace('jpeg', 'jpg').replace('quicktime', 'mov')}` });
    }
  };
  const failed = (problem: Error) => { log.note('files', `picking: ${problem.message}`); room.say('That did not work.'); };
  // (Pictures are written anew as JPEG, which also leaves out where they were taken.)
  const library = () => ImagePicker.launchImageLibraryAsync({ mediaTypes: ['images', 'videos'], quality: 0.85, exif: false, allowsMultipleSelection: true, selectionLimit: 10,
    preferredAssetRepresentationMode: ImagePicker.UIImagePickerPreferredAssetRepresentationMode.Compatible, videoExportPreset: ImagePicker.VideoExportPreset.H264_1280x720 }).then(sendPicked).catch(failed);
  const file = () => DocumentPicker.getDocumentAsync({ copyToCacheDirectory: true }).then(async (picked) => {
    for (const one of picked.assets ?? []) await room.sendFile({ uri: one.uri, name: one.name, type: one.mimeType ?? 'application/octet-stream' });
  }).catch(failed);
  const photo = async () => {
    // The camera is one at a time: sharing it in the call has to stop first.
    if (room.state.call?.state.camera) return room.say('Stop sharing your camera in the call first.');
    if (!(await ImagePicker.requestCameraPermissionsAsync()).granted) return room.say('The camera is not allowed.');
    await ImagePicker.launchCameraAsync({ mediaTypes: ['images', 'videos'], quality: 0.85, exif: false, videoMaxDuration: 30 }).then(sendPicked).catch(failed);
  };
  const attach = () => cards.show({ choices: [
    { label: 'Photo or video', press: () => { cards.close(); setTimeout(library, 350); } },
    { label: 'File', press: () => { cards.close(); setTimeout(file, 350); } },
    { label: 'Cancel', press: () => cards.close() },
  ] });

  return (
    <View style={{ gap: 6, paddingTop: 6 }}>
      {(editing || replyingTo) && (
        <View style={{ flexDirection: 'row', alignItems: 'center', gap: 8, borderRadius: 16, paddingLeft: 14, padding: 6, backgroundColor: 'rgba(255, 255, 255, 0.12)' }}>
          <Words faint size={13} lines={1} style={{ flex: 1 }}>{editing ? 'Changing your message' : `Replying to ${room.isMine(replyingTo!) ? 'yourself' : replyingTo!.name}: ${replyingTo!.file ? `📎 ${replyingTo!.file.name}` : replyingTo!.text}`}</Words>
          <RoundButton icon="close" label="Stop replying" size={28} onPress={() => room.reply(null)} />
        </View>
      )}
      <View style={{ flexDirection: 'row', alignItems: 'flex-end', gap: 6 }}>
        {!(writing && hasText) && <>
          <RoundButton id="attach" icon="attach" label="Attach a file or picture" size={40} fill={colors.glass} onPress={attach} />
          <RoundButton id="photo" icon="photo" label="Take a photo or a short video and send it" size={40} fill={colors.glass} onPress={() => void photo()} />
          <Microphone room={room} />
        </>}
        <Field testID="message" placeholder="Message" autoCapitalize="sentences" autoCorrect multiline maxLength={500} style={{ flex: 1, minHeight: 40, maxHeight: 120 }} value={draft}
          onChangeText={room.write} onFocus={() => setWriting(true)} onBlur={() => setWriting(false)} />
        {hasText ? <RoundButton id="send" icon="send" label="Send" size={40} fill={colors.blue} onPress={() => void room.send()} /> : <LikeButton room={room} onHold={onHold} />}
      </View>
    </View>
  );
}

/** A press sends the room's like. Held, it grows; held too long it shakes, pops and sends nothing; sliding off lets it go too. */
function LikeButton({ room, onHold }: { room: RoomModel; onHold: (since: number | null) => void }) {
  const fingers = useMemo(() => {
    let since = 0;
    let pop: ReturnType<typeof setTimeout> | undefined;
    const end = (send: boolean) => {
      clearTimeout(pop);
      if (since && send) void room.sendLike((Date.now() - since) / 1000);
      since = 0;
      onHold(null);
    };
    return PanResponder.create({
      onStartShouldSetPanResponder: () => true,
      onPanResponderTerminationRequest: () => false,
      onPanResponderGrant: () => { since = Date.now(); onHold(since); pop = setTimeout(() => { if (since) { end(false); sounds.pop(); } }, (GROWS + SHAKES) * 1000); },
      onPanResponderRelease: (_, { dx, dy }) => end(Math.hypot(dx, dy) < 60),
      onPanResponderTerminate: () => end(false),
    });
  }, [room, onHold]);
  return <View testID="like" accessible accessibilityRole="button" accessibilityLabel="Send a like" {...fingers.panHandlers} style={{ width: 44, height: 40, borderRadius: 20, backgroundColor: colors.glass, alignItems: 'center', justifyContent: 'center' }}><Like like={room.room.like} size={24} /></View>;
}

/** Held to record and let go to send; sliding away before letting go throws it away. */
function Microphone({ room }: { room: RoomModel }) {
  const [recording, setRecording] = useState(false);
  const now = useRef<{ stop: boolean; send: boolean } | null>(null);

  const record = async (hold: { stop: boolean; send: boolean }) => {
    let allowed = await getRecordingPermissionsAsync();
    if (!allowed.granted) {
      allowed = await requestRecordingPermissionsAsync();
      return room.say(allowed.granted ? 'Now hold the microphone to record a voice message.' : 'The microphone is not allowed, so nothing can be recorded.');
    }
    const inCall = !!room.state.call;
    if (!inCall) await setAudioModeAsync({ allowsRecording: true, playsInSilentMode: true });
    const recorder = new AudioModule.AudioRecorder(SPEECH);
    try {
      await recorder.prepareToRecordAsync();
      if (hold.stop) return;
      recorder.record();
      setRecording(true);
      room.say('Recording… let go to send, slide away to cancel.');
      const from = Date.now();
      while (!hold.stop && Date.now() - from < 5 * 60_000) await new Promise((done) => setTimeout(done, 50));
      await recorder.stop();
      const seconds = (Date.now() - from) / 1000;
      if (!hold.send) return room.say('Recording thrown away.');
      if (seconds < 0.7 || !recorder.uri) return room.say('Hold the microphone to record a voice message.');
      const file: Outgoing = { uri: recorder.uri, name: 'voice.m4a', type: 'audio/mp4', voice: Math.max(1, Math.round(seconds)) };
      await room.sendFile(file);
    } catch (problem) {
      log.note('files', `voice: ${(problem as Error)?.message}`);
      room.say('The microphone could not record.');
    } finally {
      setRecording(false);
      if (!inCall) await setAudioModeAsync({ allowsRecording: false, playsInSilentMode: false }).catch(() => {});
    }
  };

  const fingers = useMemo(() => {
    const end = (send: boolean) => { if (now.current) Object.assign(now.current, { stop: true, send }); now.current = null; };
    return PanResponder.create({
      onStartShouldSetPanResponder: () => true,
      onPanResponderTerminationRequest: () => false,
      onPanResponderGrant: () => { now.current = { stop: false, send: false }; void record(now.current); },
      onPanResponderRelease: (_, { dx, dy }) => end(Math.abs(dx) < 50 && Math.abs(dy) < 50),
      onPanResponderTerminate: () => end(false), // the phone took the touch away: nothing is sent
    });
  }, [room]); // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <View testID="voice" accessible accessibilityRole="button" accessibilityLabel="Hold to record a voice message" {...fingers.panHandlers}
      style={{ width: 40, height: 40, borderRadius: 20, backgroundColor: recording ? colors.end : colors.glass, transform: [{ scale: recording ? 1.15 : 1 }], alignItems: 'center', justifyContent: 'center' }}><Icon name="mic" size={20} /></View>
  );
}
