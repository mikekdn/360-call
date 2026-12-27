import * as Crypto from 'expo-crypto';
import * as WebBrowser from 'expo-web-browser';
import { requireOptionalNativeModule } from 'expo';
import { Platform } from 'react-native';

/**
 * Signing in with Google in the phone's own browser sheet. The app is known to Google by a client ID
 * of its own, put in when it is built (app.json, "extra"); the note Google signs is made out to the
 * server's client ID, which is the one the server checks for. Without one there is no such button.
 *
 * It is read from the installed app itself. Constants.expoConfig is the update's own once an update
 * runs, and an update is made from the public code, which holds no client ID.
 */
const installed = requireOptionalNativeModule<{ manifest?: unknown }>('ExponentConstants')?.manifest;
const settings = (typeof installed === 'string' ? JSON.parse(installed) : installed) as { extra?: { google?: { ios?: string; android?: string } } } | undefined;
const ids = settings?.extra?.google ?? {};
export const googleClient = (Platform.OS === 'ios' ? ids.ios : ids.android) ?? '';

const random = () => Array.from(Crypto.getRandomValues(new Uint8Array(32)), (byte) => byte.toString(16).padStart(2, '0')).join('');
const form = (fields: Record<string, string>) => Object.entries(fields).map(([name, value]) => `${name}=${encodeURIComponent(value)}`).join('&');

/** Google's signed note of who this is, or null if they backed out. */
export async function googleToken(server: string): Promise<string | null> {
  const [state, verifier] = [random(), random()];
  // The client ID back to front, which only this app answers to.
  const back = `${googleClient.split('.').reverse().join('.')}:/oauth2redirect`;
  const challenge = (await Crypto.digestStringAsync(Crypto.CryptoDigestAlgorithm.SHA256, verifier, { encoding: Crypto.CryptoEncoding.BASE64 }))
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  const page = `https://accounts.google.com/o/oauth2/v2/auth?${form({ client_id: googleClient, redirect_uri: back, response_type: 'code', scope: 'openid email profile',
    audience: server, state, code_challenge: challenge, code_challenge_method: 'S256' })}`;
  const answer = await WebBrowser.openAuthSessionAsync(page, back);
  if (answer.type !== 'success') return null;
  const said = Object.fromEntries((answer.url.split('?')[1] ?? '').split('#')[0].split('&').map((one) => one.split('=').map(decodeURIComponent)));
  if (said.state !== state || !said.code) return null;
  const swapped = await fetch('https://oauth2.googleapis.com/token', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: form({ client_id: googleClient, redirect_uri: back, grant_type: 'authorization_code', audience: server, code: said.code, code_verifier: verifier }) });
  const { id_token: token } = await swapped.json() as { id_token?: string };
  if (!token) throw new Error(`no note from Google (${swapped.status})`);
  return token;
}
