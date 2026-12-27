import assert from 'node:assert/strict';
import { test } from 'node:test';

import { readRoomLink, readServer } from '../src/core/address';
import { addOlder, follow, load, rowsOf, staleNotices } from '../src/core/chatLog';
import { LookAround, MotionAim, SharedLook } from '../src/core/look';
import { fills, FitSize } from '../src/core/fit';
import { CallError } from '../src/core/client';
import { isOnline, onlineLine } from '../src/core/online';
import { mayLook, mayRestart } from '../src/core/updating';
import { before } from '../e2e/undo-update.mjs';
import { planSharp } from '../src/core/sharp';
import { opens } from '../src/core/childLock';
import { ACROSS, DOWN, Follower, isBlack, shortTurn, whereItMoves } from '../src/core/movement';
import { hereToo } from '../src/core/words';

const near = (a: number, b: number, by = 1e-6) => assert.ok(Math.abs(a - b) <= by, `${a} is not ${b}`);

test('the sharp picture says where it was taken from', () => {
  for (const [yaw, pitch, tanH, tanV] of [[0, 0, 0.4, 0.8], [2.5, -0.7, 1.4, 0.7], [-9, 1.5, 0.3, 0.3], [Math.PI, 0.2, 5, 5]]) {
    const [width, height, strip, atYaw, atPitch, tanX, tanY, first, second] = planSharp({ yaw, pitch, tanH, tanV });
    // Read back the way the apps and the web page read it.
    const lit = [...first.toString(2).padStart(16, '0'), ...second.toString(2).padStart(16, '0')].map(Number);
    assert.equal(lit.length, 32);
    const number = (from: number, to: number) => parseInt(lit.slice(from, to).join(''), 2);
    const even = (from: number, to: number) => 1 - (lit.slice(from, to).reduce((sum, one) => sum + one, 0) % 2);
    assert.deepEqual([lit[30], lit[31]], [even(0, 12), even(12, 30)]);
    assert.ok(Math.abs((number(0, 12) / 4096) * 2 * Math.PI - Math.PI - atYaw) < 1e-9 && Math.abs(Math.sin(atYaw - yaw)) < 0.001);
    assert.ok(Math.abs((number(12, 23) / 2047) * Math.PI - Math.PI / 2 - atPitch) < 1e-9 && Math.abs(atPitch - pitch) < 0.001);
    assert.ok(Math.abs(Math.tan(((number(23, 30) + 20) * Math.PI) / 360) - tanX) < 1e-9);
    // It covers the screens, or as much as the strip can say.
    if (tanH < 3) assert.ok(tanX >= tanH && tanY >= tanV);
    assert.ok(Math.abs(tanY / tanX - (height - strip) / width) < 1e-9);
  }
});

test('the whole 360 picture fits the connection', () => {
  const fit = new FitSize({ width: 1920, height: 960 });
  assert.equal(fit.look(null).width, 1920);
  assert.equal(fit.look(2_000_000).width, 1440);
  assert.deepEqual([6e6, 6e6, 1e6, 6e6, 6e6, 6e6].map((room) => fit.look(room).width), [1440, 1440, 1440, 1440, 1440, 1920]);
});

test('server addresses', () => {
  const cases: [string, string | null][] = [
    ['call.example.org', 'https://call.example.org'],
    [' https://Call.Example.org/call/ ', 'https://call.example.org'],
    ['http://call.example.org', 'https://call.example.org'], // a public name is never reached in the clear
    ['call.example.org:443', 'https://call.example.org'],
    ['192.168.1.50', 'http://192.168.1.50:8080'],
    ['http://192.168.1.50:9000/?room=x6', 'http://192.168.1.50:9000'],
    ['home', 'http://home:8080'],
    ['home-pc.local', 'http://home-pc.local:8080'],
    ['', null], ['two words', null], ['https://user:secret@call.example.org', null], ['a%40b.com', null], ['http://', null], ['::', null],
  ];
  for (const [typed, site] of cases) assert.equal(readServer(typed), site, typed);
});

test('room links', () => {
  const key = '0123456789abcdef.AbC-_123';
  assert.deepEqual(readRoomLink(`Join us: https://call.example.org/call/#k=${key} tonight`), { server: 'https://call.example.org', room: null, key });
  assert.deepEqual(readRoomLink('https://call.example.org/call/?room=x6#k=a%2Bb'), { server: 'https://call.example.org', room: 'x6', key: 'a+b' });
  assert.deepEqual(readRoomLink('http://192.168.1.50:8080/?room=x6'), { server: 'http://192.168.1.50:8080', room: 'x6', key: '' });
  assert.equal(readRoomLink('https://call.example.org/call/'), null);
  assert.equal(readRoomLink('hello'), null);
});

test('dragging, pinching and gliding', () => {
  const view = new LookAround();
  view.drag(100, 0, 900);
  near(view.yaw, (-100 * (Math.PI / 2)) / 900);
  view.drag(0, 100_000, 900);
  near(view.pitch, Math.PI / 2 - 0.01);
  view.pinch(2);
  assert.equal(view.fov, 45);
  view.pinch(100);
  assert.equal(view.fov, 30);
  view.pinch(0.01);
  assert.equal(view.fov, 120);
  view.yaw = 3;
  for (let now = 10; now < 11; now += 1 / 60) view.follow({ yaw: -3, pitch: 0.5, changedAt: 10, arriveAt: 10.5 }, now);
  near(view.yaw, 2 * Math.PI - 3); // the short way round
  near(view.pitch, 0.5);
});

test('following a pan: one steady movement, watched from a little further back', () => {
  const view = new LookAround();
  const look = new SharedLook('me');
  const hear = (yaw: number, now: number) => look.hear({ version: 1, viewers: 2, yaw, pitch: 0, holder: { id: 'other', name: 'Ben' } }, now, false);
  const steps: number[] = [];
  let widest = 0;
  hear(0, 5);
  for (let frame = 0; frame < 360; frame++) { // 6 seconds; the direction comes five times a second for 3 of them
    const now = 10 + frame / 60;
    if (frame % 12 === 0 && frame < 180) hear((frame / 12 + 1) * 0.1, now);
    const before = view.yaw;
    view.follow(look.follows(now, false) ? look.aim : null, now);
    if (frame > 30 && frame < 180) steps.push(view.yaw - before);
    widest = Math.max(widest, view.drawnTanV);
  }
  near(view.yaw, 1.5);
  assert.ok(Math.max(...steps) < 2 * Math.min(...steps), `lunges: ${Math.min(...steps)} to ${Math.max(...steps)}`);
  assert.ok(widest > 1.3 * view.tanV, `drew back to ${widest}`);
  assert.ok(Math.abs(view.drawnTanV - view.tanV) < 0.01); // and close again at the end
  const short = new LookAround(); // a small turn does not draw back
  for (let now = 20; now < 21; now += 1 / 60) { short.follow({ yaw: 0.15, pitch: 0, changedAt: 20, arriveAt: 20.2 }, now); assert.equal(short.drawnTanV, short.tanV); }
});

test('notices in the chat: only the latest of each kind about someone', () => {
  const say = (id: number, text: string, kind: 'info' | 'chat' = 'info') => ({ id, name: 'x', text, kind });
  const texts = ['Ben joined the room', 'Ben left the room', 'Ben joined the room', 'Anna joined the room', 'Ben is now called Benny', 'Benny left the room', 'Benny started recording the call',
    'The room is now locked', 'Benny stopped recording', 'The room is now locked', 'Benny is back in the room'];
  const messages = [...texts.map((text, n) => say(n + 1, text)), say(20, 'Ben joined the room', 'chat')];
  assert.deepEqual([...staleNotices(messages)].sort((a, b) => a - b), [1, 2, 3, 6, 7, 8]);
  const rows = rowsOf({ messages, rev: 0, more: false, loaded: true }, {}, new Set(), () => false);
  assert.deepEqual(rows.flatMap((row) => (row.is === 'message' ? [row.message.id] : [])), [4, 5, 9, 10, 11, 20]);
});

test('looking around by moving the phone', () => {
  const view = new LookAround();
  Object.assign(view, { yaw: 1, pitch: 0.2 });
  const motion = new MotionAim();
  const back = (heading: number, up = 0) => ({ x: Math.sin(heading) * Math.cos(up), y: Math.cos(heading) * Math.cos(up), z: Math.sin(up) });
  motion.hear(back(0.7), view);
  near(motion.looking(view).yaw, 1); // switching on does not swing the view
  near(motion.looking(view).pitch, 0.2);
  for (let n = 0; n < 100; n++) motion.hear(back(1.2, 0.4), view);
  near(motion.looking(view).yaw, 1.5); // turning right looks right
  near(motion.looking(view).pitch, 0.6);
});

test('the shared view: my turn is sent once and held', () => {
  const look = new SharedLook('me');
  assert.deepEqual(look.tick(0, { yaw: 0, pitch: 0 }, false), {}); // still watching
  assert.equal(look.finished(0.1), null);
  look.turnedByMe = true;
  assert.deepEqual(look.tick(0.2, { yaw: 1, pitch: 0 }, false), { yaw: 1, pitch: 0 });
  look.turnedByMe = true; // moved again while the first is on its way
  assert.equal(look.tick(0.3, { yaw: 2, pitch: 0 }, false), null);
  look.finished(0.35);
  assert.equal(look.tick(0.4, { yaw: 2, pitch: 0 }, false)?.yaw, 2); // the last move is not lost
  assert.ok(look.iSteer(1));
});

test('the shared view: someone else steers', () => {
  const look = new SharedLook('me');
  const other = { version: 5, yaw: 1, pitch: 0, holder: { id: 'you', name: 'Ben' } };
  assert.equal(look.hear(other, 0, false).say, 'Ben is turning the view.');
  assert.equal(look.hear(other, 0, false).say, undefined); // said once
  assert.ok(look.follows(0, true));
  look.willClaim(2);
  assert.equal(look.hear(other, 3, true).stopMotion, undefined); // the old holder is still named for a moment
  assert.equal(look.hear(other, 7, true).stopMotion, true);
  assert.equal(look.hear({ ...other, holder: { ...other.holder, locked: true } }, 8, true).say, 'Ben has locked the view.');
  const mine = new SharedLook('me');
  mine.begin({}, 0);
  assert.equal(mine.begin({ claim: true }, 0.1), null);
  assert.deepEqual(mine.finished(0.2), { claim: true }); // waited for the request in flight
});

test('the chat stays in step', () => {
  const said = (id: number, text = 'hi') => ({ id, name: 'Ben', text });
  let log = load({ messages: [1, 2, 3].map((id) => said(id)), rev: 7, more: true });
  log = follow(log, { messages: [said(3), said(4)], edits: [{ ...said(2, ''), deleted: true }], rev: 9 });
  assert.deepEqual(log.messages.map((one) => one.id), [1, 2, 3, 4]);
  assert.ok(log.messages[1].deleted);
  log = addOlder(log, { messages: [said(0), said(1)], more: false });
  assert.deepEqual([log.messages[0].id, log.messages.length, log.more, log.rev], [0, 5, false, 9]);
});

test('follow movement turns to where something moves', () => {
  const still = new Uint8Array(ACROSS * DOWN).fill(90);
  const blob = (cx: number, cy: number) => still.map((light, i) => {
    const apart = Math.abs((i % ACROSS) - cx);
    return Math.hypot(Math.min(apart, ACROSS - apart), Math.floor(i / ACROSS) - cy) < 3 ? 200 : light;
  });
  const ahead = { yaw: 0, pitch: 0 };
  assert.equal(whereItMoves(still, still, ahead), null);
  assert.equal(whereItMoves(still.map(() => 200), still, ahead), null); // a light went on
  const right = whereItMoves(blob(72, 24), still, ahead)!.away!;
  near(right.yaw, Math.PI / 2, 0.05);
  near(right.pitch, 0, 0.05);
  const behind = whereItMoves(blob(0, 16), still, ahead)!.away!; // across the join behind the camera
  near(Math.abs(behind.yaw), Math.PI, 0.05);
  near(behind.pitch, 0.5, 0.08);
  const inView = whereItMoves(blob(48, 24), still, ahead)!;
  assert.equal(inView.away, null);
  assert.equal(inView.here, 0); // a fan
  assert.ok(whereItMoves(blob(48, 24), still, ahead, [{ ...ahead, wide: 0.2, tall: 0.4 }])!.here > 0); // a person
  near(shortTurn(3, -3), 2 * Math.PI - 6);
  assert.ok(isBlack(new Uint8Array(100).fill(16)) && !isBlack(still) && !isBlack(new Uint8Array()));
});

test('follow movement changes scene slowly, stays with people and pans smoothly', () => {
  const place = (yaw: number, weight = 10) => ({ yaw, pitch: 0, weight });
  const run = (follower: Follower, from: { yaw: number; pitch: number }, start: number, length: number, found: (time: number) => ReturnType<typeof whereItMoves>) => {
    let aim = from, fastest = 0;
    for (let i = 0; i < length * 60; i++) {
      const time = start + i / 60;
      if (i % 24 === 0) follower.hear(found(time), aim, time);
      const next = follower.step(aim, 1 / 60, time);
      if (next) { fastest = Math.max(fastest, Math.abs(next.yaw - aim.yaw) * 60); aim = next; }
    }
    return { aim, fastest };
  };
  const ahead = { yaw: 0, pitch: 0 };
  const beside = (time: number, here = 0) => ({ near: null, away: place(1.5), here });
  assert.equal(run(new Follower(), ahead, 100, 2, beside).aim.yaw, 0); // someone walked past
  const there = run(new Follower(), ahead, 100, 8, (time) => (time < 103 ? beside(time) : null));
  near(there.aim.yaw, 1.5, 0.01);
  near(there.fastest, 0.6, 0.02);
  assert.equal(run(new Follower(), ahead, 100, 20, (time) => beside(time, 6)).aim.yaw, 0); // a person moves in view: it stays
  near(run(new Follower(), ahead, 100, 4, () => ({ near: place(0.4), away: null, here: 0 })).aim.yaw, 0.4, 0.01); // keeps up within a scene
  const follower = new Follower(); // a scene is shown for five seconds
  const first = run(follower, ahead, 100, 8, (time) => (time < 103 ? beside(time) : null)).aim;
  near(first.yaw, 1.5, 0.01);
  const back = () => ({ near: null, away: place(-0.5), here: 0 });
  near(run(follower, first, 108, 3, back).aim.yaw, 1.5, 0.01);
  near(run(follower, first, 111, 11, back).aim.yaw, -0.5, 0.01);
});

test('the child lock opens with two opposite corners only', () => {
  const screen = { width: 400, height: 800 };
  assert.ok(opens([{ x: 20, y: 30 }, { x: 390, y: 780 }], screen));
  assert.ok(opens([{ x: 390, y: 30 }, { x: 10, y: 780 }], screen));
  assert.ok(!opens([{ x: 20, y: 30 }], screen));
  assert.ok(!opens([{ x: 20, y: 30 }, { x: 390, y: 30 }], screen)); // the same edge
  assert.ok(!opens([{ x: 20, y: 30 }, { x: 390, y: 780 }, { x: 200, y: 400 }], screen)); // a whole hand
});

test('the log keeps secrets and addresses out, stays small and says repeats once', async () => {
  const { Log, cleaned } = await import('../src/core/log');
  assert.equal(cleaned('failed https://a.example.org/chat/x?y=1 at 192.168.1.20:8080 or fe80::1:2:3:4 or my.house.duckdns.org:443'),
    'failed <address> at <address> or <address> or <address>');
  assert.equal(cleaned('key 0123456789abcdef0123456789abcdef'), 'key <key>');
  assert.equal(cleaned('360 in: 1920x960 H264, sound, 30 frames/s, 4.0 Mbit/s'), '360 in: 1920x960 H264, sound, 30 frames/s, 4.0 Mbit/s');
  const log = new Log();
  let file = '';
  log.keep = (text, fresh) => { file = fresh ? text : file + text; };
  log.begin('old line\n');
  for (let n = 0; n < 5; n++) log.note('server', 'not reached');
  log.note('call', 'joined');
  assert.match(log.text(), /^old line\n.*server: not reached\n.*4 more times\)\n.*call: joined$/);
  for (let n = 0; n < 5000; n++) log.note('call', `line ${n}`);
  assert.ok(file.length < 70_000 && file.endsWith('line 4999\n'));
  assert.ok(file === `${log.text()}\n`);
});

test('an update is never fetched during a call, and a restart waits for the list of rooms', () => {
  const [idle, inRoom, inCall, baby] = [{ call: false, room: false }, { call: false, room: true }, { call: true, room: true }, { call: true, room: false }];
  assert.deepEqual([idle, inRoom, inCall, baby].map((busy) => mayLook(busy, 11 * 60_000)), [true, true, false, false]);
  assert.equal(mayLook(idle, 60_000), false);
  assert.deepEqual([idle, inRoom, inCall, baby].map(mayRestart), [true, false, false, false]);
});

test('undoing goes one update further back each time, and ends at the code as installed', () => {
  const [newer, older] = [1, 2].map((one) => ({ group: `${one}`.repeat(8) + '-0000-4000-8000-000000000000', message: `"change ${one}" (1 hour ago)` }));
  const back = { group: '3'.repeat(8) + '-0000-4000-8000-000000000000', message: `"Back to ${older.group}" (now)` };
  assert.equal(before([newer, older]), older.group);
  assert.equal(before([back, newer, older]), 'installed');
  assert.equal(before([newer]), 'installed');
  assert.equal(before([{ group: 'x', message: '', isRollBackToEmbedded: true }, newer]), null);
  assert.equal(before([]), null);
});

test('a server is online if it answers anything, and offline only after two tries', async () => {
  const asked = (...answers: (CallError | null)[]) => { let times = 0; return { ask: async () => { const problem = answers[times++]; if (problem) throw problem; }, times: () => times }; };
  const [lost, noOneBehind, refused, busy] = [new CallError('unreachable', ''), new CallError('server', '', 0, 502), new CallError('refused', '', 0, 401), new CallError('shutOut', '', 60, 429)];
  const tries = async (...answers: (CallError | null)[]) => { const server = asked(...answers); return [await isOnline(server.ask, 1), server.times()]; };
  assert.deepEqual(await tries(null), [true, 1]);
  assert.deepEqual(await tries(refused), [true, 1]);
  assert.deepEqual(await tries(busy), [true, 1]);
  assert.deepEqual(await tries(lost, null), [true, 2]);
  assert.deepEqual(await tries(lost, lost), [false, 2]);
  assert.deepEqual(await tries(noOneBehind, noOneBehind), [false, 2]);
});

test('one line says how all servers are', () => {
  const [a, b] = [{ name: 'a.example.org' }, { name: 'b.example.org' }];
  const [on, off] = [{ is: 'online' as const }, { is: 'offline' as const }];
  assert.equal(onlineLine([]), null);
  assert.deepEqual(onlineLine([a]), { text: 'Checking the server…' });
  assert.equal(onlineLine([{ ...a, ...on }])!.text, 'Server online');
  assert.equal(onlineLine([{ ...a, ...off }])!.text, 'Server offline');
  assert.equal(onlineLine([{ ...a, ...on }, b])!.is, undefined);
  assert.equal(onlineLine([{ ...a, ...on }, { ...b, ...on }])!.text, 'Servers online');
  assert.deepEqual(onlineLine([{ ...a, ...on }, { ...b, ...off }]), { is: 'offline', text: 'b.example.org offline' });
  assert.equal(onlineLine([{ ...a, ...off }, { ...b, ...off }])!.text, '2 servers offline');
});

test('who else has the room open, in words', () => {
  assert.equal(hereToo([]), 'Only you are here');
  assert.equal(hereToo(['Ana']), 'Ana is here too');
  assert.equal(hereToo(['Ana', 'Sam', 'Jo']), 'Ana, Sam and Jo are here too');
});

test('a picture fills the screen unless that hides much of it', () => {
  const [tall, side] = [412 / 915, 915 / 412];
  assert.equal(fills(9 / 16, tall), true); // another phone, held the same way
  assert.equal(fills(3 / 4, tall), false);
  assert.equal(fills(16 / 9, tall), false);
  assert.equal(fills(16 / 9, side), true);
  assert.equal(fills(9 / 16, 390 / 844), true); // an iPhone
  assert.deepEqual([fills(null, tall), fills(null, side)], [true, false]);
});
