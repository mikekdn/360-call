import { createAudioPlayer, setAudioModeAsync, type AudioPlayer } from 'expo-audio';
import { useVideoPlayer, VideoView } from 'expo-video';
import { useEffect, useRef, useState } from 'react';
import { FlatList, Image, Modal, Pressable, ScrollView, useWindowDimensions, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { fetched, share, type Attached } from '../app/files';
import type { RoomModel } from '../app/room';
import { fileSize, isPicture, isVideo, length } from '../core/words';
import { Pill, RoundButton, Words } from './look';

/** Gets the file onto this phone; null until it is there. */
function useFetched(room: RoomModel, file: Attached, wanted = true) {
  const [uri, setUri] = useState<string | null>(null);
  useEffect(() => {
    let gone = false;
    if (wanted) void fetched(room.client, file).then((here) => { if (!gone) setUri(here); }, () => {});
    return () => { gone = true; };
  }, [room, file.id, wanted]); // eslint-disable-line react-hooks/exhaustive-deps
  return uri;
}

/** A file in the chat: a picture, a voice message, a video, or a name to tap. */
export function Attachment({ room, file, onHold }: { room: RoomModel; file: Attached; onHold: () => void }) {
  if (file.voice) return <Voice room={room} file={file} onHold={onHold} />;
  if (isPicture(file)) return <Picture room={room} file={file} onHold={onHold} />;
  return <Other room={room} file={file} onHold={onHold} />;
}

function Picture({ room, file, onHold }: { room: RoomModel; file: Attached; onHold: () => void }) {
  const uri = useFetched(room, file);
  const [size, setSize] = useState({ width: 220, height: 165 });
  const [open, setOpen] = useState(false);
  useEffect(() => {
    if (uri) Image.getSize(uri, (width, height) => { const scale = Math.min(240 / width, 240 / height, 1); setSize({ width: width * scale, height: height * scale }); }, () => {});
  }, [uri]);
  return (
    <>
      <Pressable accessibilityRole="imagebutton" accessibilityLabel={file.name} onPress={() => { if (uri) setOpen(true); }} onLongPress={onHold} delayLongPress={350}
        style={{ ...size, borderRadius: 16, overflow: 'hidden', backgroundColor: 'rgba(0, 0, 0, 0.2)' }}>
        {uri && <Image source={{ uri }} style={size} />}
      </Pressable>
      {open && <Viewer room={room} first={file} onClose={() => setOpen(false)} />}
    </>
  );
}

/** A picture over the whole screen, with the room's other pictures a swipe away. Two fingers or a double tap look closer. */
function Viewer({ room, first, onClose }: { room: RoomModel; first: Attached; onClose: () => void }) {
  const { width, height } = useWindowDimensions();
  const edges = useSafeAreaInsets();
  const [all] = useState(() => room.state.log.messages.flatMap((one) => (one.file && isPicture(one.file) ? [one.file] : [])));
  const [at, setAt] = useState(() => Math.max(0, all.findIndex((one) => one.id === first.id)));
  return (
    <Modal onRequestClose={onClose} supportedOrientations={['portrait', 'landscape']} statusBarTranslucent>
      <View style={{ flex: 1, backgroundColor: '#000' }}>
        <FlatList horizontal pagingEnabled data={all} keyExtractor={(one) => one.id} initialScrollIndex={at} getItemLayout={(_, index) => ({ length: width, offset: width * index, index })}
          showsHorizontalScrollIndicator={false} onMomentumScrollEnd={({ nativeEvent }) => setAt(Math.round(nativeEvent.contentOffset.x / width))}
          renderItem={({ item }) => <Close room={room} file={item} width={width} height={height} />} />
        <View style={{ position: 'absolute', left: 0, right: 0, bottom: edges.bottom + 8, flexDirection: 'row', alignItems: 'center', gap: 10, paddingHorizontal: 12 }}>
          <Words faint size={13} lines={1} style={{ flex: 1 }}>{all[at]?.name ?? ''}</Words>
          <Pill label="Save or share" onPress={() => { const file = all[at]; if (file) void fetched(room.client, file).then((uri) => share(uri, file.type)).catch(() => {}); }} />
          <RoundButton icon="close" label="Close" size={44} onPress={onClose} />
        </View>
      </View>
    </Modal>
  );
}

function Close({ room, file, width, height }: { room: RoomModel; file: Attached; width: number; height: number }) {
  const uri = useFetched(room, file);
  const [near, setNear] = useState(false);
  const last = useRef(0);
  const scale = near ? 2.5 : 1;
  const tap = () => { const now = Date.now(); if (now - last.current < 300) setNear(!near); last.current = now; };
  // (Pinching is the phone's own on iPhones; on both, a double tap goes nearer and dragging moves about.)
  return (
    <ScrollView style={{ width, height }} maximumZoomScale={4} minimumZoomScale={1} centerContent nestedScrollEnabled scrollEnabled={near} showsVerticalScrollIndicator={false}>
      <ScrollView horizontal nestedScrollEnabled scrollEnabled={near} showsHorizontalScrollIndicator={false}>
        <Pressable onPress={tap}>{uri && <Image source={{ uri }} resizeMode="contain" style={{ width: width * scale, height: height * scale }} />}</Pressable>
      </ScrollView>
    </ScrollView>
  );
}

function Other({ room, file, onHold }: { room: RoomModel; file: Attached; onHold: () => void }) {
  const [getting, setGetting] = useState(false);
  const [movie, setMovie] = useState<string | null>(null);
  const video = isVideo(file);
  const open = async () => {
    if (getting) return;
    setGetting(true);
    try { const uri = await fetched(room.client, file); if (video) setMovie(uri); else await share(uri, file.type); } catch { room.say('Could not get that file.'); }
    setGetting(false);
  };
  return (
    <>
      <Pressable accessibilityRole="button" accessibilityLabel={file.name} onPress={() => void open()} onLongPress={onHold} delayLongPress={350}>
        <Words size={16} style={{ textDecorationLine: 'underline' }}>{getting ? `Getting the ${video ? 'video' : 'file'}…` : `${video ? '▶' : '📎'} ${file.name} (${fileSize(file.size)})`}</Words>
      </Pressable>
      {movie && <Movie uri={movie} type={file.type} onClose={() => setMovie(null)} />}
    </>
  );
}

function Movie({ uri, type, onClose }: { uri: string; type: string; onClose: () => void }) {
  const edges = useSafeAreaInsets();
  const player = useVideoPlayer(uri, (one) => { one.play(); });
  return (
    <Modal onRequestClose={onClose} supportedOrientations={['portrait', 'landscape']} statusBarTranslucent>
      <View style={{ flex: 1, backgroundColor: '#000' }}>
        <VideoView player={player} style={{ flex: 1 }} contentFit="contain" nativeControls />
        <View style={{ position: 'absolute', top: edges.top + 8, right: 12, flexDirection: 'row', gap: 10 }}>
          <RoundButton icon="save" label="Save or share" size={44} onPress={() => void share(uri, type)} />
          <RoundButton icon="close" label="Close" size={44} onPress={onClose} />
        </View>
      </View>
    </Modal>
  );
}

/** One voice message plays at a time. */
let playing: { player: AudioPlayer; stop: () => void } | null = null;

function Voice({ room, file, onHold }: { room: RoomModel; file: Attached; onHold: () => void }) {
  const [at, setAt] = useState<number | null>(null);
  useEffect(() => () => { if (at !== null) playing?.stop(); }, []); // eslint-disable-line react-hooks/exhaustive-deps
  const toggle = async () => {
    if (at !== null) return playing?.stop();
    playing?.stop();
    try {
      const uri = await fetched(room.client, file);
      // Heard even when the phone is on silent, as it was asked for. In a call the sound is already set up.
      if (!room.state.call) await setAudioModeAsync({ playsInSilentMode: true });
      const player = createAudioPlayer(uri, { updateInterval: 250 });
      const watch = player.addListener('playbackStatusUpdate', (now) => { if (now.didJustFinish) stop(); else setAt(now.currentTime); });
      const stop = () => { watch.remove(); player.remove(); setAt(null); if (playing?.player === player) playing = null; };
      playing = { player, stop };
      setAt(0);
      player.play();
    } catch { room.say('Could not play that voice message.'); }
  };
  return (
    <Pressable accessibilityRole="button" accessibilityLabel="Voice message" onPress={() => void toggle()} onLongPress={onHold} delayLongPress={350}>
      <Words size={16} style={{ fontVariant: ['tabular-nums'] }}>{`${at === null ? '▶' : '❚❚'} Voice message ${at === null ? length(file.voice ?? 0) : `${length(at)} / ${length(file.voice ?? 0)}`}`}</Words>
    </Pressable>
  );
}
