// Stands in for the phones' WebRTC library, so that the shared call code can run on a computer.
import wrtc from '@roamhq/wrtc';

const { RTCVideoSource, RTCAudioSource } = (wrtc as any).nonstandard;
export const { MediaStream, RTCPeerConnection } = wrtc as any;
export const RTCRtpSender = undefined;

/** A made-up camera (a grey that gets lighter) and microphone (silence). */
export const mediaDevices = {
  async getUserMedia(asked: { audio?: unknown; video?: unknown }) {
    const source = asked.video ? new RTCVideoSource() : new RTCAudioSource();
    const track = source.createTrack();
    let n = 0;
    const timer = setInterval(() => {
      if (track.readyState === 'ended') return clearInterval(timer);
      n += 1;
      if (asked.video) source.onFrame({ width: 320, height: 240, data: new Uint8ClampedArray(320 * 240 * 1.5).fill(64 + (n % 128)) });
      else source.onData({ samples: new Int16Array(480), sampleRate: 48000 });
    }, asked.video ? 33 : 10);
    return new MediaStream([track]);
  },
};
