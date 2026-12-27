// Signing in with Google on the server's page, against a copy of the server that this test starts for
// itself, with a stand-in for Google that signs with a key made here.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, generateKeyPairSync, randomBytes, sign as signWith } from 'node:crypto';
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, test } from 'node:test';

import { CallError, RoomClient } from '../src/core/client';
import { collect, googleWay, numberOf } from '../src/core/googleWay';
import type { SignedIn } from '../src/core/models';

const port = 18_000 + Math.floor(Math.random() * 2000);
const server = `http://127.0.0.1:${port}`;
const clientId = '123-web.apps.googleusercontent.com';
const work = mkdtempSync(join(tmpdir(), 'call-google-'));
const users = join(work, 'server', 'users.json');
const { publicKey, privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const plainFetch = globalThis.fetch;
// As the https front in the real set-up passes on what comes from outside.
const front = { 'x-forwarded-for': '203.0.113.7', 'x-forwarded-proto': 'https' };
let running: ReturnType<typeof spawn>;

before(async () => {
  for (const part of ['server', 'viewer']) cpSync(join(__dirname, '../..', part), join(work, part), { recursive: true });
  for (const kept of ['rooms', 'users', 'google', 'mail']) rmSync(join(work, 'server', `${kept}.json`), { force: true });
  const keys = JSON.stringify({ keys: [{ ...publicKey.export({ format: 'jwk' }), kid: 'test' }] });
  writeFileSync(join(work, 'google.cjs'), `const real = fetch; globalThis.fetch = async (url, ...rest) => (String(url).includes('googleapis.com') ? new Response(${JSON.stringify(keys)}) : real(url, ...rest));`);
  running = spawn(process.execPath, ['--require', join(work, 'google.cjs'), 'serve-viewer.js', String(port)], { cwd: join(work, 'server'), stdio: 'ignore' });
  for (let tries = 0; tries < 100 && !(await plainFetch(`${server}/chat/-?google=1`).catch(() => null)); tries++) await new Promise((done) => setTimeout(done, 100));
  globalThis.fetch = ((url: string, asked: RequestInit = {}) => plainFetch(url, { ...asked, headers: { ...asked.headers, ...front } })) as typeof fetch;
});
after(() => { running.kill(); rmSync(work, { recursive: true, force: true }); });

const setGoogle = (settings: object) => writeFileSync(join(work, 'server', 'google.json'), JSON.stringify(settings));
const office = () => new RoomClient(server, '-', '', 'device-one-0123456789abcdef');
const newSecret = () => { const secret = randomBytes(32).toString('hex'); return { secret, sign: createHash('sha256').update(secret).digest('hex') }; };
const page = (sign: string) => fetch(`${server}/google?app=${sign}`);
/** Where the page's button leads. */
const toGoogle = (html: string) => new URL(/href="([^"]+)"/.exec(html)![1].replace(/&amp;/g, '&')).searchParams;
/** Google's note about someone, for the sign-in that [asked] started. */
function note(asked: URLSearchParams, about: object = {}) {
  const now = Math.floor(Date.now() / 1000);
  const part = (what: object) => Buffer.from(JSON.stringify(what)).toString('base64url');
  const text = `${part({ alg: 'RS256', kid: 'test' })}.${part({ iss: 'https://accounts.google.com', aud: clientId, sub: '42', email: 'ann@example.org', email_verified: true, name: 'Ann', iat: now, exp: now + 600, nonce: asked.get('nonce'), ...about })}`;
  return `${text}.${signWith('RSA-SHA256', Buffer.from(text), privateKey).toString('base64url')}`;
}
const back = (state: string, token: string) => fetch(`${server}/google`, { method: 'POST', body: new URLSearchParams({ state, id_token: token }) });
const why = (ask: Promise<unknown>) => ask.then(() => 'worked', (problem: CallError) => `${problem.status} ${problem.message}`);

test('what a server without it says, and what the app then does', async () => {
  setGoogle({});
  assert.match((googleWay(await office().google(), '') as { missing: string }).missing, /switched on/);
  setGoogle({ clientId });
  const server = await office().google();
  assert.deepEqual(server, { clientId, app: false });
  assert.match((googleWay(server, '') as { missing: string }).missing, /for the app on this server/);
  assert.equal(googleWay(server, '123-iphone.apps.googleusercontent.com'), 'own');
  assert.notEqual(googleWay(server, '456-iphone.apps.googleusercontent.com'), 'own'); // of another Google project
  assert.equal(googleWay({ clientId }, '123-iphone.apps.googleusercontent.com'), 'own'); // an older server
  assert.equal((await page(newSecret().sign)).status, 404);
});

test('signing in on the page, while the app waits', async () => {
  setGoogle({ clientId, app: true });
  assert.equal(googleWay(await office().google(), ''), 'page');
  const { secret, sign } = newSecret();
  const stop = new AbortController();
  const html = await (await page(sign)).text();
  assert.ok(html.includes(`<b>${numberOf(sign)}</b>`));
  assert.ok(!html.includes(secret));
  const asked = toGoogle(html);
  assert.equal(asked.get('redirect_uri'), `https://127.0.0.1:${port}/call/google`);
  assert.equal(asked.get('client_id'), clientId);

  // A new account waits for the owner, as with registering.
  const first = why(collect(() => office().collectGoogle(secret, stop.signal), stop.signal));
  await new Promise((done) => setTimeout(done, 200));
  assert.equal((await back(asked.get('state')!, note(asked))).status, 200);
  assert.match(await first, /^403 .*waiting to be approved/);
  assert.equal((await back(asked.get('state')!, note(asked, { sub: '43' }))).status, 400); // only once

  await approve();
  const signIn = await signInAgain();
  const got = await office().collectGoogle(signIn.secret) as SignedIn;
  assert.equal(got.name, 'Ann');
  assert.deepEqual(got.rooms.map((room) => room.name), ['x6']);
  assert.deepEqual(await new RoomClient(server, '-', got.key, '').accountRooms(), got.rooms);
  // Asked again, because the first answer was lost: a new key, and the lost one no longer works.
  const again = await office().collectGoogle(signIn.secret) as SignedIn;
  assert.match(await why(new RoomClient(server, '-', got.key, '').accountRooms()), /^401/);
  assert.equal(await why(new RoomClient(server, '-', again.key, '').accountRooms()), 'worked');
});

test('what does not sign anyone in', async () => {
  const { secret, sign } = newSecret();
  assert.deepEqual(await office().collectGoogle(secret), { waiting: true, opened: false });
  const asked = toGoogle(await (await page(sign)).text());
  const state = asked.get('state')!;
  assert.equal((await back('made-up', note(asked))).status, 400);
  assert.equal((await back(state, note(asked, { nonce: 'of another sign-in' }))).status, 400);
  assert.equal((await back(state, note(asked, { aud: 'another.apps.googleusercontent.com' }))).status, 400);
  assert.equal((await back(state, `${note(asked).slice(0, -8)}AAAAAAAA`)).status, 400);
  assert.deepEqual(await office().collectGoogle(sign), { waiting: true, opened: false }); // (what the page's address holds is no secret)
  assert.equal((await fetch(`${server}/google?app=short`)).status, 400);
  // A request the phone let go of is no answer: the app asks again.
  let times = 0;
  const lost = async () => { if (times++ < 2) throw new CallError(times > 1 ? 'cancelled' : 'unreachable', ''); return { name: 'Ann', key: 'u.x', rooms: [] }; };
  assert.equal((await collect(lost, new AbortController().signal, 1, 1))!.name, 'Ann');
  const stop = new AbortController();
  const waiting = collect(() => office().collectGoogle(secret, stop.signal), stop.signal);
  setTimeout(() => stop.abort(), 200);
  assert.equal(await waiting, null);
  // One address cannot fill it up for the others.
  const answers = await Promise.all(Array.from({ length: 12 }, async () => (await page(newSecret().sign)).status));
  assert.ok(answers.includes(503));
});

/** As the owner does on the admin page: from this computer, not from outside. */
async function approve() {
  const [id] = Object.keys(JSON.parse(readFileSync(users, 'utf8')));
  const answer = await plainFetch(`${server}/admin/user`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, rooms: ['x6'] }) });
  assert.equal(answer.status, 200);
}
async function signInAgain() {
  const { secret, sign } = newSecret();
  const asked = toGoogle(await (await page(sign)).text());
  assert.equal((await back(asked.get('state')!, note(asked))).status, 200);
  return { secret };
}
