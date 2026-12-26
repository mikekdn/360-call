// Puts test/webrtc.ts in the place of the phones' WebRTC library.
import { registerHooks } from 'node:module';
const stand = new URL('./webrtc.ts', import.meta.url).href;
registerHooks({ resolve: (name, context, next) => (name === 'react-native-webrtc' ? { url: stand, shortCircuit: true } : next(name, context)) });
