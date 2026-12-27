// Walks through the app the way a person would, on an Android emulator or an iPhone simulator, with
// one script for both. Needs Appium on port 4723 and the test bed of e2e/bed.sh.
//   node e2e/walk.mjs android|ios <server as the phone sees it> <password> <folder for pictures> [device id]
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { request } from 'node:http';
import { json } from 'node:stream/consumers';

const [, , phone, server, password, out, device] = process.argv;
const android = phone === 'android';
const APP = 'app.x6call.trial';
mkdirSync(out, { recursive: true });
const wait = (ms) => new Promise((done) => setTimeout(done, ms));

/** (Not with fetch, which gives up after 5 minutes: a slow computer can take longer to start the first session.) */
function ask(method, path, body) {
  return new Promise((done, failed) => {
    const asked = request(`http://127.0.0.1:4723${path}`, { method, headers: { 'Content-Type': 'application/json' }, signal: AbortSignal.timeout(path === '/session' ? 900_000 : 90_000) }, async (answer) => {
      try {
        const { value } = await json(answer);
        if (answer.statusCode >= 400) throw new Error(`${method} ${path}: ${value?.message?.split('\n')[0]}`);
        done(value);
      } catch (problem) { failed(problem); }
    });
    asked.on('error', failed);
    asked.end(body && JSON.stringify(body));
  });
}

const { sessionId } = await ask('POST', '/session', { capabilities: { alwaysMatch: android ? {
  platformName: 'Android', 'appium:automationName': 'UiAutomator2', 'appium:appPackage': APP, 'appium:appActivity': '.MainActivity',
  'appium:autoGrantPermissions': true, 'appium:noReset': false, 'appium:newCommandTimeout': 300, 'appium:settings[waitForIdleTimeout]': 0,
  'appium:uiautomator2ServerLaunchTimeout': 90000, 'appium:adbExecTimeout': 90000,
} : {
  platformName: 'iOS', 'appium:automationName': 'XCUITest', 'appium:bundleId': APP, 'appium:udid': device, 'appium:newCommandTimeout': 300,
  'appium:autoAcceptAlerts': true, 'appium:waitForIdleTimeout': 0, 'appium:simulatorStartupTimeout': 480000, 'appium:wdaLaunchTimeout': 400000, 'appium:maxTypingFrequency': 15,
  'appium:isHeadless': true, // (or the simulator is shut down and started again to give it a window)
  // The tool that presses the buttons, made ready by its makers; without it, it is built first, which takes minutes.
  ...(process.env.WDA ? { 'appium:usePreinstalledWDA': true, 'appium:prebuiltWDAPath': process.env.WDA } : {}),
} } });
const here = `/session/${sessionId}`;

async function find(id, seconds = 20) {
  const by = android ? { using: '-android uiautomator', value: `new UiSelector().resourceId("${id}")` } : { using: 'accessibility id', value: id };
  for (const end = Date.now() + seconds * 1000; ;) {
    try { return Object.values(await ask('POST', `${here}/element`, by))[0]; } catch (problem) {
      if (Date.now() > end) throw new Error(`"${id}" never came: ${problem.message}`);
      await wait(400);
    }
  }
}
const tap = async (id) => ask('POST', `${here}/element/${await find(id)}/click`, {});
/** Types, and looks whether it all arrived: a slow test phone can lose or swap letters. (A password shows as dots only.) */
const type = async (id, text) => {
  let now;
  for (let n = 0; n < 4; n++) {
    const box = `${here}/element/${await find(id)}`;
    if (n) await ask('POST', `${box}/clear`, {});
    await ask('POST', `${box}/value`, { text });
    for (let look = 0; look < 6; look++) {
      now = String(await ask('GET', `${box}/attribute/${android ? 'text' : 'value'}`));
      if (now === text || (now.length === text.length && /^[•●*]+$/.test(now))) return;
      await wait(300);
    }
    console.log(`(typed into "${id}" again: it held ${id === 'password' ? `${now.length} letters` : `"${now}"`})`);
  }
  throw new Error(`"${id}" does not take what is typed`);
};
/** Brings back the call's buttons, which fade away after a few seconds, and presses one. */
const press = async (id) => { const at = { x: Math.round(width * 0.5), y: Math.round(height * 0.6) }; await ask('POST', `${here}/actions`, { actions: [{ type: 'pointer', id: 'finger', parameters: { pointerType: 'touch' }, actions: [{ type: 'pointerMove', duration: 0, ...at }, { type: 'pointerDown', button: 0 }, { type: 'pause', duration: 60 }, { type: 'pointerUp', button: 0 }] }] }); await wait(300); await tap(id); };
const read = async (id) => ask('GET', `${here}/element/${await find(id)}/attribute/${android ? 'text' : 'label'}`);
async function until(id, words, seconds = 40) {
  let last = '';
  for (const end = Date.now() + seconds * 1000; Date.now() < end; await wait(500)) {
    last = await read(id).catch((problem) => problem.message);
    if (words.test(last)) return last;
  }
  throw new Error(`waited for ${words} in "${id}", which says: ${last}`);
}
async function picture(name) { writeFileSync(`${out}/${name}.png`, Buffer.from(await ask('GET', `${here}/screenshot`), 'base64')); }
const { width, height } = await ask('GET', `${here}/window/rect`);
async function swipe(fromX, fromY, toX, toY) {
  const at = (x, y) => ({ x: Math.round(x * width), y: Math.round(y * height) });
  await ask('POST', `${here}/actions`, { actions: [{ type: 'pointer', id: 'finger', parameters: { pointerType: 'touch' }, actions: [
    { type: 'pointerMove', duration: 0, ...at(fromX, fromY) }, { type: 'pointerDown', button: 0 },
    { type: 'pointerMove', duration: 700, ...at(toX, toY) }, { type: 'pause', duration: 200 }, { type: 'pointerUp', button: 0 }] }] });
}

const results = [];
async function step(name, work) {
  try {
    const said = await work();
    results.push(`GOOD  ${name}${said ? `: ${said}` : ''}`);
  } catch (problem) {
    results.push(`WRONG ${name}: ${problem.message}`);
    await picture(`wrong-${results.length}`).catch(() => {});
    console.log(await onScreen().catch((problem) => `(what is on the screen could not be read: ${problem.message})`));
  }
  console.log(results.at(-1));
  writeFileSync(`${out}/results.txt`, `${results.join('\n')}\n`);
}
/** The names and words on the screen, for the log of a step that went wrong. */
async function onScreen() {
  const source = await ask('GET', `${here}/source`);
  const words = [...source.matchAll(android ? /resource-id="([^"]*)"|text="([^"]+)"/g : /name="([^"]+)"|value="([^"]+)"/g)].map(([, id, text]) => (id ? `[${id}]` : text)).filter(Boolean);
  return `(on the screen: ${words.filter((one, n) => one !== words[n - 1]).join(' ').slice(0, 1500)})`;
}
/** Holds what is on the screen against the view worked out on the computer. */
async function checkView(name) {
  await wait(1200);
  const aim = await read('aim');
  await picture(name);
  const sharp = /sharp on/.test(await read('numbers')) ? 'e2e/sharp.png' : '-';
  try { return `${aim} ${execFileSync('python3', ['e2e/view.py', 'check', `${out}/${name}.png`, aim, 'e2e/around.png', sharp], { encoding: 'utf8' }).trim()}`; } catch (problem) {
    throw new Error(`${aim} ${problem.stdout || problem.message}`);
  }
}

await step('join a room by its name and password', async () => {
  await tap('otherWays');
  await type('server', server);
  await type('room', 'x6');
  await type('password', password);
  await ask('POST', `${here}/appium/device/hide_keyboard`, {}).catch(() => {});
  await picture('1-join');
  await tap('join');
  await type('input0', 'Tester');
  await tap('choice0');
  await find('call');
});
if (results[0].startsWith('WRONG')) process.exit(1); // (nothing after it can go right)
await step('chat both ways', async () => {
  await type('message', 'Hello from the phone');
  await tap('send');
  await wait(1500);
  const chat = await (await fetch('http://127.0.0.1:8080/chat/x6', { headers: { 'X-Call-Key': password } })).json();
  if (!chat.messages.some((one) => one.text === 'Hello from the phone' && one.name === 'Tester')) throw new Error('the server never got the message');
  await fetch('http://127.0.0.1:8080/chat/x6', { method: 'POST', headers: { 'X-Call-Key': password, 'Content-Type': 'application/json' }, body: JSON.stringify({ name: 'Computer', key: '0123456789abcdef0123456789abcdef', text: 'Hello back', kind: 'chat' }) });
  await wait(2000);
  if (!(await ask('GET', `${here}/source`)).includes('Hello back')) throw new Error('the answer never showed');
  await ask('POST', `${here}/appium/device/hide_keyboard`, {}).catch(() => {});
  await picture('2-chat');
});
await step('join the call and see the 360 picture', async () => {
  await tap('call');
  await until('where', /360 camera: connected/);
  return until('numbers', /^[1-9]\d+x\d+, [1-9]/);
});
await step('the sharp picture', () => until('numbers', /sharp on/));
await step('the 360 drawing is right, straight ahead', () => checkView('3-ahead'));
await step('drag to look around', async () => {
  const before = await read('aim');
  await swipe(0.7, 0.4, 0.45, 0.5);
  await wait(1000);
  if (await read('aim') === before) throw new Error('the view did not turn');
  return checkView('4-dragged');
});
await step('the shared view follows someone else', async () => {
  await wait(3000);
  for (let n = 0; n < 6; n++) {
    await fetch('http://127.0.0.1:8080/chat/x6?look=computer00', { method: 'POST', headers: { 'X-Call-Key': password, 'Content-Type': 'application/json' }, body: JSON.stringify({ name: 'Computer', tanH: 0.5, tanV: 1, yaw: -1.2, pitch: 0.2, ...(n ? {} : { claim: true }) }) });
    await wait(500);
  }
  await until('aim', /yaw -1\.20/, 40);
  const said = await checkView('5-followed');
  await fetch('http://127.0.0.1:8080/chat/x6?look=computer00', { method: 'POST', headers: { 'X-Call-Key': password, 'Content-Type': 'application/json' }, body: JSON.stringify({ name: 'Computer', tanH: 0.5, tanV: 1, release: true }) });
  return said;
});
await step('follow movement (the square that blinks is at yaw 1.57)', async () => {
  await press('callMenu');
  await tap('follow');
  const said = await until('aim', /yaw (1\.[3-9]|-4\.[4-9])/, 50);
  await picture('6-movement');
  await press('callMenu');
  await tap('follow');
  return said;
});
await step('see and hear another person', async () => {
  const source = await ask('GET', `${here}/source`);
  if (!/Place 1|Friend/.test(source)) throw new Error('no tile for the other person');
});
await step('talk', async () => {
  // (Joining with voice talks at once.)
  const said = await until('where', /sending: connected/);
  await wait(3000);
  return said;
});
await step('the chat during the call', async () => {
  await press('toChat');
  await find('smallCall');
  await wait(1500);
  await picture('6-chat-in-call');
  await tap('toCall');
  return until('where', /360 camera: connected/);
});
await step('share the camera', async () => {
  await press('camera');
  if (!android) { // Apple's simulator has no camera, so there is only this phone's own tile and a call that goes on.
    await wait(5000);
    if (!(await ask('GET', `${here}/source`)).includes('Your camera')) throw new Error('no tile for this phone');
    await picture('7-camera');
    return `${await until('where', /sending: connected/)}; no picture, as the simulator has no camera`;
  }
  let lanes = '';
  for (let n = 0; n < 40 && !/H264|VP8|VP9|H265|AV1/.test(lanes); n++) {
    await wait(1000);
    const { items } = await (await fetch('http://127.0.0.1:9997/v3/paths/list')).json();
    const mine = items.find((one) => one.name === 'x6-p2');
    lanes = JSON.stringify(mine?.tracks ?? mine?.tracks2 ?? []);
  }
  await picture('7-camera');
  if (!/H264|VP8|VP9|H265|AV1/.test(lanes)) throw new Error(`no picture reaches the server: ${lanes}`);
  const said = await until('where', /sending: connected/);
  // What the others would see: a picture taken out of what the server gets.
  execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', '-rtsp_transport', 'tcp', '-i', 'rtsp://127.0.0.1:8654/x6-p2', '-frames:v', '1', `${out}/8-what-others-see.png`], { timeout: 30_000 });
  return `${said}; the server gets ${lanes}`;
});
const lanesOf = async (path) => {
  const { items } = await (await fetch('http://127.0.0.1:9997/v3/paths/list')).json();
  const one = items.find(({ name }) => name === path);
  return JSON.stringify(one?.tracks ?? []);
};
// The test phone's own camera stands in for a 360 camera. (Apple's simulator has none.)
if (android) await step('send from a 360 camera, with its sharp part', async () => {
  await press('camera'); // (off again)
  try { execFileSync('pkill', ['-f', '8654/x6(-v1)?$']); } catch { /* the drawn 360 camera had stopped */ }
  await until('where', /360 camera: nobody/, 60);
  await press('callMenu');
  await tap('choice0');
  await wait(500);
  await tap('choice0');
  await until('where', /360 camera: connected/, 60);
  let lanes = '';
  for (let n = 0; n < 90 && !/H264|VP8/.test(lanes); n++) { // (someone has to watch, or no sharp part is sent)
    await fetch('http://127.0.0.1:8080/chat/x6?look=computer00', { method: 'POST', headers: { 'X-Call-Key': password, 'Content-Type': 'application/json' }, body: JSON.stringify({ name: 'Computer', tanH: 0.5, tanV: 1, yaw: 0.8, pitch: -0.3, ...(n ? {} : { claim: true }) }) });
    await wait(1000);
    lanes = await lanesOf('x6-v1');
  }
  await picture('8-sending-360');
  const whole = await lanesOf('x6');
  if (!/H264|VP8/.test(lanes) || !/H264|VP8/.test(whole)) throw new Error(`the server gets ${whole}, and of the sharp part ${lanes}`);
  await wait(3000); // (the first pictures were taken before the view was turned)
  execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', '-rtsp_transport', 'tcp', '-i', 'rtsp://127.0.0.1:8654/x6-v1', '-frames:v', '1', `${out}/8-sharp.png`], { timeout: 30_000 });
  return `the server gets ${whole}; ${execFileSync('python3', ['e2e/view.py', 'marker', `${out}/8-sharp.png`, '0.8', '-0.3'], { encoding: 'utf8' }).trim()}`;
});
await step('leave the call', async () => {
  await press('hangup');
  await find('call');
  await wait(1500);
  const { live } = await (await fetch('http://127.0.0.1:8080/chat/x6?who=1', { headers: { 'X-Call-Key': password } })).json();
  await picture('9-left');
  if (live !== 0) throw new Error(`the server still counts ${live} in the call`);
  const { messages } = await (await fetch('http://127.0.0.1:8080/chat/x6', { headers: { 'X-Call-Key': password } })).json();
  const notes = messages.filter((one) => one.kind === 'info').map((one) => one.text);
  if (notes.join() !== 'Tester joined the room,Tester left the room') throw new Error(`the chat says: ${notes.join()}`);
  return notes.join(', ');
});

await step('the list of rooms, settings and the log', async () => {
  await tap('back');
  await find('room0');
  await wait(1500);
  await picture('10-rooms');
  await tap('settings');
  await find('myName');
  await picture('11-settings');
  await tap('log');
  await find('shareLog');
  await picture('12-log');
});

await ask('DELETE', here).catch(() => {});
process.exit(results.some((one) => one.startsWith('WRONG')) ? 1 : 0);
