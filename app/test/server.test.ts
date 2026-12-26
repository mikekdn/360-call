// Talks to a private copy of the server (server/serve-viewer.js) and media server on this computer.
// Never point this at a server people use. Needs CALL_TEST_SERVER and CALL_TEST_PASSWORD (room "x6").
import assert from 'node:assert/strict';
import { after, test } from 'node:test';

import { Call, type Phone } from '../src/call/call';
import { emptyLog, lastId, follow, load } from '../src/core/chatLog';
import { CallError, RoomClient } from '../src/core/client';
import { ACROSS, DOWN } from '../src/core/movement';

const { CALL_TEST_SERVER: server = '', CALL_TEST_PASSWORD: password = '' } = process.env;
const options = { skip: !server && 'no test server', timeout: 60_000 };
const client = (device = 'one', room = 'x6', key = password) => new RoomClient(server, room, key, `device-${device}-0123456789abcdef`);
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const until = async (what: string, ready: () => boolean, seconds = 20) => {
  for (const end = Date.now() + seconds * 1000; !ready(); await wait(50)) assert.ok(Date.now() < end, `waited too long for: ${what}`);
};
const quiet: Phone = { startSound() {}, stopSound() {}, startMotion: () => () => {} };
const why = (ask: Promise<unknown>) => ask.then(() => 'worked', (problem: CallError) => problem.why);

after(() => setTimeout(() => process.exit(), 500)); // (the stand-in WebRTC library keeps Node running)

test('getting in', options, async () => {
  assert.equal((await client('one', '-').find('X6')).room, 'x6');
  assert.equal((await client().peek(0, '')).title, 'x6');
  assert.equal(await why(client('one', '-').find('nowhere')), 'notFound');
  assert.equal((await client().whoAmI()).length, 16);
});

test('chat, both ways, while it is being followed', options, async () => {
  const [ann, ben] = [client('ann'), client('ben')];
  let log = load(await ann.latestChat());
  const next = ann.followChat(lastId(log), log.rev);
  await wait(200);
  const { id } = await ben.say('Hello + 100% “ünïcode” 👋', 'Ben');
  log = follow(log, await next);
  assert.equal(log.messages.at(-1)!.text, 'Hello + 100% “ünïcode” 👋');
  assert.notEqual(log.messages.at(-1)!.by, await ann.whoAmI());
  await ann.react(id, '❤️', 'Ann');
  log = follow(log, await ann.followChat(lastId(log), log.rev));
  assert.deepEqual(log.messages.at(-1)!.reactions, { Ann: '❤️' });
  assert.equal(await why(ann.remove(id, 'Ann')), 'server'); // not Ann's to delete
  await ben.remove(id, 'Ben');
  assert.ok(load(await ann.latestChat()).messages.at(-1)!.deleted);
  assert.equal(emptyLog.loaded, false);
  const stop = new AbortController();
  const held = why(ann.followChat(1e9, log.rev, stop.signal));
  setTimeout(() => stop.abort(), 200);
  assert.ok(['cancelled', 'worked'].includes(await held));
});

test('two phones in a call, and the 360 camera', options, async () => {
  const before = lastId(load(await client().latestChat()));
  const ann = new Call(client('ann'), 'Ann', quiet);
  const ben = new Call(client('ben'), 'Ben', quiet);
  try {
    ann.join();
    ben.join();
    // The drawn 360 picture comes in, with its sharp part.
    await until('the 360 camera', () => ann.state.link360 === 'connected' && ben.state.link360 === 'connected');
    await until('the sharp picture', () => !!ann.state.sharp);
    // Each takes a place of its own and receives the other.
    void ann.toggleCamera();
    await until('Ann sending', () => ann.state.sending === 'connected');
    void ben.toggleTalking();
    await until('Ben sending', () => ben.state.sending === 'connected');
    assert.notEqual(ann.state.place, ben.state.place);
    await until('Ben sees Ann', () => ben.state.people.some((one) => one.place === ann.state.place && one.name === 'Ann' && !!one.picture));
    await until('Ann hears Ben', () => ann.state.people.some((one) => one.place === ben.state.place && one.name === 'Ben' && !!one.sound));
    assert.ok(!ann.state.people.some((one) => one.place === ann.state.place), 'nobody meets their own picture');
    // Ben joins his camera to his voice, on the same place.
    const { place } = ben.state;
    void ben.toggleCamera();
    await wait(300);
    await until('Ben sending both', () => ben.state.sending === 'connected');
    assert.equal(ben.state.place, place);

    // One turns the view and the other follows.
    ann.screen = ben.screen = { width: 400, height: 800 };
    ann.drag(-300, 0);
    const turned = ann.aim().yaw;
    await until('Ben following Ann', () => Math.abs(ben.aim().yaw - turned) < 0.01);

    // Follow movement: something moves on the right, and the view goes there for both.
    let moved = 0;
    ben.glance = async () => {
      moved += 1;
      return new Uint8Array(ACROSS * DOWN).fill(90).map((light, i) => (moved % 2 && Math.hypot((i % ACROSS) - 72, Math.floor(i / ACROSS) - 24) < 3 ? 200 : light));
    };
    await wait(2500); // Ann lets go
    ben.toggleFollowing();
    await until('the view on what moves', () => Math.abs(ben.view.yaw - Math.PI / 2) < 0.1);
    await until('Ann following too', () => Math.abs(ann.aim().yaw - Math.PI / 2) < 0.15);

    // Ann leaves, and Ben no longer has her picture.
    const hers = ann.state.place;
    await ann.leave();
    await until('Ann gone', () => !ben.state.people.some((one) => one.place === hers), 30);
  } finally {
    await Promise.all([ann.leave(), ben.leave()]);
  }
  // The chat says who came and went, once each.
  const notes = (await client().latestChat()).messages.filter((one) => one.id > before && one.kind === 'info').map((one) => one.text).sort();
  assert.deepEqual(notes, ['Ann joined the room', 'Ann left the room', 'Ben joined the room', 'Ben left the room']);
});

test('phone to phone: the server only passes the introduction', options, async () => {
  const { DirectCall } = await import('../src/call/direct');
  const host = DirectCall.host(client('ann'), 'Ann', quiet);
  await until('a code', () => !!host.state.code);
  const nobody = DirectCall.join(host.state.code === '100000' ? '100001' : '100000', [client('cat')], 'Cat', quiet);
  await until('an answer about a wrong code', () => /No phone is waiting/.test(nobody.state.words));
  nobody.end();
  const guest = DirectCall.join(host.state.code!, [client('ben')], 'Ben', quiet);
  try {
    await until('both connected', () => host.state.connected && guest.state.connected);
    await until('a way to chat', () => guest.say('Hello'));
    await until('the message', () => host.state.lines.some((one) => one.text === 'Hello' && one.name === 'Ben'));
    host.say('Hi');
    await until('the answer', () => guest.state.lines.some((one) => one.text === 'Hi' && one.name === 'Ann'));
    await guest.toggleTalking();
    await host.toggleCamera();
    await wait(1500);
    const came = async (call: any, kind: string) => { let n = 0; (await call.pc.getStats()).forEach((one: any) => { if (one.type === 'inbound-rtp' && (one.kind ?? one.mediaType) === kind) n += one.packetsReceived ?? 0; }); return n; };
    assert.ok(await came(host, 'audio') > 10, 'Ann hears Ben');
    assert.ok(await came(guest, 'video') > 5, 'Ben sees Ann');
  } finally { host.end(); guest.end(); }
});

test('phone to phone on one Wi-Fi: the QR code is enough', options, async () => {
  const { DirectCall, hostCodeText, readHostCode } = await import('../src/call/direct');
  assert.equal(readHostCode('x6call-direct:300.1.1.1:80:k'), null);
  assert.equal(readHostCode('https://example.com'), null);
  // The two phones' own side, played by one object.
  let offered = '', answered: (answer: string) => void = () => {}, stopped = false;
  const place = { address: '192.168.1.20', port: 40123, key: 'abc123' };
  const wifi = {
    async host(offer: string, tell: (answer: string) => void) { offered = offer; answered = tell; return { ...place, stop() { stopped = true; } }; },
    async open(host: object) { assert.deepEqual(host, place); return offered; },
    async answer(answer: string) { answered(answer); },
  };
  const host = DirectCall.host(null, 'Ann', quiet, wifi);
  await until('a QR code', () => !!host.state.scan);
  assert.equal(host.state.scan, hostCodeText(place));
  const guest = DirectCall.scanned(readHostCode(host.state.scan!)!, 'Ben', quiet, wifi);
  try {
    await until('both connected', () => host.state.connected && guest.state.connected);
    assert.ok(stopped && !host.state.scan);
    await until('a way to chat', () => guest.say('Hello'));
  } finally { host.end(); guest.end(); }
});
