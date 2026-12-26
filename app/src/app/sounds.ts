import { createAudioPlayer, type AudioPlayer } from 'expo-audio';

const files = {
  ping: require('../../assets/sounds/ping.wav') as number,
  pop: require('../../assets/sounds/pop.wav') as number,
  ring: require('../../assets/sounds/ring.wav') as number,
  alarm: require('../../assets/sounds/alarm.wav') as number,
};
const players: Partial<Record<keyof typeof files, AudioPlayer>> = {};

/** The app's own small sounds. They must never be what breaks something, so a phone that will not play one is let be. */
function play(which: keyof typeof files, loop = false) {
  try {
    const player = players[which] ??= createAudioPlayer(files[which]);
    player.loop = loop;
    void player.seekTo(0);
    player.play();
  } catch { /* silence, then */ }
}
export const sounds = {
  ping: () => play('ping'),
  pop: () => play('pop'),
  alarm: () => play('alarm'),
  startRinging: () => play('ring', true),
  stopRinging: () => { try { players.ring?.pause(); } catch { /* not playing */ } },
};
