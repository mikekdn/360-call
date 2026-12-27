// Serves the viewer page (../viewer) on the local network, and relays the call's text chat.
// Usage: node serve-viewer.js [port]      (default port 8080)
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');

const crypto = require('crypto');

const ROOT = path.resolve(__dirname, '..', 'viewer');

// ---------------------------------------------------------------------------------------------
// Rooms. People who arrive through the public https address can only use a room that has been
// added on the admin page (http://localhost:8080/admin), and must send that room's password or
// its link key with every chat and call-setup request (header X-Call-Key). Without one they get
// nothing but the page that asks for the room and password.
//   password  - short enough to type; what the "Join a call" page and the phone app use
//   link key  - long and random; what a shared link carries (…/call/?room=x6#k=<link key>).
//               Making a new one switches off every link handed out before.
// On the home network (requests that do not come through the https program) any room works and
// nothing is asked for.
//
// They are kept in rooms.json beside this file. Keep that file private.
// ---------------------------------------------------------------------------------------------
const ROOMS_FILE = path.join(__dirname, 'rooms.json');
const KEY_HEADER = 'x-call-key';
const ROOM_NAME = /^[A-Za-z0-9_-]{1,60}$/;
const PLACE = /^(.*)-p[1-9]$/; // a person's place in a room; must match PLACE_SUFFIX in the page
const SHARP = /^(.*)-v[1-9]$/; // one viewer's sharp view of a room's 360 camera; see "Sharp views" below
/** The room a stream belongs to: the room itself, a person's place in it, or a sharp view of it. */
const roomOfStream = (name) => { const part = PLACE.exec(name) || SHARP.exec(name); return part ? part[1] : name; };

// Four groups of four, from letters and digits that are hard to mix up when typed by hand.
function makePassword() {
  const letters = 'abcdefghjkmnpqrstuvwxyz23456789';
  return Array.from({ length: 4 }, () =>
    Array.from({ length: 4 }, () => letters[crypto.randomInt(letters.length)]).join('')).join('-');
}
const makeLinkKey = () => crypto.randomBytes(24).toString('base64url');

function saveRooms() {
  fs.writeFileSync(ROOMS_FILE, JSON.stringify(rooms, null, 2) + '\n');
}

function loadRooms() {
  try {
    const saved = JSON.parse(fs.readFileSync(ROOMS_FILE, 'utf8'));
    if (saved && typeof saved === 'object') return saved;
  } catch { /* none yet */ }
  return null;
}
let rooms = loadRooms(); // name -> { password, linkKey }
if (!rooms) {
  // First run: one room to start with, the one the phone app uses unless told otherwise.
  rooms = { x6: { password: makePassword(), linkKey: makeLinkKey() } };
  saveRooms();
}
// Every listed room also has an id that never changes. What is kept for a room on disk (its chat)
// is filed under the id, not the name, so that it stays with the room when the room is renamed.
const makeRoomId = () => crypto.randomBytes(8).toString('hex');
{
  const without = Object.values(rooms).filter((room) => room && !room.id);
  without.forEach((room) => { room.id = makeRoomId(); });
  if (without.length) saveRooms();
}

// The https program (Caddy) marks what it passes on; nothing from outside reaches this server
// any other way, because only Caddy's port is open on the router.
const cameFromOutside = (req) => 'x-forwarded-for' in req.headers;
/** True for this PC itself asking this server directly (not through Caddy, not from another device). */
function fromThisPc(req) {
  const from = (req.socket.remoteAddress || '').replace(/^::ffff:/, '');
  return !cameFromOutside(req) && (from === '::1' || /^127\./.test(from));
}

// What a shared link carries after its #k=: the room's permanent id and its link key, in one. The
// link names no room, so it goes on working when the room is renamed, and says nothing of the
// room to whoever only sees the link. (whichRoom below turns it back into the room's name.)
const shareKey = (room) => `${room.id}.${room.linkKey}`;

/**
 * True for a phone or PC on the home network, which may create and rename rooms: one that came
 * straight to this server, or through the https program on this PC from a home-network address
 * (a phone on the Wi-Fi using the public name). Caddy writes the address it saw itself; what a
 * caller claims in that header is not passed on.
 */
function fromHome(req) {
  const from = (req.socket.remoteAddress || '').replace(/^::ffff:/, '');
  const homeAddress = /^(127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+)$/;
  if (!cameFromOutside(req)) return from === '::1' || homeAddress.test(from);
  const passedOn = String(req.headers['x-forwarded-for']).split(',').map((part) => part.trim());
  return (from === '::1' || /^127\./.test(from)) && passedOn.length === 1 && homeAddress.test(passedOn[0]);
}

const BAD_ROOM_NAME = 'Room names use letters, digits, - and _ only, and cannot end in -p1 to -p9 or -v1 to -v9.';
const roomNameOk = (name) => ROOM_NAME.test(name) && !PLACE.test(name) && !SHARP.test(name);
const roomExists = (name) => Object.prototype.hasOwnProperty.call(rooms, name);

// A room has two names. Its plain name (letters, digits, - and _) is what links, the chat's
// address and the media server use, and it never changes. Its display name ("title") is what
// people see and type: it may have spaces, and renaming a room changes only this, so nobody is
// disconnected and phones that already know the room go on reaching it. A room with no title is
// shown by its plain name.
const tidyTitle = (typed) => String(typed || '').replace(/[\u0000-\u001f]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 60);
const titleOf = (name) => (roomExists(name) && rooms[name].title) || name;
const sameText = (a, b) => a.toLowerCase() === b.toLowerCase();
/** The room called [typed], by display name or plain name, whatever the capitals; or undefined. */
const roomCalled = (typed, except) => Object.keys(rooms)
  .find((name) => name !== except && (sameText(name, typed) || sameText(titleOf(name), typed)));

/** Gives a room a new display name. Returns what is wrong, or ''. */
function setTitle(name, typed) {
  if (!roomExists(name)) return 'There is no room with that name.';
  const title = tidyTitle(typed);
  if (!title) return 'Type a name for the room.';
  if (roomCalled(title, name)) return 'There is already a room with that name.';
  if (title === name) delete rooms[name].title; else rooms[name].title = title;
  saveRooms();
  return '';
}

/**
 * Adds a room; [typed] is its password, or empty to have one made up; [title] its display name,
 * if that differs from the plain name. Returns what is wrong, or ''.
 */
function createRoom(name, typed, title = '') {
  if (!roomNameOk(name)) return BAD_ROOM_NAME;
  if (roomExists(name) || roomCalled(name) || (title && roomCalled(title))) return 'There is already a room with that name.';
  if (typed && typed.length < 8) return 'Use at least 8 characters for the password.';
  rooms[name] = { id: makeRoomId(), password: typed || makePassword(), linkKey: makeLinkKey() };
  if (title && title !== name) rooms[name].title = title;
  saveRooms();
  return '';
}

/** Reads a small JSON body; gives {} for anything else. */
function readJson(req) {
  return new Promise((resolve) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk; if (body.length > 4096) req.destroy(); });
    req.on('end', () => { try { resolve(JSON.parse(body) || {}); } catch { resolve({}); } });
    req.on('error', () => resolve({}));
  });
}

const digest = (text) => crypto.createHash('sha256').update(String(text)).digest();
const same = (a, b) => crypto.timingSafeEqual(digest(a), digest(b));

// ---------------------------------------------------------------------------------------------
// Accounts. Someone outside the home network may register a name and a password; nothing comes
// of it until the owner approves the account on the admin page and ticks the rooms it may open.
// Signing in gives a long random token, which the page or app then sends as its call key
// ("u.<token>") for those rooms, so taking a room away from someone works at once. Kept in
// users.json beside this file: passwords as scrypt hashes, tokens as SHA-256 hashes, never plain.
// Room passwords and shared links go on working beside this.
// ---------------------------------------------------------------------------------------------
const USERS_FILE = path.join(__dirname, 'users.json');
const USER_NAME = /^[A-Za-z0-9][A-Za-z0-9 ._-]{1,29}$/; // 2 to 30: letters, digits, space . _ -
const USER_PASSWORD_MIN = 8;
const USER_TOKENS_MAX = 10; // devices signed in at once; the oldest is signed out beyond that
const USERS_PENDING_MAX = 50; // registrations waiting for the owner
const REGISTER_PER_HOUR = 5; // per address
let users = {};
try { users = JSON.parse(fs.readFileSync(USERS_FILE, 'utf8')) || {}; } catch { users = {}; }
const saveUsers = () => fs.writeFileSync(USERS_FILE, JSON.stringify(users, null, 2) + '\n');
const userKey = (name) => String(name).trim().replace(/\s+/g, ' ').toLowerCase();
const hashPassword = (password, salt) => crypto.scryptSync(String(password), Buffer.from(salt, 'hex'), 32).toString('hex');
const hashToken = (token) => digest(token).toString('hex');
// Each sign-in is remembered beside its token ("signins": token hash -> what kind of device,
// when it signed in, when it was last here), so the owner can see the devices one by one and
// sign a single one out.
/** What a request's User-Agent says the device is, in a few plain words. */
function deviceName(req) {
  const agent = String(req.headers['user-agent'] || '');
  const model = (agent.match(/Android [\d.]+; ([^;)]+?)(?: Build|[;)])/) || [])[1];
  if (/^Dalvik|okhttp/i.test(agent)) return `${model || 'Android phone'} (app)`;
  if (/; wv\)/.test(agent)) return `${model || 'Android phone'} (app)`;
  const browser = /Edg\//.test(agent) ? 'Edge' : /OPR\//.test(agent) ? 'Opera' : /Firefox\//.test(agent) ? 'Firefox'
    : /Chrome\//.test(agent) ? 'Chrome' : /Safari\//.test(agent) ? 'Safari' : '';
  const system = /iPhone/.test(agent) ? 'iPhone' : /iPad/.test(agent) ? 'iPad' : /Android/.test(agent) ? (model || 'Android')
    : /Windows/.test(agent) ? 'Windows' : /Mac OS X/.test(agent) ? 'Mac' : /Linux/.test(agent) ? 'Linux' : '';
  return [browser, system].filter(Boolean).join(' on ') || 'Unknown device';
}
/** Signs a device in: a new token for [user], with what the device is. Returns the token. */
function signInDevice(user, req) {
  const token = crypto.randomBytes(32).toString('base64url');
  const now = new Date().toISOString();
  user.tokens = [...(user.tokens || []), hashToken(token)].slice(-USER_TOKENS_MAX);
  user.signins = { ...(user.signins || {}), [hashToken(token)]: { what: deviceName(req), since: now, seen: now } };
  tidySignins(user);
  return token;
}
/** Forgets what is remembered about sign-ins that no longer exist. */
function tidySignins(user) {
  const kept = new Set(user.tokens || []);
  for (const hash of Object.keys(user.signins || {})) if (!kept.has(hash)) delete user.signins[hash];
}
/** Notes that a signed-in device was just here (saved at most every ten minutes for each). */
function sawDevice(user, sent, req) {
  const hash = hashToken(sent.slice(2));
  user.signins = user.signins || {};
  const kept = user.signins[hash] || (user.signins[hash] = { what: '', since: '', seen: '' });
  const what = deviceName(req);
  if (kept.what === what && Date.now() - Date.parse(kept.seen || 0) < 10 * 60 * 1000) return;
  kept.what = what;
  kept.seen = new Date().toISOString();
  saveUsers();
}
/** The approved account a call key of the form "u.<token>" belongs to, or null. */
function userOfKey(sent) {
  if (!sent.startsWith('u.') || sent.length < 30) return null;
  const hashed = hashToken(sent.slice(2));
  const found = Object.values(users).find((user) => user.approved && (user.tokens || []).includes(hashed));
  return found || null;
}
/** The rooms an account may open, as the page and app list them. */
const roomsOfUser = (user) => (isAdminUser(user) ? Object.keys(rooms) : (user.rooms || []).filter(roomExists)).map((name) => ({ name, title: titleOf(name) }));
const registered = new Map(); // address -> times of its registrations in the last hour

// Signing in with Google, beside names and passwords. The page or app gets an "ID token" from
// Google for the person and sends it here; this checks that Google signed it, that it was made
// for this installation's client ID (set on the admin page, kept in google.json), and that it is
// still fresh. The first time, that makes an account waiting for approval, like registering.
const GOOGLE_FILE = path.join(__dirname, 'google.json');
const GOOGLE_CLIENT = /^[0-9]+-[a-z0-9]+\.apps\.googleusercontent\.com$/;
const googleClientId = () => {
  try { const kept = String(JSON.parse(fs.readFileSync(GOOGLE_FILE, 'utf8')).clientId || ''); return GOOGLE_CLIENT.test(kept) ? kept : ''; } catch { return ''; }
};
/** Whether the owner has said on the admin page that Google may send people back to /call/google (see handleGooglePage). */
const googleForApp = () => {
  try { return Boolean(googleClientId()) && JSON.parse(fs.readFileSync(GOOGLE_FILE, 'utf8')).app === true; } catch { return false; }
};
// The owner: the one Google address (google.json: adminEmail) whose sign-in may do what only the
// owner may: open the admin page, see every room, create and manage rooms. Until that address
// has signed in once, the home network keeps those rights (so the owner cannot be locked out
// before Google sign-in is known to work); from then on, being at home gives nothing extra.
// To go back: remove the owner's account on the admin page, or adminEmail from google.json.
const ownerEmail = () => {
  try { return String(JSON.parse(fs.readFileSync(GOOGLE_FILE, 'utf8')).adminEmail || '').trim().toLowerCase(); } catch { return ''; }
};
const isOwnerUser = (user) => { const owner = ownerEmail(); return Boolean(user && user.google && owner && String(user.email || '').toLowerCase() === owner); };
const ownerReady = () => Object.values(users).some(isOwnerUser);
// An admin: the owner, whose rights cannot be taken away, or an approved account an admin has
// made an admin on the admin page (which any admin can undo).
const isAdminUser = (user) => isOwnerUser(user) || Boolean(user && user.approved && user.admin);
const isOwner = (req) => isAdminUser(userOfKey(String(req.headers[KEY_HEADER] || '')));
const mayAdmin = (req) => isOwner(req) || (!ownerReady() && fromHome(req));
let googleKeys = { at: 0, keys: [] }; // Google's public signing keys, fetched at most once an hour
async function googleKey(kid) {
  const fresh = () => googleKeys.keys.find((key) => key.kid === kid);
  if (!fresh() && Date.now() - googleKeys.at > 60 * 1000) {
    const answer = await fetch('https://www.googleapis.com/oauth2/v3/certs', { signal: AbortSignal.timeout(8000) });
    if (answer.ok) googleKeys = { at: Date.now(), keys: (await answer.json()).keys || [] };
  }
  if (Date.now() - googleKeys.at > 60 * 60 * 1000) googleKeys.at = 0; // looked up afresh next time one is missing
  return fresh() || null;
}
/** What a Google ID token says ({sub, email, name}), or null if it is not a good one for [clientId]. */
async function readGoogleToken(token, clientId, findKey = googleKey) {
  try {
    const [head, body, signature] = String(token).split('.');
    const header = JSON.parse(Buffer.from(head, 'base64url').toString());
    const claims = JSON.parse(Buffer.from(body, 'base64url').toString());
    if (header.alg !== 'RS256') return null;
    const jwk = await findKey(header.kid);
    if (!jwk) return null;
    const signed = crypto.verify('RSA-SHA256', Buffer.from(`${head}.${body}`), crypto.createPublicKey({ key: jwk, format: 'jwk' }), Buffer.from(signature, 'base64url'));
    const now = Date.now() / 1000;
    const good = signed && clientId && claims.aud === clientId
      && (claims.iss === 'https://accounts.google.com' || claims.iss === 'accounts.google.com')
      && Number(claims.exp) > now && Number(claims.iat || 0) < now + 300
      && claims.sub && claims.email && claims.email_verified !== false && claims.email_verified !== 'false';
    return good ? { nonce: String(claims.nonce || ''), sub: String(claims.sub), email: tidy(claims.email, 120), name: tidy(claims.name || claims.email, 60) } : null;
  } catch { return null; }
}

// Sending mail, for password resets. The server signs in to a mail account's SMTP server with
// what the admin page saved in mail.json (host, port, user, password, from): port 465 is
// encrypted from the start, any other port is upgraded with STARTTLS before the sign-in.
const MAIL_FILE = path.join(__dirname, 'mail.json');
const EMAIL = /^[^\s@<>"',;]+@[^\s@<>"',;]+\.[^\s@<>"',;]+$/;
const mailSettings = () => {
  try { const kept = JSON.parse(fs.readFileSync(MAIL_FILE, 'utf8')); return kept && kept.host && kept.user && kept.password ? kept : null; } catch { return null; }
};
function sendMail(to, subject, text) {
  const mail = mailSettings();
  if (!mail) return Promise.reject(new Error('Mail is not set up.'));
  if (!EMAIL.test(to)) return Promise.reject(new Error('That is not an email address.'));
  const tls = require('tls');
  const port = Number(mail.port) || 465;
  const from = EMAIL.test(mail.from || '') ? mail.from : mail.user;
  const b64 = (value) => Buffer.from(String(value)).toString('base64');
  return new Promise((resolve, reject) => {
    let socket;
    let buffer = '';
    let waiting = null;
    let over = false;
    const fail = (problem) => {
      if (over) return;
      over = true;
      try { socket.destroy(); } catch { /* already gone */ }
      reject(problem instanceof Error ? problem : new Error(String(problem)));
    };
    const attach = (made) => {
      socket = made;
      made.setEncoding('utf8');
      made.on('data', (chunk) => {
        buffer += chunk;
        // An answer is whole when its last line is "<code><space>…" (earlier lines have "<code>-").
        const lines = buffer.split('\r\n');
        if (lines.pop() !== '' || !/^\d{3} /.test(lines[lines.length - 1] || '')) return;
        const answer = buffer;
        buffer = '';
        if (waiting) { const tell = waiting; waiting = null; tell(answer); }
      });
      made.on('error', fail);
      made.setTimeout(20000, () => fail(new Error('The mail server did not answer.')));
    };
    const say = async (line, want) => {
      const answer = new Promise((tell) => { waiting = tell; });
      if (line !== null) socket.write(`${line}\r\n`);
      const got = await answer;
      if (!got.startsWith(String(want))) throw new Error(`The mail server said: ${got.trim().replace(/\s+/g, ' ').slice(0, 200)}`);
    };
    const talk = async () => {
      await say(null, 220);
      await say('EHLO localhost', 250);
      if (port !== 465) {
        await say('STARTTLS', 220);
        socket.removeAllListeners('data');
        attach(await new Promise((made, failed) => { const safe = tls.connect({ socket, servername: mail.host }, () => made(safe)); safe.on('error', failed); }));
        await say('EHLO localhost', 250);
      }
      await say('AUTH LOGIN', 334);
      await say(b64(mail.user), 334);
      await say(b64(mail.password), 235);
      await say(`MAIL FROM:<${from}>`, 250);
      await say(`RCPT TO:<${to}>`, 250);
      await say('DATA', 354);
      const message = [
        `From: 360 Call <${from}>`, `To: <${to}>`, `Subject: ${subject.replace(/[\r\n]+/g, ' ')}`, `Date: ${new Date().toUTCString()}`,
        `Message-ID: <${crypto.randomBytes(12).toString('hex')}@${from.split('@')[1]}>`,
        'MIME-Version: 1.0', 'Content-Type: text/plain; charset=utf-8', 'Content-Transfer-Encoding: 8bit', '',
        ...String(text).split(/\r?\n/).map((line) => (line.startsWith('.') ? `.${line}` : line)),
      ].join('\r\n');
      await say(`${message}\r\n.`, 250);
      over = true;
      socket.end('QUIT\r\n');
      resolve();
    };
    attach(port === 465 ? tls.connect({ host: mail.host, port, servername: mail.host }) : net.connect({ host: mail.host, port }));
    talk().catch(fail);
  });
}
const forgotBy = new Map(); // address -> times it asked for a password reset in the last hour
const RESET_MS = 30 * 60 * 1000; // how long a reset link works

/** Signs in the person Google vouched for. The first time, that makes an account waiting for approval. A sign-in [before] this one (its hash) ends. Returns the new one's hash. */
function signInPerson(person, req, reply, before = '') {
  const key = `google:${person.sub}`;
  if (!Object.prototype.hasOwnProperty.call(users, key)) {
    if (Object.values(users).filter((user) => !user.approved).length >= USERS_PENDING_MAX) { reply(429, { error: 'Too many people are waiting to be approved. Try again later.' }); return ''; }
    users[key] = { name: person.name, email: person.email, google: person.sub, approved: false, rooms: [], tokens: [], created: new Date().toISOString() };
    saveUsers();
    console.log(`Registration waiting for approval: ${person.name} (Google)`);
  }
  const user = users[key];
  if (isOwnerUser(user) && !user.approved) { user.approved = true; console.log('The owner signed in with Google: admin rights now go with that sign-in, not the home network.'); }
  if (!user.approved) { reply(403, { error: 'Your account is waiting to be approved. Sign in again once the owner has approved it.', pending: true }); return ''; }
  if (before) user.tokens = (user.tokens || []).filter((hash) => hash !== before);
  const token = signInDevice(user, req);
  saveUsers();
  reply(200, { name: user.name, key: `u.${token}`, rooms: roomsOfUser(user) });
  return hashToken(token);
}

// "Sign in with Google" for the shared app (app/src/app/google.ts). Google does not sign anyone in
// inside an app's own page, and an installed app may have no address that a browser can hand
// something back to. So the app opens /call/google in the phone's browser and asks here how it went:
//   GET  /call/google?app=<sign>   a page with the app's number on it; its button leads to Google
//   POST /call/google              Google sends the person back here with its signed note
//   POST /chat/-?gapp=1            the app shows its secret and is signed in; waits up to 25 s
// <sign> is the SHA-256 of a secret that never leaves the app before that, so nobody else can
// collect the sign-in. The number (from the sign) is for the person: a page someone else sent them
// has a number their own app never showed.
const GOOGLE_APP_MS = 10 * 60 * 1000; // how long a started sign-in is kept
const GOOGLE_APP_MAX = 200;
const GOOGLE_APP_EACH = 10; // started from one address
const googleApps = new Map(); // sign -> { state, nonce, made, from, person, signedIn, waiting }
const numberOf = (sign) => String(parseInt(sign.slice(0, 8), 16) % 10000).padStart(4, '0');
/** This server's https address as the browser used it, or '' at home without https, where Google sends nobody back to. */
const httpsSite = (req) => (cameFromOutside(req) && req.headers['x-forwarded-proto'] === 'https' && /^[a-z0-9.-]+(:\d+)?$/i.test(req.headers.host || '') ? `https://${req.headers.host}` : '');
function handleGooglePage(req, res) {
  const page = (status, title, text, link = '') => res.writeHead(status, {
    'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer', 'X-Content-Type-Options': 'nosniff',
    'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
  }).end(`<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>360 Call</title>
<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#10142b;color:#fff;font:17px/1.5 system-ui,sans-serif}main{max-width:26em;padding:24px;text-align:center}h1{font-size:24px}b{font-size:44px;letter-spacing:.12em}a{display:inline-block;margin-top:12px;padding:12px 28px;border-radius:28px;background:#0a84ff;color:#fff;text-decoration:none;font-weight:600}</style>
<main><h1>${title}</h1>${text}${link && `<a href="${link.replace(/&/g, '&amp;')}">Continue with Google</a>`}</main></html>`);
  const now = Date.now();
  for (const [sign, asked] of googleApps) if (now - asked.made > GOOGLE_APP_MS) googleApps.delete(sign);
  const site = httpsSite(req);
  if (!googleForApp() || !site) return page(404, 'Not set up', '<p>Signing in with Google is not set up for the app on this server.</p>');

  if (req.method === 'GET') {
    const sign = String(new URL(req.url, 'http://localhost').searchParams.get('app') || '');
    if (!/^[0-9a-f]{64}$/.test(sign)) return page(400, 'Start in the app', '<p>Open 360 Call and press “Sign in with Google” there.</p>');
    if (!googleApps.has(sign)) {
      const from = callerOf(req);
      if (googleApps.size >= GOOGLE_APP_MAX || [...googleApps.values()].filter((one) => one.from === from).length >= GOOGLE_APP_EACH) return page(503, 'Busy', '<p>Too many people are signing in just now. Try again in a few minutes.</p>');
      googleApps.set(sign, { state: crypto.randomBytes(24).toString('base64url'), nonce: crypto.randomBytes(24).toString('base64url'), made: now, from, person: null, signedIn: '', waiting: new Set() });
    }
    const { state, nonce } = googleApps.get(sign);
    return page(200, 'Sign in to 360 Call', `<p><b>${numberOf(sign)}</b></p><p>Go on only if 360 Call on this phone has just shown you this number. If someone sent you this page, close it.</p>`,
      `https://accounts.google.com/o/oauth2/v2/auth?${new URLSearchParams({ client_id: googleClientId(), redirect_uri: `${site}/call/google`, response_type: 'id_token', response_mode: 'form_post', scope: 'openid email profile', state, nonce, prompt: 'select_account' })}`);
  }
  if (req.method !== 'POST') return res.writeHead(405).end();
  let body = '';
  req.on('data', (chunk) => { body += chunk; if (body.length > 16384) req.destroy(); });
  req.on('error', () => {});
  req.on('end', async () => {
    const sent = new URLSearchParams(body);
    const asked = [...googleApps.values()].find((one) => one.state === sent.get('state'));
    if (!asked || asked.person) return page(400, 'Too late', '<p>That took too long. Go back to 360 Call and press “Sign in with Google” again.</p>');
    const person = sent.get('error') ? null : await readGoogleToken(sent.get('id_token'), googleClientId());
    if (!person || person.nonce !== asked.nonce) return page(400, 'Not signed in', '<p>Google did not confirm that sign-in. Go back to 360 Call and try again.</p>');
    asked.person = person;
    for (const wake of [...asked.waiting]) wake();
    return page(200, 'Done', '<p>Close this page to go back to 360 Call.</p>');
  });
}
/**
 * The app asks how its sign-in went: {"waiting": true} while the person is still at it. An answer can
 * get lost while the phone shows the browser, so the app may ask again; that ends the sign-in it missed.
 */
async function collectGoogle(req, reply) {
  if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
  const secret = String((await readJson(req)).secret || '');
  const sign = digest(secret).toString('hex');
  const asked = /^[0-9a-f]{64}$/.test(secret) ? googleApps.get(sign) : null;
  // (The page may not have been opened yet, which looks the same as one that is too old.)
  if (!asked) return reply(200, { waiting: true, opened: false });
  const send = () => {
    if (!asked.person) return reply(200, { waiting: true, opened: true });
    asked.signedIn = signInPerson(asked.person, req, reply, asked.signedIn);
  };
  if (asked.person) return send();
  const wake = () => { clearTimeout(timer); asked.waiting.delete(wake); send(); };
  const timer = setTimeout(wake, CHAT_WAIT_MS);
  asked.waiting.add(wake);
  req.socket.on('close', () => { clearTimeout(timer); asked.waiting.delete(wake); });
}

/** The account requests: POST /chat/-?register=1 | signin=1 | gsignin=1 | gapp=1 | signout=1, GET /chat/-?account=1 | google=1. */
async function handleAccount(req, query, reply) {
  const outside = !fromThisPc(req);
  if (outside && shutOutFor(req)) return reply(429, { error: 'Too many wrong tries. Try again later.', wait: shutOutFor(req) });
  // Whether signing in with Google is on, and the client ID the page and app ask Google with.
  // ("app": whether the shared app may send people to /call/google of this address.)
  if (query.has('google')) return reply(200, { clientId: googleClientId(), app: googleForApp() && Boolean(httpsSite(req)) });
  if (query.has('gapp')) return collectGoogle(req, reply);
  if (query.has('gsignin')) {
    if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
    const clientId = googleClientId();
    if (!clientId) return reply(400, { error: 'Signing in with Google is not set up on this server.' });
    const sent = await new Promise((resolve) => { // (an ID token is longer than readJson allows)
      let body = '';
      req.on('data', (chunk) => { body += chunk; if (body.length > 8192) req.destroy(); });
      req.on('end', () => { try { resolve(JSON.parse(body) || {}); } catch { resolve({}); } });
      req.on('error', () => resolve({}));
    });
    const person = await readGoogleToken(sent.credential, clientId);
    if (!person) return reply(401, { error: 'Google did not confirm that sign-in. Try again.' });
    return signInPerson(person, req, reply);
  }
  if (query.has('account')) {
    const user = userOfKey(String(req.headers[KEY_HEADER] || ''));
    if (!user) return reply(401, { error: 'not signed in' });
    sawDevice(user, String(req.headers[KEY_HEADER] || ''), req);
    return reply(200, { name: user.name, rooms: roomsOfUser(user), admin: isAdminUser(user) });
  }
  if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
  const asked = await readJson(req);
  if (query.has('signout')) {
    const hashed = hashToken(String(asked.token || '').replace(/^u\./, ''));
    for (const user of Object.values(users)) { user.tokens = (user.tokens || []).filter((token) => token !== hashed); tidySignins(user); }
    saveUsers();
    return reply(200, {});
  }
  const name = String(asked.name || '').trim().replace(/\s+/g, ' ');
  const password = String(asked.password || '');
  const email = String(asked.email || '').trim().toLowerCase().slice(0, 120);
  // "Forgot password?": a link that lets whoever reads that address's mail choose a new password,
  // for half an hour. The answer is the same whether or not the address has an account. Where
  // mail is not set up (or fails), the admin page shows that the person asked instead.
  if (query.has('forgot')) {
    const now = Date.now();
    const address = callerOf(req);
    const lately = (forgotBy.get(address) || []).filter((when) => now - when < 60 * 60 * 1000);
    if (outside && lately.length >= 5) return reply(429, { error: 'Too many tries from here. Try again in an hour.' });
    forgotBy.set(address, [...lately, now]);
    const user = EMAIL.test(email) ? Object.values(users).find((one) => one.hash && String(one.email || '').toLowerCase() === email) : null;
    const site = publicName();
    const byMail = Boolean(mailSettings() && site);
    if (user && !(user.reset && now - user.reset.asked < 2 * 60 * 1000)) {
      const token = crypto.randomBytes(32).toString('base64url');
      user.reset = { hash: hashToken(token), until: now + RESET_MS, asked: now };
      const toldOwner = () => { user.resetAsked = new Date().toISOString(); saveUsers(); };
      if (byMail) {
        sendMail(user.email, '360 Call: choose a new password', [
          `Hello ${user.name},`, '', 'Someone asked to reset the password of your 360 Call account. To choose a new one, open this link within 30 minutes:', '',
          `https://${site}/call/#reset=${token}`, '', 'If that was not you, ignore this message: your password stays as it is.',
        ].join('\n')).catch((problem) => { console.log(`Reset mail not sent: ${problem.message}`); toldOwner(); });
      } else user.resetAsked = new Date().toISOString();
      saveUsers();
    }
    return reply(200, { mail: byMail });
  }
  if (query.has('reset')) {
    const hashed = hashToken(String(asked.token || ''));
    const user = Object.values(users).find((one) => one.reset && one.reset.hash === hashed && one.reset.until > Date.now());
    if (!user) {
      if (outside) noteWrong(req, `reset:${asked.token}`);
      return reply(400, { error: 'That reset link has expired or was already used. Ask for a new one.' });
    }
    if (password.length < USER_PASSWORD_MIN || password.length > 200) return reply(400, { error: `Use at least ${USER_PASSWORD_MIN} characters for the password.` });
    user.salt = crypto.randomBytes(16).toString('hex');
    user.hash = hashPassword(password, user.salt);
    user.tokens = []; // signed out everywhere: whoever had the old password is out
    delete user.reset;
    delete user.resetAsked;
    saveUsers();
    return reply(200, { name: user.name });
  }
  if (query.has('register')) {
    if (!USER_NAME.test(name)) return reply(400, { error: 'Use 2 to 30 letters or digits for the name (spaces, . _ and - are fine inside it).' });
    if (!EMAIL.test(email)) return reply(400, { error: 'Type your email address. It is used only to reset a forgotten password.' });
    if (Object.values(users).some((one) => one.hash && String(one.email || '').toLowerCase() === email)) return reply(409, { error: 'That email address already has an account.' });
    if (password.length < USER_PASSWORD_MIN || password.length > 200) return reply(400, { error: `Use at least ${USER_PASSWORD_MIN} characters for the password.` });
    if (Object.prototype.hasOwnProperty.call(users, userKey(name))) return reply(409, { error: 'That name is taken. Choose another.' });
    const now = Date.now();
    const address = callerOf(req);
    const lately = (registered.get(address) || []).filter((when) => now - when < 60 * 60 * 1000);
    if (outside && lately.length >= REGISTER_PER_HOUR) return reply(429, { error: 'Too many registrations from here. Try again in an hour.' });
    if (Object.values(users).filter((user) => !user.approved).length >= USERS_PENDING_MAX) return reply(429, { error: 'Too many people are waiting to be approved. Try again later.' });
    registered.set(address, [...lately, now]);
    const salt = crypto.randomBytes(16).toString('hex');
    users[userKey(name)] = { name, email, salt, hash: hashPassword(password, salt), approved: false, rooms: [], tokens: [], created: new Date().toISOString() };
    saveUsers();
    console.log(`Registration waiting for approval: ${name}`);
    return reply(200, { pending: true });
  }
  if (query.has('signin')) {
    // (An account made by signing in with Google has no password and cannot be signed in to this way.)
    const user = Object.prototype.hasOwnProperty.call(users, userKey(name)) && users[userKey(name)].hash ? users[userKey(name)] : null;
    // (Hashed against something even when there is no such account, so the two cases take as long.)
    const right = same(hashPassword(password, user ? user.salt : '00'.repeat(16)), user ? user.hash : 'x');
    if (!user || !right) {
      if (outside) noteWrong(req, `${userKey(name)}:${password}`);
      return reply(401, { error: 'Wrong name or password.' });
    }
    if (!user.approved) return reply(403, { error: 'This account is still waiting to be approved.', pending: true });
    const token = signInDevice(user, req);
    saveUsers();
    return reply(200, { name: user.name, key: `u.${token}`, rooms: roomsOfUser(user) });
  }
  return reply(400, { error: 'not understood' });
}

function mayUse(req, roomName) {
  const room = Object.prototype.hasOwnProperty.call(rooms, roomName) ? rooms[roomName] : null;
  const sent = String(req.headers[KEY_HEADER] || '');
  // Someone signed in to an approved account, in one of the rooms ticked for it.
  const user = userOfKey(sent);
  if (user) return Boolean(room) && (isAdminUser(user) || (user.rooms || []).includes(roomName));
  // Compare against something even when there is no such room, so the two cases look alike.
  const password = same(sent, room ? room.password : makePassword());
  // A shared link carries "<room id>.<link key>" (see shareKey), older ones the link key alone.
  const linkKey = same(sent, room ? room.linkKey : makeLinkKey()) || same(sent, room ? shareKey(room) : makeLinkKey());
  return Boolean(room) && sent !== '' && (password || linkKey);
}

// What browsers need to be told before a page from elsewhere (the phone app's bundled copy)
// may send the password header.
const ASK_FIRST_HEADERS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'Authorization, Content-Type, If-Match, X-Call-Key',
  'Access-Control-Allow-Methods': 'OPTIONS, GET, POST, PATCH, DELETE',
  'Access-Control-Max-Age': '600',
};

// Guessing a room's password is slowed down. Each address from outside may send a few different
// wrong passwords; after that it is shut out for a while (longer each time it happens again), and
// while shut out nothing it sends is even looked at, so a right guess tells it nothing either.
// The same wrong password sent again and again (a phone with an old one saved) counts once.
// Nothing here applies on the home network, where no password is asked.
const WRONG_ALLOWED = 5; // different wrong passwords...
const WRONG_WINDOW_MS = 10 * 60 * 1000; // ...within this long
const SHUT_OUT_MS = [60, 5 * 60, 15 * 60, 60 * 60].map((seconds) => seconds * 1000);
const guessers = new Map(); // address -> { wrong: Map(digest -> when), until, times, seen }
/** The caller's address as Caddy saw it (the last one in the header; earlier ones can be made up). */
// (Straight to this server, from the home network: the address the connection itself came from.)
const callerOf = (req) => String(req.headers['x-forwarded-for'] || '').split(',').pop().trim() || (req.socket.remoteAddress || 'unknown').replace(/^::ffff:/, '');
/** Seconds the caller still has to wait, or 0. */
function shutOutFor(req) {
  const guesser = guessers.get(callerOf(req));
  return guesser && guesser.until > Date.now() ? Math.ceil((guesser.until - Date.now()) / 1000) : 0;
}
function noteWrong(req, guess) {
  const sent = guess === undefined ? String(req.headers[KEY_HEADER] || '') : String(guess);
  if (sent === '') return; // asking without a password is not a guess
  const now = Date.now();
  const address = callerOf(req);
  if (!guessers.has(address)) guessers.set(address, { wrong: new Map(), until: 0, times: 0, seen: now });
  const guesser = guessers.get(address);
  guesser.seen = now;
  guesser.wrong.set(digest(sent).toString('hex'), now);
  for (const [guess, when] of guesser.wrong) if (now - when > WRONG_WINDOW_MS) guesser.wrong.delete(guess);
  if (guesser.wrong.size < WRONG_ALLOWED) return;
  guesser.until = now + SHUT_OUT_MS[Math.min(guesser.times, SHUT_OUT_MS.length - 1)];
  guesser.times += 1;
  console.log(`Shut out for wrong passwords: ${address} (time ${guesser.times}), last on ${(req.url || '').split('?')[0]}`);
  guesser.wrong.clear();
  console.log(`Too many wrong passwords from ${address}: shut out for ${Math.round((guesser.until - now) / 60000)} min`);
}
// An address that has behaved for a day is forgotten.
setInterval(() => {
  const now = Date.now();
  for (const [address, guesser] of guessers) if (now - guesser.seen > 24 * 60 * 60 * 1000 && guesser.until < now) guessers.delete(address);
}, 60 * 60 * 1000).unref();

/** True if the request was turned away: no such room, or neither its password nor its link key. */
function refused(req, res, roomName) {
  // Only this PC itself, asking this server directly, gets in with nothing. A phone or PC on the
  // home network is asked like anyone else, whether it comes by the https address or straight here.
  if (fromThisPc(req)) return false;
  const wait = shutOutFor(req);
  if (wait) {
    res.writeHead(429, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Expose-Headers': 'Retry-After',
      'Retry-After': String(wait),
    }).end(JSON.stringify({ error: 'too many wrong passwords', wait }));
    return true;
  }
  if (mayUse(req, roomName)) return false;
  noteWrong(req);
  res.writeHead(401, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*',
  }).end(JSON.stringify({ error: 'password needed' }));
  return true;
}
const PORT = Number(process.argv[2]) || 8080;
const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.wasm': 'application/wasm',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

// ---------------------------------------------------------------------------------------------
// Text chat. The media server only carries sound and pictures, so chat messages are relayed here.
//   GET  /chat/<room>            the latest messages
//   GET  /chat/<room>?after=<id> messages newer than <id>; waits up to 25 s for one to arrive
//   POST /chat/<room>            {"name": "...", "text": "...", "kind": "chat" | "info", "size": 1-3}
// Messages live in memory only: restarting this server forgets them, and nothing is written to disk.
// ---------------------------------------------------------------------------------------------
const CHAT_KEEP = 5000;       // messages remembered per room (older ones, and their files, are dropped)
const CHAT_FIRST_LOAD = 50;   // messages a newcomer gets
const CHAT_WAIT_MS = 25000;
const CHAT_MAX_BODY = 4096;
const CHAT_ROOM = /^\/chat\/([^/]{1,200})$/;
const CHAT_HEADERS = {
  'Content-Type': 'application/json; charset=utf-8',
  'Cache-Control': 'no-store',
  // The page inside the phone app is loaded from a file, so it counts as another site.
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'Content-Type, X-Call-Key, X-Device-Key',
  'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
};
const chatRooms = new Map(); // room -> { nextId, messages: [], waiting: Set<() => void> }

// Each room's chat is also kept on disk, so that it is still there after this server or the PC
// restarts: chats/by-id/<room id>.json for a listed room (so it survives a rename), and
// chats/<name>.json for a room that is not on the list. Only the newest CHAT_KEEP messages are kept.
const CHAT_DIR = path.join(__dirname, 'chats');
const chatFileByName = (name) => (ROOM_NAME.test(name) ? path.join(CHAT_DIR, `${name}.json`) : null);
const chatFile = (name) => {
  const listed = Object.prototype.hasOwnProperty.call(rooms, name) ? rooms[name] : null;
  return listed && listed.id ? path.join(CHAT_DIR, 'by-id', `${listed.id}.json`) : chatFileByName(name);
};

function chatRoom(name) {
  if (!chatRooms.has(name)) {
    let messages = [];
    // (A room that was used before it was put on the list has its chat under its name.)
    for (const file of [chatFile(name), chatFileByName(name)]) {
      try {
        const saved = file && JSON.parse(fs.readFileSync(file, 'utf8'));
        if (!Array.isArray(saved)) continue;
        messages = saved.filter((m) => m && typeof m.id === 'number').slice(-CHAT_KEEP);
        break;
      } catch { /* nothing saved there */ }
    }
    // Numbering starts from the clock, so that it keeps going up if this server is restarted
    // while people still have the room open.
    const last = messages.length ? messages[messages.length - 1].id : 0;
    // rev counts changes to messages already sent (a reaction, a deletion); edits remembers the
    // latest of them, so that someone following the chat can be told what changed. It starts
    // from the clock for the same reason as the numbering.
    chatRooms.set(name, { nextId: Math.max(Date.now(), last + 1), messages, waiting: new Set(), saving: null, rev: Date.now(), edits: [] });
  }
  return chatRooms.get(name);
}

/** Writes a room's chat to disk shortly after it changes; an emptied chat loses its file. */
function saveChatSoon(name) {
  const room = chatRooms.get(name);
  const file = chatFile(name);
  if (!room || !file || room.saving) return;
  room.saving = setTimeout(() => {
    room.saving = null;
    try {
      if (!room.messages.length) return fs.rmSync(file, { force: true });
      fs.mkdirSync(path.dirname(file), { recursive: true });
      fs.writeFileSync(file, JSON.stringify(room.messages));
    } catch (error) {
      console.error(`Could not save the chat of room "${name}": ${error.message}`);
    }
  }, 500);
}

// Files and pictures attached to chat messages. Each is kept on disk beside the room's chat
// (chats/files/id-<room id>/ for a listed room, so they follow a rename) for as long as its
// message is remembered, and is handed only to someone allowed into the room.
const FILE_MAX = 100 * 1024 * 1024; // room for a 30-second phone video; the page and the app check the same limit
const SHOWN_TYPES = /^(image\/(png|jpeg|gif|webp)|video\/(mp4|webm)|audio\/(webm|mp4|ogg|mpeg|aac))$/; // served as what they are; anything else only as a download
const filesDir = (name) => {
  const listed = Object.prototype.hasOwnProperty.call(rooms, name) ? rooms[name] : null;
  if (listed && listed.id) return path.join(CHAT_DIR, 'files', `id-${listed.id}`);
  return ROOM_NAME.test(name) ? path.join(CHAT_DIR, 'files', `name-${name}`) : null;
};
const dropFile = (roomName, message) => {
  const dir = filesDir(roomName);
  if (dir && message && message.file) fs.rm(path.join(dir, message.file.id), { force: true }, () => {});
};
/** Adds a message to a room's chat, forgetting the oldest (and its file) beyond CHAT_KEEP. */
function addMessage(roomName, room, message) {
  room.messages.push(message);
  while (room.messages.length > CHAT_KEEP) dropFile(roomName, room.messages.shift());
  saveChatSoon(roomName);
  [...room.waiting].forEach((wake) => wake());
}

// Changes to a message already sent. Nobody signs in, so a person is their name, as everywhere
// else in the chat: a reaction is kept per name, and a message can be deleted under the name
// that wrote it.
//   POST /chat/<room>?react=<message id>   {"name", "emoji"}  one reaction per person per
//        message; the same one again takes it away. Only the likes can be given.
//   POST /chat/<room>?delete=<message id>  {"name"}  the message stays in its place, emptied
//        and marked deleted, and its file is removed from disk.
// Followers hear of it through their usual request: GET ?after=<id>&rev=<last rev seen> also
// answers with "edits", the changed messages whole, and the "rev" to ask with next time.
// (The first six are what the page and the phone app offer; the last two were offered at first.)
const REACTIONS = ['❤️', '😆', '😮', '😢', '😡', '👍', '👎', '💔'];
const EDITS_KEEP = 300;

function messageChanged(roomName, room, message) {
  room.edits = room.edits.filter((edit) => edit.message !== message);
  room.edits.push({ rev: ++room.rev, message });
  if (room.edits.length > EDITS_KEEP) room.edits.shift();
  saveChatSoon(roomName);
  [...room.waiting].forEach((wake) => wake());
}

// A room can be set (on the admin page) to keep its messages only so many days. Older ones, and
// their files, are dropped: looked at every hour, and when the setting changes.
function pruneOldMessages() {
  for (const [name, saved] of Object.entries(rooms)) {
    const days = Number(saved.keepDays) || 0;
    if (!days) continue;
    const room = chatRoom(name);
    const oldest = Date.now() - days * 24 * 3600 * 1000;
    const keep = room.messages.filter((m) => !(m.time < oldest));
    if (keep.length === room.messages.length) continue;
    room.messages.filter((m) => m.time < oldest).forEach((m) => dropFile(name, m));
    room.messages = keep;
    saveChatSoon(name);
  }
}
setInterval(pruneOldMessages, 3600 * 1000).unref();
setTimeout(pruneOldMessages, 5000).unref();

/** Whether the device with this key has been removed from the room on the admin page. */
const isRemoved = (roomName, key) => {
  const saved = Object.prototype.hasOwnProperty.call(rooms, roomName) ? rooms[roomName] : null;
  const by = madeBy(key);
  return Boolean(by && saved && Array.isArray(saved.removed) && saved.removed.some((entry) => entry.by === by));
};
const REMOVED = 'You have been removed from this room.';

// Whose message it is. Nobody signs in, but each phone or browser makes itself a secret (its
// device key) and sends it with what it posts. A message carries "by", a short mark worked out
// from that secret; only someone who sends the same secret again can edit or delete the message.
// The mark tells nobody the secret. (A message from before this, with no mark, still goes by name.)
const madeBy = (key) => {
  const secret = String(key || '');
  return secret.length >= 16 && secret.length <= 200 ? crypto.createHash('sha256').update(secret).digest('hex').slice(0, 16) : '';
};
const isOwn = (message, name, key) => (message.by ? message.by === madeBy(key) : message.name === name);

// Who is writing, and how far each person has read. Neither is kept on disk.
//   POST /chat/<room>?typing=1     {"name"}  sent every few seconds while someone writes
//   POST /chat/<room>?seen=<id>    {"name"}  the newest message this person has had on screen
// Every answer to a follower carries "typing" (names, from the last TYPING_MS) and "seen"
// (name -> message id), and followers are answered at once when either changes.
const TYPING_MS = 6000;
const roomState = (room) => {
  const now = Date.now();
  room.typing = room.typing || {};
  room.seen = room.seen || {};
  room.seers = room.seers || [];
  for (const name of Object.keys(room.typing)) if (now - room.typing[name] > TYPING_MS) delete room.typing[name];
  // The same, by device ("typers": name and the device's mark, see madeBy), so that a page or
  // phone leaves out only its own writing and still shows the same person's other device.
  room.typers = (room.typers || []).filter((typer) => now - typer.time <= TYPING_MS);
  // Raised hands (name -> when; they fall by themselves after HAND_MS) and quick reactions over
  // the video (shown once by each follower, by id; forgotten after BURST_MS):
  //   POST /chat/<room>?wave=1   {"name", "hand": true|false}  or  {"name", "emoji"}
  room.hands = room.hands || {};
  room.bursts = (room.bursts || []).filter((burst) => now - burst.time < BURST_MS);
  for (const name of Object.keys(room.hands)) if (now - room.hands[name] > HAND_MS) delete room.hands[name];
  // A phone sharing its screen from the app, for remote control (see handleControl).
  if (room.screen && now - room.screen.seen > SCREEN_MS) room.screen = null;
  const screen = room.screen
    ? { name: room.screen.name, place: room.screen.place, by: room.screen.by, asking: room.screen.asking ? room.screen.asking.name : null, controller: room.screen.controller ? room.screen.controller.name : null }
    : null;
  return { typing: Object.keys(room.typing), typers: room.typers.map(({ name, by }) => ({ name, by })), seen: room.seen, seers: room.seers, hands: Object.keys(room.hands), bursts: room.bursts, screen };
};
// Remote control of a phone that shares its screen from the app. The phone says it is sharing;
// one other person asks; the phone's owner allows that one person (by their device's mark), and
// only then are that person's taps passed on. Everything ends when the sharing does.
//   POST /chat/<room>?control=share   {"name", "key", "place"}  the sharing phone, every few seconds
//   POST /chat/<room>?control=stop    {"key"}
//   POST /chat/<room>?control=ask     {"name", "key"}           someone asks to control
//   POST /chat/<room>?control=allow   {"key", "yes"}            the sharing phone answers the asker
//   POST /chat/<room>?control=tap     {"key", "x", "y"[, "x2", "y2"]}  0..1 across the screen; two points swipe
//   POST /chat/<room>?control=taps    {"key"}                   the sharing phone collects them (waits up to 20 s)
const SCREEN_MS = 20000;
function handleControl(req, room, query, reply) {
  return readJson(req).then((asked) => {
    const what = query.get('control');
    const by = madeBy(asked.key);
    if (!by) return reply(400, { error: 'no device' });
    roomState(room);
    const screen = room.screen;
    const mine = screen && screen.by === by;
    const unit = (value) => Math.min(1, Math.max(0, Number(value) || 0));
    if (what === 'share') {
      if (screen && !mine) return reply(409, { error: 'Someone else is sharing a screen.' });
      if (mine) screen.seen = Date.now();
      else room.screen = { by, name: tidy(asked.name, 40) || 'Someone', place: Number(asked.place) || 0, seen: Date.now(), asking: null, controller: null, taps: [], waiting: new Set() };
      if (!mine) wakeAll(room);
      return reply(200, {});
    }
    if (!screen) return reply(404, { error: 'Nobody is sharing a screen.' });
    if (what === 'stop' && mine) { [...screen.waiting].forEach((wake) => wake()); room.screen = null; wakeAll(room); return reply(200, {}); }
    if (what === 'ask' && !mine) { screen.asking = { by, name: tidy(asked.name, 40) || 'Someone' }; wakeAll(room); return reply(200, {}); }
    if (what === 'allow' && mine) {
      screen.controller = asked.yes && screen.asking ? screen.asking : null;
      screen.asking = null;
      screen.taps = [];
      wakeAll(room);
      return reply(200, {});
    }
    if (what === 'tap') {
      if (!screen.controller || screen.controller.by !== by) return reply(403, { error: 'not allowed' });
      if (screen.taps.length < 20) {
        screen.taps.push('x2' in asked ? { x: unit(asked.x), y: unit(asked.y), x2: unit(asked.x2), y2: unit(asked.y2) } : { x: unit(asked.x), y: unit(asked.y) });
      }
      [...screen.waiting].forEach((wake) => wake());
      return reply(200, {});
    }
    if (what === 'taps' && mine) {
      screen.seen = Date.now();
      const send = () => { const taps = screen.taps; screen.taps = []; reply(200, { taps, controller: screen.controller ? screen.controller.name : null }); };
      if (screen.taps.length) return send();
      const wake = () => { clearTimeout(timer); screen.waiting.delete(wake); send(); };
      const timer = setTimeout(wake, 20000);
      screen.waiting.add(wake);
      req.on('close', () => { clearTimeout(timer); screen.waiting.delete(wake); });
      return undefined;
    }
    return reply(403, { error: 'not allowed' });
  });
}
const HAND_MS = 10 * 60 * 1000;
const BURST_MS = 8000;
const WAVES = ['👍', '❤️', '😂', '😮', '👏', '🎉'];
let nextBurst = Date.now();
const wakeAll = (room) => [...room.waiting].forEach((wake) => wake());

async function handleEdit(req, roomName, query, reply) {
  if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
  const room = chatRoom(roomName);
  const reacting = query.has('react');
  const editing = query.has('edit');
  const id = Number(query.get(reacting ? 'react' : editing ? 'edit' : 'delete'));
  const asked = await readJson(req);
  const name = tidy(asked.name, 40);
  const message = room.messages.find((m) => m.id === id);
  if (!message || message.kind === 'info' || message.deleted) return reply(404, { error: 'no such message' });
  if (!name) return reply(400, { error: 'no name' });
  if (editing) {
    //   POST /chat/<room>?edit=<message id>  {"name", "key", "text"}  new words for one's own message
    if (!isOwn(message, name, asked.key)) return reply(403, { error: 'Only the person who wrote a message can change it.' });
    const text = tidy(asked.text, 500);
    if (!text || message.file) return reply(400, { error: 'This message cannot be changed.' });
    message.text = text;
    message.size = 1;
    message.edited = true;
  } else if (reacting) {
    if (!REACTIONS.includes(asked.emoji)) return reply(400, { error: 'not a reaction' });
    const reactions = { ...(message.reactions || {}) };
    if (reactions[name] === asked.emoji) delete reactions[name]; else reactions[name] = asked.emoji;
    if (Object.keys(reactions).length) message.reactions = reactions; else delete message.reactions;
  } else {
    if (!isOwn(message, name, asked.key)) return reply(403, { error: 'Only the person who wrote a message can delete it.' });
    dropFile(roomName, message);
    delete message.file;
    delete message.reactions;
    message.text = '';
    message.size = 1;
    message.deleted = true;
  }
  messageChanged(roomName, room, message);
  return reply(200, {});
}

/** POST /chat/<room>?file=<name>&from=<who>, the body being the file itself. */
function takeChatFile(req, roomName, query, reply) {
  const room = chatRoom(roomName);
  const dir = filesDir(roomName);
  if (!dir) return reply(400, { error: 'no such room' });
  if (Number(req.headers['content-length']) > FILE_MAX) return reply(413, { error: 'too big' });
  if (isRemoved(roomName, req.headers['x-device-key'])) { req.resume(); return reply(403, { error: REMOVED }); }
  const fileName = tidy(query.get('file'), 120).replace(/[\\/:*?"<>|]/g, '_') || 'file';
  const type = /^[\w.+-]+\/[\w.+-]+$/.test(String(req.headers['content-type'] || '')) ? String(req.headers['content-type']) : 'application/octet-stream';
  const id = crypto.randomBytes(12).toString('hex');
  fs.mkdirSync(dir, { recursive: true });
  const target = path.join(dir, id);
  const out = fs.createWriteStream(target);
  let size = 0;
  let failed = false;
  const fail = (status, error) => {
    if (failed) return;
    failed = true;
    reply(status, { error });
    req.unpipe(out);
    out.destroy();
    fs.rm(target, { force: true }, () => {});
    req.resume(); // let the rest of what is being sent drain away
  };
  req.on('data', (chunk) => { size += chunk.length; if (size > FILE_MAX) fail(413, 'too big'); });
  req.on('aborted', () => fail(400, 'cut short'));
  out.on('error', () => fail(500, 'could not save'));
  out.on('finish', () => {
    if (failed) return;
    if (!size) return fail(400, 'empty');
    // The text is the file's name, which is also what a notification shows.
    const message = {
      id: room.nextId++, name: tidy(query.get('from'), 40) || 'Someone', text: fileName, size: 1, kind: 'chat', time: Date.now(),
      file: { id, name: fileName, type, size },
    };
    const by = madeBy(req.headers['x-device-key']);
    if (by) message.by = by;
    // (A voice message says so, and how long it runs, so that it can be drawn as one.)
    if (query.has('voice')) message.file.voice = Math.min(600, Math.max(1, Math.round(Number(query.get('voice')) || 1)));
    addMessage(roomName, room, message);
    reply(200, { id: message.id });
  });
  req.pipe(out);
}

/** GET /chat/<room>?get=<file id> */
function sendChatFile(res, roomName, id) {
  const message = chatRoom(roomName).messages.find((m) => m.file && m.file.id === id);
  const dir = filesDir(roomName);
  const refuse = () => { if (!res.headersSent) res.writeHead(404, CHAT_HEADERS).end(JSON.stringify({ error: 'no such file' })); else res.destroy(); };
  if (!message || !dir) return refuse();
  const shown = SHOWN_TYPES.test(message.file.type);
  const stream = fs.createReadStream(path.join(dir, message.file.id));
  stream.on('error', refuse);
  stream.on('open', () => {
    res.writeHead(200, {
      ...CHAT_HEADERS,
      'Content-Type': shown ? message.file.type : 'application/octet-stream',
      'Content-Length': message.file.size,
      'X-Content-Type-Options': 'nosniff',
      'Content-Disposition': `${shown ? 'inline' : 'attachment'}; filename*=UTF-8''${encodeURIComponent(message.file.name)}`,
      'Cache-Control': 'private, max-age=86400',
    });
    stream.pipe(res);
  });
}

// Link previews. A message with a web address in it is shown with that page's title:
//   GET /chat/<room>?preview=<address>   ->  {"title", "site"}  (empty title if there is none)
// This server fetches the page, so that nobody's phone has to visit a link just because it was
// posted. It must not be made to fetch things on the home network for an outsider: only http(s)
// addresses whose name leads to a public address are fetched (each redirect is checked again),
// only the first part of the page is read, and nothing but its title is passed on.
const AVATAR_MAX = 200 * 1024;
const PREVIEW_MAX = 300 * 1024;
const PREVIEW_MS = 5000;
const previews = new Map(); // address -> { title, site, at }
const dns = require('dns').promises;
const net = require('net');
const privateAddress = (ip) => {
  if (net.isIPv6(ip)) {
    const low = ip.toLowerCase();
    if (low.startsWith('::ffff:')) return privateAddress(low.slice(7));
    return low === '::1' || low === '::' || /^f[cd]/.test(low) || /^fe[89ab]/.test(low);
  }
  const [a, b] = ip.split('.').map(Number);
  return a === 0 || a === 10 || a === 127 || (a === 169 && b === 254) || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)
    || (a === 100 && b >= 64 && b <= 127) || a >= 224;
};
async function fetchTitle(address, hops = 0) {
  const url = new URL(address);
  if (!/^https?:$/.test(url.protocol) || hops > 3) throw new Error('not fetched');
  const found = await dns.lookup(url.hostname, { all: true });
  if (!found.length || found.some((entry) => privateAddress(entry.address))) throw new Error('not a public address');
  const pinned = found[0];
  return new Promise((resolve, reject) => {
    const request = require(url.protocol === 'https:' ? 'https' : 'http').get(url, {
      // (The address looked up above is the one connected to, so the name cannot change its mind in between.)
      lookup: (host, options, done) => (options && options.all ? done(null, [pinned]) : done(null, pinned.address, pinned.family)),
      headers: { 'User-Agent': 'Mozilla/5.0 (link preview)', Accept: 'text/html' },
      timeout: PREVIEW_MS,
    }, (response) => {
      if (response.statusCode >= 300 && response.statusCode < 400 && response.headers.location) {
        response.resume();
        return fetchTitle(new URL(response.headers.location, url).href, hops + 1).then(resolve, reject);
      }
      if (response.statusCode !== 200 || !/html/.test(String(response.headers['content-type']))) { response.destroy(); return resolve(''); }
      let page = '';
      response.setEncoding('utf8');
      response.on('data', (chunk) => { page += chunk; if (page.length > PREVIEW_MAX) response.destroy(); });
      response.on('close', () => {
        const og = /<meta[^>]+property=["']og:title["'][^>]*content=["']([^"']{1,300})["']/i.exec(page)
          || /<meta[^>]+content=["']([^"']{1,300})["'][^>]*property=["']og:title["']/i.exec(page);
        const plain = /<title[^>]*>([^<]{1,300})<\/title>/i.exec(page);
        const raw = (og || plain || [])[1] || '';
        resolve(tidy(raw.replace(/&amp;/g, '&').replace(/&quot;/g, '"').replace(/&#0?39;|&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/\s+/g, ' '), 140));
      });
      response.on('error', () => resolve(''));
    });
    request.on('timeout', () => request.destroy(new Error('too slow')));
    request.on('error', reject);
  });
}
async function handlePreview(query, reply) {
  let url;
  try { url = new URL(String(query.get('preview'))); } catch { return reply(400, { error: 'not an address' }); }
  const key = url.href.slice(0, 500);
  const known = previews.get(key);
  if (known && Date.now() - known.at < 24 * 3600 * 1000) return reply(200, { title: known.title, site: known.site });
  let title = '';
  try { title = await fetchTitle(key); } catch { /* shown without a title */ }
  if (previews.size > 500) previews.delete(previews.keys().next().value);
  previews.set(key, { title, site: url.hostname, at: Date.now() });
  return reply(200, { title, site: url.hostname });
}

// Saved chats of the listed rooms are read at the start, so that the admin page shows them.
setImmediate(() => Object.keys(rooms).forEach((name) => chatRoom(name)));

// Plain text only, trimmed and cut to length; control characters are dropped.
const tidy = (value, max) => String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, max);

// The Android app, for people to install themselves. The app file carries a call password, so it
// is not handed to just anyone: someone who is allowed into a room (asked with ?app on its chat
// address) gets a ticket, and the ticket downloads the file for a few minutes.
// A copy of the release build put here on purpose, so that a build in progress never goes out.
const APP_FILE = path.resolve(__dirname, 'app', 'x6-360-call.apk');
const APP_PATH = /^\/app\/([a-f0-9]{32})\/x6-360-call\.apk$/;
const APP_TICKET_MS = 10 * 60 * 1000;
const appTickets = new Map(); // ticket -> when it stops working

function makeAppTicket() {
  const now = Date.now();
  for (const [ticket, until] of appTickets) if (until < now) appTickets.delete(ticket);
  const ticket = crypto.randomBytes(16).toString('hex');
  appTickets.set(ticket, now + APP_TICKET_MS);
  return ticket;
}

function sendApp(req, res, ticket) {
  if (!(appTickets.get(ticket) > Date.now())) {
    return res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' }).end('This download link has run out. Ask for it again from the call page.');
  }
  fs.stat(APP_FILE, (error, found) => {
    if (error) return res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }).end('The app is not here right now.');
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Length': found.size,
      'Content-Disposition': 'attachment; filename="x6-360-call.apk"',
      'Cache-Control': 'no-store',
    });
    if (req.method === 'HEAD') return res.end();
    fs.createReadStream(APP_FILE).on('error', () => res.destroy()).pipe(res);
  });
}

// Who is in which place of a room, by name, so that a tile can carry its person's name. The media
// server knows nothing of names, so whoever is sending says so here every few seconds:
//   POST /chat/<room>?here=<place>  {name}   "I am in this place"; answers like the GET
//   GET  /chat/<room>?who=1                  -> { names: { "<place>": "<name>", ... } }
// A name that stops being repeated is forgotten.
const WHO_FORGET_MS = 12000;
const whoRooms = new Map(); // room -> Map(place -> { name, seen })

const inCalls = new Map(); // room -> Map(caller id -> when last heard)
const IN_CALL_MS = 12000;
const inRooms = new Map(); // room -> Map(device id -> { seen, name }): chat screens that are open

// "<name> left the room", a small notice in the chat beside "joined the room". It is written when
// a device says it is out, or when it has been silent for LEFT_AFTER_MS, as a phone is that lost
// its connection or its battery; a gap shorter than that is not told. An app may write the notice
// itself: whichever comes second is dropped.
const LEFT_AFTER_MS = 90000;
const company = new Map(); // room -> Map(caller id -> { name, seen, away })
const saidAs = new Map();  // madeBy of a device -> the name it last wrote under
function stillHere(roomName, id, name) {
  if (!id) return;
  if (!company.has(roomName)) company.set(roomName, new Map());
  const callers = company.get(roomName);
  const caller = callers.get(id) || {};
  // (The phone with the 360 camera gives no name here; it is known by what it wrote in the chat.)
  caller.name = name || (id.startsWith('host-') && saidAs.get(id.slice(5))) || caller.name || '';
  if (caller.away) tellRoom(roomName, caller.name, 'is back in the room');
  caller.away = false;
  caller.seen = Date.now();
  callers.set(id, caller);
}
function hasLeft(roomName, id) {
  const callers = company.get(roomName);
  const caller = callers && callers.get(id);
  if (!caller || caller.away) return;
  caller.away = true;
  // Someone who is in the call on another device too has not left.
  if (![...callers.values()].some((other) => !other.away && other.name === caller.name)) tellRoom(roomName, caller.name, 'left the room');
}
function saidLast(room, name) {
  const ends = ['joined the room', 'left the room', 'is back in the room'];
  for (let i = room.messages.length - 1; i >= 0; i--) {
    const m = room.messages[i];
    const end = m.kind === 'info' && ends.find((words) => m.text === `${name} ${words}`);
    if (end) return end;
  }
  return '';
}
function tellRoom(roomName, name, words) {
  if (!name || !roomExists(roomName)) return;
  const room = chatRoom(roomName);
  if (saidLast(room, name) !== words) addMessage(roomName, room, { id: room.nextId++, name, text: `${name} ${words}`, size: 1, kind: 'info', time: Date.now() });
}
setInterval(() => {
  const now = Date.now();
  for (const [roomName, callers] of company) {
    for (const [id, caller] of callers) {
      if (now - caller.seen > LEFT_AFTER_MS) hasLeft(roomName, id);
      if (now - caller.seen > 20 * LEFT_AFTER_MS) callers.delete(id);
    }
    if (!callers.size) company.delete(roomName);
  }
}, 5000).unref();

function handleWho(req, roomName, query, reply) {
  if (!whoRooms.has(roomName)) whoRooms.set(roomName, new Map());
  const here = whoRooms.get(roomName);
  const answer = () => {
    const now = Date.now();
    const names = {};
    for (const [place, who] of here) {
      if (now - who.seen > WHO_FORGET_MS) here.delete(place); else names[place] = who.name;
    }
    if (!here.size) whoRooms.delete(roomName);
    // Everyone in the call asks this every few seconds and says so with "in=<their id>", also
    // those who only watch and listen; "live" is how many have asked lately. Chat screens ask
    // without it, to show that a call is going on.
    if (!inCalls.has(roomName)) inCalls.set(roomName, new Map());
    const callers = inCalls.get(roomName);
    // With "as=<name>" they also say who they are, so that everyone can be shown who is in the
    // room: "others" is the names of the rest of the call, one for each device, for whoever asks.
    const id = tidy(query.get('in'), 60);
    if (id) {
      callers.set(id, { seen: now, name: tidy(query.get('as'), 40) || (callers.get(id) || {}).name || '' });
      stillHere(roomName, id, callers.get(id).name);
    }
    // "out=<their id>" is said on leaving the call, so that the others' bar goes at once and
    // does not wait for the caller to be forgotten.
    const gone = tidy(query.get('out'), 60);
    if (gone) { callers.delete(gone); hasLeft(roomName, gone); company.get(roomName)?.delete(gone); }
    for (const [caller, one] of callers) if (now - one.seen > IN_CALL_MS) callers.delete(caller);
    const live = callers.size;
    const others = [...callers].filter(([caller]) => caller !== id).map(([, one]) => one.name || 'Someone');
    if (!live) inCalls.delete(roomName);
    // Who is in the room at all: a chat screen that is open says so with "at=<its id>" (and
    // "as=<name>"), and everyone in the call counts too. "around" is the names of the rest, one
    // for each device, for whoever asks.
    if (!inRooms.has(roomName)) inRooms.set(roomName, new Map());
    const present = inRooms.get(roomName);
    const asker = tidy(query.get('at'), 60);
    if (asker) present.set(asker, { seen: now, name: tidy(query.get('as'), 40) || (present.get(asker) || {}).name || '' });
    if (gone) present.delete(gone);
    for (const [one, was] of present) if (now - was.seen > IN_CALL_MS) present.delete(one);
    const everyone = new Map([...present, ...callers]);
    const around = [...everyone].filter(([one]) => one !== id && one !== asker).map(([, one]) => one.name || 'Someone');
    if (!present.size) inRooms.delete(roomName);
    reply(200, { names, live, others, around });
  };
  if (req.method !== 'POST') return answer();
  const place = Number(query.get('here'));
  if (!Number.isInteger(place) || place < 1 || place > 9) return reply(400, { error: 'no such place' });
  let body = '';
  req.on('data', (chunk) => { body += chunk; if (body.length > 2000) req.destroy(); });
  req.on('end', () => {
    let posted = {};
    try { posted = JSON.parse(body) || {}; } catch { /* no name */ }
    const name = tidy(posted.name, 40);
    if (name) { here.set(place, { name, seen: Date.now() }); stillHere(roomName, tidy(query.get('in'), 60), name); }
    answer();
  });
}

// Crash reports. The app, on its next start, and the web page, when a script error happens, say
// what went wrong; each report is kept as one line of JSON in logs/crashes.jsonl beside this file,
// for whoever looks after the server to read. Only someone allowed into the room may send one.
//   POST /chat/<room>?crash=1  {kind, version, device, system, when, what, trace, log}
const CRASH_FILE = path.join(__dirname, 'logs', 'crashes.jsonl');
const CRASH_BODY_MAX = 200 * 1024;
const CRASH_FILE_MAX = 5 * 1024 * 1024; // then the file is set aside as crashes-old.jsonl and begun again
const CRASHES_A_MINUTE = 30;
let crashesLately = [];
function handleCrash(req, roomName, reply) {
  if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
  const now = Date.now();
  crashesLately = crashesLately.filter((time) => now - time < 60000);
  if (crashesLately.length >= CRASHES_A_MINUTE) return reply(429, { error: 'too many reports' });
  crashesLately.push(now);
  let body = '';
  req.on('data', (chunk) => { body += chunk; if (body.length > CRASH_BODY_MAX) req.destroy(); });
  req.on('error', () => {});
  req.on('end', () => {
    let sent = {};
    try { sent = JSON.parse(body) || {}; } catch { return reply(400, { error: 'not understood' }); }
    // (Text is kept with its line breaks; anything else a terminal could trip over is dropped.)
    const clip = (value, max) => String(value == null ? '' : value).replace(/[\u0000-\u0008\u000b-\u001f\u007f]/g, ' ').slice(0, max);
    const report = {
      at: new Date(now).toISOString(), room: roomName,
      kind: clip(sent.kind, 40), version: clip(sent.version, 60), device: clip(sent.device, 120), system: clip(sent.system, 200),
      when: clip(sent.when, 40), what: clip(sent.what, 2000), trace: clip(sent.trace, 60000), log: clip(sent.log, 20000),
    };
    try {
      fs.mkdirSync(path.dirname(CRASH_FILE), { recursive: true });
      if (fs.existsSync(CRASH_FILE) && fs.statSync(CRASH_FILE).size > CRASH_FILE_MAX) fs.renameSync(CRASH_FILE, CRASH_FILE.replace('.jsonl', '-old.jsonl'));
      fs.appendFileSync(CRASH_FILE, `${JSON.stringify(report)}\n`);
    } catch (error) { return reply(500, { error: 'not kept' }); }
    console.log(`Crash report (${report.kind}, ${report.version || 'web'}): ${report.what.split('\n')[0].slice(0, 160)}`);
    reply(200, { kept: true });
  });
}

// Phone-to-phone calls from anywhere: the server only introduces the two phones. The hosting
// phone leaves its offer here under a short code it made up; the joining phone, told the code,
// fetches the offer and leaves its answer; the host collects the answer. After that the phones
// talk to each other directly and nothing of the call passes through here. Codes belong to a
// room (so its password guards them), are forgotten after ten minutes, and work once.
//   POST /chat/<room>?direct=<code>&part=offer|answer   body: the text to leave
//   GET  /chat/<room>?direct=<code>&part=offer|answer   answer waits up to 25 s; 404 if no such code
const DIRECT_KEEP_MS = 10 * 60 * 1000;
const DIRECT_MAX = 64 * 1024;
const directCalls = new Map(); // "<room>/<code>" -> { offer, answer, waiting: Set, made }

function handleDirect(req, roomName, query, reply) {
  const code = String(query.get('direct'));
  const part = String(query.get('part'));
  if (!/^[0-9]{6}$/.test(code) || (part !== 'offer' && part !== 'answer')) return reply(400, { error: 'bad request' });
  const now = Date.now();
  for (const [key, call] of directCalls) if (now - call.made > DIRECT_KEEP_MS) directCalls.delete(key);
  const key = `${roomName}/${code}`;
  const call = directCalls.get(key);

  if (req.method === 'POST') {
    if (part === 'offer' && call) return reply(409, { error: 'code in use' });
    if (part === 'answer' && (!call || call.answer)) return reply(404, { error: 'no such host' });
    let body = '';
    let tooBig = false;
    req.on('data', (chunk) => { body += chunk; if (body.length > DIRECT_MAX) { tooBig = true; req.destroy(); } });
    req.on('end', () => {
      if (tooBig || !body) return reply(400, { error: 'bad request' });
      if (part === 'offer') {
        if (directCalls.size >= 200) return reply(503, { error: 'busy' });
        directCalls.set(key, { offer: body, answer: '', waiting: new Set(), made: Date.now() });
      } else {
        call.answer = body;
        for (const wake of [...call.waiting]) wake();
      }
      reply(200, { ok: true });
    });
    return;
  }

  if (req.method !== 'GET') return reply(405, { error: 'not allowed' });
  if (!call) return reply(404, { error: 'no such host' });
  if (part === 'offer') return reply(200, { text: call.offer });
  const send = () => {
    if (call.answer) directCalls.delete(key); // collected: the code has done its job
    reply(200, { text: call.answer });
  };
  if (call.answer) return send();
  const wake = () => { clearTimeout(timer); call.waiting.delete(wake); send(); };
  const timer = setTimeout(wake, CHAT_WAIT_MS);
  call.waiting.add(wake);
  req.on('close', () => { clearTimeout(timer); call.waiting.delete(wake); });
}

function handleChat(req, res, roomName, query) {
  const reply = (status, body) => res.writeHead(status, CHAT_HEADERS).end(JSON.stringify(body));

  if (req.method === 'OPTIONS') return res.writeHead(204, CHAT_HEADERS).end();

  // A shared link names no room: the page sends the link's key and is told which room it opens.
  // (These two also answer to a password or key, so guessing through them is slowed the same way.)
  const guessing = (query.has('whichRoom') || query.has('find')) && !fromThisPc(req);
  if (guessing && shutOutFor(req)) {
    res.setHeader('Retry-After', String(shutOutFor(req)));
    return reply(429, { error: 'too many wrong passwords', wait: shutOutFor(req) });
  }
  if (query.has('whichRoom')) {
    const sent = String(req.headers[KEY_HEADER] || '');
    const found = Object.keys(rooms).find((name) => same(sent, shareKey(rooms[name])));
    if (!found && guessing) noteWrong(req);
    return found ? reply(200, { room: found }) : reply(404, { error: 'no such link' });
  }
  if (['register', 'signin', 'gsignin', 'gapp', 'google', 'signout', 'account', 'forgot', 'reset'].some((word) => query.has(word))) return handleAccount(req, query, reply);
  if (query.has('kit')) return handleKit(req, res, query, reply);
  // Whether this page or phone may create and manage rooms: the owner's sign-in (see mayAdmin).
  // (Still called "home": it used to go by the home network, and older apps ask for it by that name.)
  // "waiting": how many accounts are waiting to be approved, so an admin's app or page can show it.
  if (query.has('home')) {
    const home = mayAdmin(req);
    return reply(200, home ? { home, waiting: Object.values(users).filter((user) => !user.approved).length } : { home });
  }
  // On the home network the list of rooms shows every room there is, each with what opens it
  // (the admin page, which also only answers there, shows the same).
  if (query.has('rooms')) {
    if (!mayAdmin(req)) return reply(403, { error: 'Only for the owner.' });
    return reply(200, { rooms: Object.keys(rooms).map((name) => ({ name, title: titleOf(name), password: rooms[name].password })) });
  }
  // Joining by typing a room's name: people type the display name, which may have spaces; this
  // says which room that is. Only to whoever also has its password (or is on the home network).
  if (query.has('find')) {
    const found = roomCalled(tidyTitle(query.get('find')));
    const allowed = found && (mayAdmin(req) || same(String(req.headers[KEY_HEADER] || ''), rooms[found].password));
    if (!allowed && guessing) noteWrong(req);
    return allowed ? reply(200, { room: found, title: titleOf(found) }) : reply(404, { error: 'no such room' });
  }
  if (query.has('create')) {
    if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
    if (!mayAdmin(req)) return reply(403, { error: 'Only the owner can create rooms.' });
    return readJson(req).then((asked) => {
      // Asked for as "-", the room is given a plain name of its own (an id such as "r4k7m2xq")
      // and is known to people by the display name that was typed.
      const title = tidyTitle(asked.title);
      let name = roomName;
      if (name === '-') {
        if (!title) return reply(400, { error: 'Type a name for the room.' });
        do { name = `r${crypto.randomBytes(5).toString('hex').slice(0, 8)}`; } while (roomExists(name));
      }
      const problem = createRoom(name, String(asked.password || '').trim(), title);
      return problem ? reply(400, { error: problem }) : reply(200, { room: name, password: rooms[name].password, title: titleOf(name) });
    });
  }
  if (refused(req, res, roomName)) return;
  if (query.has('crash')) return handleCrash(req, roomName, reply);
  if (query.has('look') || query.has('looks')) return handleLooks(req, res, roomName, query, reply);
  if (query.has('here') || query.has('who')) return handleWho(req, roomName, query, reply);
  if (query.has('app')) return reply(200, { ticket: makeAppTicket() });
  // For the app's "a newer version is available": the number of the build offered for download,
  // from the note Gradle writes beside a build (copied here with the app file). 0 if unknown.
  if (query.has('appVersion')) {
    let code = 0;
    let name = '';
    try {
      const built = JSON.parse(fs.readFileSync(path.join(path.dirname(APP_FILE), 'output-metadata.json'), 'utf8')).elements[0];
      code = Number(built.versionCode) || 0;
      name = String(built.versionName || '');
    } catch { /* no build here */ }
    return reply(200, { code: fs.existsSync(APP_FILE) ? code : 0, name });
  }
  // For the share buttons: the room's link key, so that a shared link never carries the password
  // itself. Only someone already allowed into the room gets it.
  if (query.has('link')) {
    const saved = Object.prototype.hasOwnProperty.call(rooms, roomName) ? rooms[roomName] : null;
    return reply(200, { key: saved && saved.linkKey ? shareKey(saved) : '' });
  }
  if (query.has('direct')) return handleDirect(req, roomName, query, reply);
  const room = chatRoom(roomName);

  if (req.method === 'GET' && query.has('get')) return sendChatFile(res, roomName, String(query.get('get')));
  if (req.method === 'POST' && query.has('file')) return takeChatFile(req, roomName, query, reply);
  if (query.has('react') || query.has('delete') || query.has('edit')) return handleEdit(req, roomName, query, reply);
  // The mark this device's messages carry, so that it can tell which are its own.
  if (query.has('whoami')) return readJson(req).then((asked) => reply(200, { by: madeBy(asked.key) }));
  if (req.method === 'POST' && query.has('control')) return handleControl(req, room, query, reply);
  if (req.method === 'POST' && (query.has('typing') || query.has('seen') || query.has('wave'))) {
    return readJson(req).then((asked) => {
      const name = tidy(asked.name, 40);
      if (!name) return reply(400, { error: 'no name' });
      roomState(room);
      if (query.has('wave')) {
        if (typeof asked.hand === 'boolean') {
          if (asked.hand) room.hands[name] = Date.now(); else delete room.hands[name];
        } else if (WAVES.includes(asked.emoji)) {
          room.bursts.push({ id: nextBurst++, name, emoji: asked.emoji, time: Date.now() });
        } else return reply(400, { error: 'no such reaction' });
        wakeAll(room);
      } else if (query.has('typing')) {
        const by = madeBy(asked.key);
        room.typers = room.typers.filter((typer) => !(typer.name === name && typer.by === by));
        if (asked.stop) {
          if (!room.typers.some((typer) => typer.name === name)) delete room.typing[name];
        } else {
          room.typing[name] = Date.now();
          room.typers.push({ name, by, time: Date.now() });
        }
        wakeAll(room);
      } else {
        const id = Number(query.get('seen'));
        if (!room.messages.some((m) => m.id === id)) return reply(200, {});
        // By name (older apps), and by device ("seers"), so that the same person's other
        // phone or page counts as someone who has seen it.
        const by = madeBy(asked.key);
        const seer = room.seers.find((one) => one.name === name && one.by === by);
        let news = false;
        if (!seer) { room.seers.push({ name, by, id }); news = true; } else if (id > seer.id) { seer.id = id; news = true; }
        if (id > (room.seen[name] || 0)) { room.seen[name] = id; news = true; }
        if (room.seers.length > 200) room.seers.splice(0, room.seers.length - 200);
        if (news) wakeAll(room);
      }
      return reply(200, {});
    });
  }

  // Saved viewpoints of the 360 view ("crib", "door"): whoever turns the view can jump to one.
  //   GET  /chat/<room>?spots=1        ->  {"spots": [{"name", "yaw", "pitch"}]}
  //   POST /chat/<room>?spot=<name>    {"yaw", "pitch"} saves or replaces it; {"remove": true} drops it
  // Kept with the room where it has been added (so they survive a restart), else in memory.
  if (query.has('spots') || query.has('spot')) {
    const added = Object.prototype.hasOwnProperty.call(rooms, roomName) ? rooms[roomName] : null;
    const spots = (added ? added.spots : room.spots) || [];
    if (req.method === 'GET') return reply(200, { spots });
    return readJson(req).then((asked) => {
      const name = tidy(query.get('spot'), 24);
      if (!name) return reply(400, { error: 'no name' });
      const next = spots.filter((spot) => spot.name.toLowerCase() !== name.toLowerCase());
      if (!asked.remove) {
        const yaw = Number(asked.yaw), pitch = Number(asked.pitch);
        if (!Number.isFinite(yaw) || !Number.isFinite(pitch)) return reply(400, { error: 'no direction' });
        if (next.length >= 8) return reply(400, { error: 'There are already 8 viewpoints: remove one first.' });
        next.push({ name, yaw, pitch });
      }
      if (added) { added.spots = next; saveRooms(); } else room.spots = next;
      return reply(200, { spots: next });
    });
  }
  if (req.method === 'GET' && query.has('preview')) return handlePreview(query, reply);
  // Profile pictures. A device's picture is kept under its mark (see madeBy), whichever room it
  // was sent through, and shown beside that device's messages.
  //   POST /chat/<room>?avatar=1      the picture itself (a small JPEG), with X-Device-Key
  //   GET  /chat/<room>?avatar=<by>   that device's picture, or 404
  if (query.has('avatar')) {
    const dir = path.join(CHAT_DIR, 'avatars');
    if (req.method === 'POST') {
      const by = madeBy(req.headers['x-device-key']);
      if (!by) return reply(400, { error: 'no device key' });
      const parts = [];
      let size = 0;
      req.on('data', (chunk) => { size += chunk.length; if (size > AVATAR_MAX) { reply(413, { error: 'too big' }); req.destroy(); } else parts.push(chunk); });
      req.on('end', () => {
        if (res.writableEnded) return;
        const picture = Buffer.concat(parts);
        // (Only a JPEG is taken, told by how it starts, since it is handed back as one.)
        if (picture.length < 100 || picture[0] !== 0xff || picture[1] !== 0xd8) return reply(400, { error: 'not a JPEG picture' });
        fs.mkdirSync(dir, { recursive: true });
        fs.writeFileSync(path.join(dir, `${by}.jpg`), picture);
        reply(200, { by });
      });
      return;
    }
    const by = String(query.get('avatar'));
    if (!/^[a-f0-9]{16}$/.test(by)) return reply(404, { error: 'none' });
    return fs.readFile(path.join(dir, `${by}.jpg`), (error, picture) => {
      if (error) return reply(404, { error: 'none' });
      res.writeHead(200, { ...CHAT_HEADERS, 'Content-Type': 'image/jpeg', 'Content-Length': picture.length, 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'private, max-age=300' });
      res.end(picture);
    });
  }
  // For the list of rooms: GET ?peek=<last message id read>&by=<this device's mark> gives the
  // room's newest message and how many others have written since the one read.
  if (req.method === 'GET' && query.has('peek')) {
    const since = Number(query.get('peek')) || 0;
    const by = String(query.get('by') || '');
    const said = room.messages.filter((m) => m.kind !== 'info');
    const last = said[said.length - 1];
    return reply(200, {
      title: titleOf(roomName), // the room's display name, which a list of rooms keeps up to date from here
      last: last ? { name: last.name, text: last.deleted ? 'deleted a message' : last.file ? (last.file.voice ? 'Voice message' : `📎 ${last.file.name}`) : last.text.slice(0, 80), time: last.time } : null,
      unread: since ? said.filter((m) => m.id > since && !m.deleted && !(by && m.by === by)).length : 0,
    });
  }
  // The whole chat as a text file, to keep: GET ?export=1
  if (req.method === 'GET' && query.has('export')) {
    const two = (n) => String(n).padStart(2, '0');
    const when = (time) => { const d = new Date(time); return `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())} ${two(d.getHours())}:${two(d.getMinutes())}`; };
    const lines = room.messages.map((m) => {
      const what = m.deleted ? '(deleted)' : m.file ? `[file: ${m.file.name}]` : m.text;
      return m.kind === 'info' ? `[${when(m.time)}] * ${what}` : `[${when(m.time)}] ${m.name}: ${what}${m.edited ? ' (edited)' : ''}`;
    });
    const text = Buffer.from(`Chat of room ${roomName}, saved ${when(Date.now())}\r\n\r\n${lines.join('\r\n')}\r\n`, 'utf8');
    res.writeHead(200, { ...CHAT_HEADERS, 'Content-Type': 'text/plain; charset=utf-8', 'Content-Length': text.length, 'Content-Disposition': `attachment; filename="chat-${roomName.replace(/[^A-Za-z0-9_-]/g, '_')}.txt"` });
    return res.end(text);
  }
  if (req.method === 'GET') {
    // Searching: GET ?search=<words> gives the newest messages that contain them, newest first.
    if (query.has('search')) {
      const words = tidy(query.get('search'), 80).toLowerCase();
      const found = words ? room.messages.filter((m) => m.kind !== 'info' && !m.deleted && m.text.toLowerCase().includes(words)) : [];
      return reply(200, { messages: found.slice(-50).reverse() });
    }
    const after = Number(query.get('after'));
    // Scrolling back: GET ?before=<oldest id shown> gives the batch of messages just before it,
    // oldest first, and whether there are more before those.
    if (query.has('before')) {
      const before = Number(query.get('before'));
      const end = room.messages.findIndex((m) => m.id >= before);
      const upTo = end < 0 ? room.messages.length : end;
      const start = Math.max(0, upTo - CHAT_FIRST_LOAD);
      return reply(200, { messages: room.messages.slice(start, upTo), more: start > 0 });
    }
    if (!query.has('after')) {
      return reply(200, { messages: room.messages.slice(-CHAT_FIRST_LOAD), rev: room.rev, more: room.messages.length > CHAT_FIRST_LOAD, ...roomState(room) });
    }
    // (A follower that sends no rev is an older app: it gets new messages only, as before.)
    const seen = query.has('rev') ? Number(query.get('rev')) : Infinity;
    const edits = () => room.edits.filter((edit) => edit.rev > seen).map((edit) => edit.message);
    const send = () => reply(200, { messages: room.messages.filter((m) => m.id > after), edits: edits(), rev: room.rev, ...roomState(room) });
    if (room.messages.some((m) => m.id > after) || edits().length) return send();
    // Nothing new yet: hold the request open until something arrives or the wait runs out.
    const wake = () => { clearTimeout(timer); room.waiting.delete(wake); send(); };
    const timer = setTimeout(wake, CHAT_WAIT_MS);
    room.waiting.add(wake);
    req.on('close', () => { clearTimeout(timer); room.waiting.delete(wake); });
    return;
  }

  if (req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => {
      body += chunk;
      if (body.length > CHAT_MAX_BODY) { reply(413, { error: 'too long' }); req.destroy(); }
    });
    req.on('end', () => {
      if (res.writableEnded) return;
      let posted;
      try { posted = JSON.parse(body); } catch { return reply(400, { error: 'not JSON' }); }
      const text = tidy(posted && posted.text, 500);
      const name = tidy(posted && posted.name, 40) || 'Someone';
      if (!text) return reply(400, { error: 'empty' });
      if (isRemoved(roomName, posted.key)) return reply(403, { error: REMOVED });
      // (The server has said so already; see hasLeft.)
      if (posted.kind === 'info' && text === `${name} left the room` && saidLast(room, name) === 'left the room') return reply(200, { id: room.nextId - 1 });
      // A like can be sent larger by holding its button: size 1 is normal, 3 the largest.
      const size = Math.min(3, Math.max(1, Number(posted.size) || 1));
      const message = { id: room.nextId++, name, text, size, kind: posted.kind === 'info' ? 'info' : posted.kind === 'ring' ? 'ring' : 'chat', time: Date.now() };
      // (kind "ring" is someone calling the room: the others' phones and pages ring for it.)
      const by = madeBy(posted.key);
      if (by && message.kind !== 'info') message.by = by;
      if (by) saidAs.set(by, name);
      // Sent: this device is no longer writing (the same person's other device still may be).
      room.typers = (room.typers || []).filter((typer) => !(typer.name === name && typer.by === by));
      if (room.typing && !room.typers.some((typer) => typer.name === name)) delete room.typing[name];
      // A reply carries a short copy of what it answers ("reply": that message's id when
      // posting), so that it can be shown above the reply even once the original has scrolled away.
      const answered = posted.reply && room.messages.find((m) => m.id === Number(posted.reply) && m.kind !== 'info' && !m.deleted);
      if (answered && message.kind === 'chat') {
        message.reply = { id: answered.id, name: answered.name, text: answered.file ? `📎 ${answered.file.name}` : answered.text.slice(0, 120) };
      }
      reply(200, { id: message.id });
      addMessage(roomName, room, message);
    });
    return;
  }
  res.writeHead(405, CHAT_HEADERS).end();
}

// ---------------------------------------------------------------------------------------------
// The shared view. A whole 360 picture is mostly never looked at, so the phone with the camera
// sends it small, and also sends one sharp picture of just the part being looked at (to
// <room>-v1). Everyone in the room looks the same way, which is what lets one sharp picture serve
// every viewer, and one person at a time turns the view: whoever pressed the motion button last,
// or, while nobody has, whoever swiped first (until they have been still for a moment). This
// server keeps that one direction and who holds the controls, and passes changes along, on the
// chat address:
//   POST /chat/<room>?look=<viewer id>   {"tanH", "tanV", "name"}  ->  the state below
//        how wide this viewer's screen sees; sent about once a second, so that it is known they
//        are still watching. Add "yaw" and "pitch" to turn the view (ignored unless this viewer
//        holds the controls or nobody does), "claim": true to take the controls and keep them,
//        "release": true to hand them back.
//   GET  /chat/<room>?looks=<version>    ->  {"version", "yaw", "pitch", "tanH", "tanV", "viewers", "holder"}
//        asked by the phone and by every viewer; waits up to 10 s for something to change.
//        tanH and tanV are what the sharp picture must cover to fill every viewer's screen.
// Nothing is kept: a viewer who stops reporting is forgotten after a few seconds.
// ---------------------------------------------------------------------------------------------
const LOOK_FORGET_MS = 4000;    // a viewer silent this long has gone
const LOOKS_WAIT_MS = 10000;
const HOLD_IDLE_MS = 3000;      // someone steering by swiping keeps the controls this long after their last move
const MAX_LOOK_PITCH = Math.PI / 2 - 0.01;
const lookRooms = new Map();    // room -> { version, yaw, pitch, viewers: Map<id, {tanH, tanV, seen}>, waiting: Set }

function handleLooks(req, res, roomName, query, reply) {
  if (!lookRooms.has(roomName)) {
    lookRooms.set(roomName, { version: 1, yaw: 0, pitch: 0, need: '', holder: null, viewers: new Map(), waiting: new Set() });
  }
  const room = lookRooms.get(roomName);
  const state = () => {
    const seeing = [...room.viewers.values()];
    return {
      version: room.version,
      yaw: room.yaw,
      pitch: room.pitch,
      tanH: Math.max(0, ...seeing.map((viewer) => viewer.tanH)),
      tanV: Math.max(0, ...seeing.map((viewer) => viewer.tanV)),
      viewers: seeing.length,
      holder: room.holder
        ? { id: room.holder.id, name: room.holder.name, kept: room.holder.kept, locked: Boolean(room.holder.locked) }
        : null,
    };
  };
  const changed = () => { room.version++; [...room.waiting].forEach((wake) => wake()); };
  // What the sharp picture has to cover changes when viewers come, go, zoom or turn their phones.
  const noteNeed = () => {
    const { tanH, tanV, viewers } = state();
    const need = `${tanH.toFixed(2)} ${tanV.toFixed(2)} ${viewers > 0}`;
    if (need === room.need) return false;
    room.need = need;
    return true;
  };
  const now = Date.now();
  for (const [id, viewer] of room.viewers) if (now - viewer.seen > LOOK_FORGET_MS) room.viewers.delete(id);
  // The controls come free when their holder leaves, or (if taken by swiping) stops turning.
  let freed = false;
  // (The phone with the 360 camera is not a viewer; it counts as there while it keeps saying so.)
  const holderGone = room.holder && (room.holder.host
    ? now - room.holder.seen > 2 * LOOK_FORGET_MS
    : !room.viewers.has(room.holder.id));
  if (room.holder && (holderGone || (!room.holder.kept && now - room.holder.moved > HOLD_IDLE_MS))) {
    room.holder = null;
    freed = true;
  }
  if (noteNeed() || freed) changed();

  if (req.method === 'GET' && query.has('looks')) {
    const send = () => reply(200, state());
    if (Number(query.get('looks')) !== room.version) return send();
    const wake = () => { clearTimeout(timer); room.waiting.delete(wake); send(); };
    const timer = setTimeout(wake, LOOKS_WAIT_MS);
    room.waiting.add(wake);
    req.on('close', () => { clearTimeout(timer); room.waiting.delete(wake); });
    return;
  }

  if (req.method === 'POST' && query.has('look')) {
    const id = tidy(query.get('look'), 40);
    let body = '';
    req.on('data', (chunk) => {
      body += chunk;
      if (body.length > CHAT_MAX_BODY) { reply(413, { error: 'too long' }); req.destroy(); }
    });
    req.on('end', () => {
      if (res.writableEnded) return;
      let posted;
      try { posted = JSON.parse(body); } catch { return reply(400, { error: 'not JSON' }); }
      const number = (value, low, high, otherwise) => {
        const n = Number(value);
        return Number.isFinite(n) ? Math.min(high, Math.max(low, n)) : otherwise;
      };
      if (!id || !posted) return reply(400, { error: 'empty' });
      // The phone with the 360 camera (host) can turn and lock the view, but it is not watching
      // the sharp picture, so it is not counted among the viewers that picture has to cover.
      const host = posted.host === true;
      if (!host) {
        if (!room.viewers.has(id) && room.viewers.size >= 50) return reply(200, state());
        room.viewers.set(id, {
          tanH: number(posted.tanH, 0.05, 6, 1),
          tanV: number(posted.tanV, 0.05, 6, 1),
          seen: Date.now(),
        });
      }
      const before = `${room.yaw} ${room.pitch} ${room.holder && room.holder.id} ${room.holder && room.holder.locked}`;
      const mine = room.holder && room.holder.id === id;
      if (mine) room.holder.seen = Date.now();
      const taker = () => ({ id, name: tidy(posted.name, 40) || 'Someone', host, seen: Date.now(), moved: Date.now() });
      // The host's lock: the view is theirs until they unlock it; nobody can take it meanwhile.
      const lockedByOther = room.holder && room.holder.locked && !mine;
      if (host && posted.lock === true) room.holder = { ...taker(), kept: true, locked: true };
      else if (host && posted.lock === false && mine) room.holder = null;
      // Taking the controls outright (the motion button), and handing them back.
      else if (posted.claim && !lockedByOther) room.holder = { ...taker(), kept: true };
      else if (posted.release && mine && !room.holder.locked) room.holder = null;
      // Turning the view: allowed for whoever holds the controls, or anyone while nobody does
      // (which gives them the controls until they have been still for a moment).
      if (Number.isFinite(Number(posted.yaw)) && Number.isFinite(Number(posted.pitch))) {
        // The phone with the camera comes first: when it points the view, it takes the controls
        // from whoever has them (they come free again once it has been still for a moment).
        if (!room.holder || (host && !mine)) room.holder = { ...taker(), kept: false };
        if (room.holder.id === id) {
          room.yaw = number(posted.yaw, -1e6, 1e6, 0);
          room.pitch = number(posted.pitch, -MAX_LOOK_PITCH, MAX_LOOK_PITCH, 0);
          room.holder.moved = Date.now();
        }
      }
      const turned = before !== `${room.yaw} ${room.pitch} ${room.holder && room.holder.id} ${room.holder && room.holder.locked}`;
      if (noteNeed() || turned) changed();
      reply(200, state());
    });
    return;
  }
  res.writeHead(405, CHAT_HEADERS).end();
}

// ---------------------------------------------------------------------------------------------
// Call setup, passed on to the media server. Starting or joining a call begins with one small web
// request to the media server (port 8889). Passing those through here, under /media/, means the
// page, the chat and the call setup all live at one address, so a single https address is enough
// for people outside the home network. The sound and pictures themselves do not come through
// here: they travel straight between each device and the media server (UDP port 8189).
// ---------------------------------------------------------------------------------------------
const MEDIA_HOST = '127.0.0.1';
const MEDIA_PORT = Number(process.env.MEDIA_PORT) || 8889;
// Only the two kinds of address a call uses: /<room>/whip and /<room>/whep, and their sessions.
const MEDIA_PATH = /^\/media(\/[^/?]+\/(?:whip|whep)(?:\/[^?]*)?)(\?.*)?$/;

function passToMediaServer(req, res, path) {
  // The browser's question "may I send this?" is answered here, since the media server does not
  // know about the password header.
  if (req.method === 'OPTIONS') return res.writeHead(204, ASK_FIRST_HEADERS).end();
  // The first part of the address is the room, or one person's place in it.
  let streamName = path.split('/')[1] || '';
  try { streamName = decodeURIComponent(streamName); } catch { /* keep it as sent */ }
  if (refused(req, res, roomOfStream(streamName))) return;
  const headers = { ...req.headers, host: `${MEDIA_HOST}:${MEDIA_PORT}` };
  delete headers[KEY_HEADER]; // the media server has no use for the password
  const upstream = http.request({
    host: MEDIA_HOST,
    port: MEDIA_PORT,
    method: req.method,
    path,
    headers,
  }, (answer) => {
    const headers = { ...answer.headers };
    // The media server names the new session by its own path; here that path sits under /media.
    if (typeof headers.location === 'string' && headers.location.startsWith('/')) {
      headers.location = '/media' + headers.location;
    }
    res.writeHead(answer.statusCode, headers);
    answer.pipe(res);
  });
  upstream.on('error', () => {
    if (!res.headersSent) res.writeHead(502, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('The media server is not running.');
  });
  req.pipe(upstream);
}

// ---------------------------------------------------------------------------------------------
// The admin page: http://localhost:8080/admin, on this PC only and with no password.
//   GET  /admin                 the page (admin.html beside this file)
//   GET  /admin/state           the rooms, their passwords and links, and who is connected
//   POST /admin/add-room        {"room": "...", "password": "..."}   (password optional: one is made up)
//   POST /admin/delete-room     {"room": "..."}   also disconnects everyone in it and clears its chat
//   POST /admin/password        {"room": "...", "password": "..."}  or  {"room": "...", "generate": true}
//   POST /admin/new-link        {"room": "..."}   a new link key; links handed out before stop working
//   POST /admin/clear-chat      {"room": "..."}
//   POST /admin/kick            {"id": "<connection id>"}
// It answers this PC and devices on the home network only (http://<this PC's number>:8080/admin).
// Requests through the https program, and web pages elsewhere trying to reach it, are refused.
// ---------------------------------------------------------------------------------------------
const API_PORT = 9997; // the media server's control port (mediamtx.yml: apiAddress)
const PASSWORD_MIN = 8;

// This PC, or a device on the home network (its Wi-Fi or cable). The address typed must be this
// PC's own number or "localhost", which stops a web page elsewhere from reaching in by a trick name.
const HOME_ADDRESS = /^(127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+)$/;
// Names this PC may be called by on the home network: its own, and "home", which the router is
// told points here (a local DNS record), so the admin page is http://home/admin.
const ADMIN_NAMES = [require('os').hostname().toLowerCase(), 'home'];
function isThisPc(req) {
  const from = (req.socket.remoteAddress || '').replace(/^::ffff:/, '');
  const local = from === '::1' || HOME_ADDRESS.test(from);
  const host = String(req.headers.host || '').replace(/:\d+$/, '');
  const origin = req.headers.origin;
  const named = host.toLowerCase().replace(/\.local$/, '');
  const ownName = named === 'localhost' || ADMIN_NAMES.includes(named);
  return local && !cameFromOutside(req) && (ownName || HOME_ADDRESS.test(host)) &&
    (!origin || origin === `http://${req.headers.host}`);
}

/** Asks the media server's control port; resolves to the parsed answer, or null if it failed. */
function mediaApi(method, apiPath) {
  return new Promise((resolve) => {
    const request = http.request({ host: MEDIA_HOST, port: API_PORT, method, path: apiPath }, (answer) => {
      let body = '';
      answer.on('data', (chunk) => { body += chunk; });
      answer.on('end', () => {
        if (answer.statusCode < 200 || answer.statusCode > 299) return resolve(null);
        try { resolve(body ? JSON.parse(body) : {}); } catch { resolve({}); }
      });
    });
    request.on('error', () => resolve(null));
    request.end();
  });
}

// The public name is whatever the https program is set up for.
function publicName() {
  try {
    const found = /^([a-z0-9-]+(?:\.[a-z0-9-]+)+)\s*\{/mi.exec(fs.readFileSync(path.join(__dirname, 'caddy', 'Caddyfile'), 'utf8'));
    return found ? found[1] : null;
  } catch { return null; }
}

async function adminState(asker = '') { // asker: the hash of the asking admin's own sign-in
  const listed = await mediaApi('GET', '/v3/paths/list?itemsPerPage=1000');
  const site = publicName();
  const shown = new Map();
  const roomFor = (name) => {
    if (!shown.has(name)) {
      const saved = Object.prototype.hasOwnProperty.call(rooms, name) ? rooms[name] : null;
      shown.set(name, {
        name,
        title: titleOf(name),
        // A room that was never added can only be in use from the home network.
        added: Boolean(saved),
        password: saved ? saved.password : null,
        link: saved && site ? `https://${site}/call/#k=${shareKey(saved)}` : null,
        camera: null, people: [], viewers: 0, chatMessages: 0, chatNames: [],
      });
    }
    return shown.get(name);
  };
  Object.keys(rooms).forEach(roomFor);
  for (const item of (listed && listed.items) || []) {
    if (SHARP.test(item.name)) continue; // a sharp view is part of the camera's picture, not a person
    const place = PLACE.exec(item.name);
    const room = roomFor(place ? place[1] : item.name);
    const sender = item.source && item.source.id ? { id: item.source.id, path: item.name } : null;
    if (place) { if (sender) room.people.push(sender); } else {
      room.camera = sender;
      room.viewers = (item.readers || []).length;
    }
  }
  for (const [name, chat] of chatRooms) {
    if (!chat.messages.length && !shown.has(name)) continue; // only looked at, never used
    const room = roomFor(name);
    room.chatMessages = chat.messages.length;
    room.chatNames = [...new Set(chat.messages.filter((m) => m.kind === 'chat').map((m) => m.name))].slice(-12);
    // What its attachments take on disk, and the devices that have written (to remove one).
    const files = chat.messages.filter((m) => m.file);
    room.files = files.length;
    room.fileBytes = files.reduce((sum, m) => sum + (Number(m.file.size) || 0), 0);
    const devices = new Map();
    for (const m of chat.messages) if (m.by) devices.set(m.by, m.name);
    room.devices = [...devices].map(([by, name]) => ({ by, name })).slice(-20);
  }
  for (const room of shown.values()) {
    const saved = Object.prototype.hasOwnProperty.call(rooms, room.name) ? rooms[room.name] : null;
    room.keepDays = saved ? Number(saved.keepDays) || 0 : 0;
    room.removed = saved && Array.isArray(saved.removed) ? saved.removed : [];
  }
  return {
    mediaServerUp: listed !== null,
    publicName: site,
    kit: (() => {
      const kit = loadKit();
      return {
        testRoom: kit.testRoom,
        link: kit.shareKey && site ? `https://${site}/call/kit#k=${kit.shareKey}` : '',
        files: Object.keys(KIT_FILES).filter((name) => fs.existsSync(KIT_FILES[name].file)),
        sdk: fs.existsSync(KIT_SDK.file) ? KIT_SDK.name : '',
      };
    })(),
    rooms: [...shown.values()].sort((a, b) => a.name.localeCompare(b.name)),
    // Accounts: those waiting for approval first, then by name.
    googleClientId: googleClientId(), googleApp: googleForApp(), ownerEmail: ownerEmail(), ownerReady: ownerReady(),
    mail: (() => {
      try { const kept = JSON.parse(fs.readFileSync(MAIL_FILE, 'utf8')) || {}; return { host: kept.host || '', port: kept.port || 465, user: kept.user || '', from: kept.from || '', ready: Boolean(mailSettings()) }; } catch { return { host: '', port: 465, user: '', from: '', ready: false }; }
    })(),
    users: Object.entries(users).map(([id, user]) => ({
      id, email: user.email || '', google: Boolean(user.google), owner: isOwnerUser(user), admin: isAdminUser(user), resetAsked: Boolean(user.resetAsked),
      name: user.name, approved: Boolean(user.approved), rooms: (user.rooms || []).filter(roomExists),
      created: user.created || '', devices: (user.tokens || []).length,
      // Each signed-in device, newest first ("id" is the start of its token's hash, which
      // names it without being of any use to sign in; "here" marks the one asking).
      signins: (user.tokens || []).map((hash) => {
        const kept = (user.signins || {})[hash] || {};
        return { id: hash.slice(0, 16), what: kept.what || '', since: kept.since || '', seen: kept.seen || '', here: hash === asker };
      }).reverse(),
    })).sort((a, b) => (a.approved - b.approved) || a.name.localeCompare(b.name)),
    // Addresses shut out just now for too many wrong passwords (see noteWrong).
    blocked: [...guessers].filter(([, guesser]) => guesser.until > Date.now())
      .map(([address, guesser]) => ({ address, minutes: Math.ceil((guesser.until - Date.now()) / 60000), times: guesser.times })),
  };
}

// What is handed to someone who builds another app for this server (the iPhone app, say), kept
// together on the admin page: the written brief and the two files it refers to, to download, and
// a room to test in (which one it is, is noted in dev-kit.json beside this file).
const KIT_FILE = path.join(__dirname, 'dev-kit.json');
const KIT_FILES = {
  brief: { file: path.join(__dirname, '..', 'IOS-APP-BRIEF.md'), name: 'IOS-APP-BRIEF.md', type: 'text/markdown; charset=utf-8' },
  features: { file: path.join(__dirname, '..', 'IOS-360-FEATURES.md'), name: 'IOS-360-FEATURES.md', type: 'text/markdown; charset=utf-8' },
  page: { file: path.join(ROOT, 'index.html'), name: 'index.html', type: 'text/html; charset=utf-8' },
  server: { file: __filename, name: 'serve-viewer.js', type: 'text/javascript; charset=utf-8' },
};
function loadKit() {
  let kept = {};
  try { kept = JSON.parse(fs.readFileSync(KIT_FILE, 'utf8')) || {}; } catch { /* nothing kept yet */ }
  return {
    testRoom: roomExists(String(kept.testRoom || '')) ? String(kept.testRoom) : '',
    // The key of the link that lets someone outside download the files; empty while there is none.
    shareKey: /^[A-Za-z0-9_-]{20,}$/.test(String(kept.shareKey || '')) ? String(kept.shareKey) : '',
  };
}
const saveKit = (kit) => fs.writeFileSync(KIT_FILE, JSON.stringify({ testRoom: kit.testRoom, shareKey: kit.shareKey }, null, 2) + '\n');

// The link for a developer: <site>/call/kit#k=<key> opens kit.html, a page that lists the files
// and fetches them with the key in the X-Call-Key header (never in an address, so it is not
// written to logs or history beyond the link itself). The key is long and random, travels only
// over https, and stops working when a new link is made or the link is turned off.
//   GET /chat/-?kit=list             ->  {"files": [{"id", "name", "size"}], "testLink"}
//   GET /chat/-?kit=<brief|features|page|server>   the file itself
//   GET /chat/-?kit=zip              all of them in one zip file

/** A zip file holding [entries] ({name, data}), written by hand: there are only a few small files. */
function makeZip(entries) {
  const zlib = require('zlib');
  const table = Array.from({ length: 256 }, (_, n) => { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; return c >>> 0; });
  const crcOf = (data) => { let c = 0xffffffff; for (const byte of data) c = table[(c ^ byte) & 0xff] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; };
  const now = new Date();
  const time = (now.getHours() << 11) | (now.getMinutes() << 5) | (now.getSeconds() >> 1);
  const date = ((now.getFullYear() - 1980) << 9) | ((now.getMonth() + 1) << 5) | now.getDate();
  const parts = [];
  const index = [];
  let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.name, 'utf8');
    const packed = zlib.deflateRawSync(entry.data);
    const crc = crcOf(entry.data);
    // (What both headers share: version, flags (UTF-8 names), method, time, date, crc, sizes, name length.)
    const common = Buffer.alloc(26);
    common.writeUInt16LE(20, 0); common.writeUInt16LE(0x0800, 2); common.writeUInt16LE(8, 4);
    common.writeUInt16LE(time, 6); common.writeUInt16LE(date, 8); common.writeUInt32LE(crc, 10);
    common.writeUInt32LE(packed.length, 14); common.writeUInt32LE(entry.data.length, 18); common.writeUInt16LE(name.length, 22);
    const local = Buffer.concat([Buffer.from([0x50, 0x4b, 3, 4]), common, name, packed]);
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0); central.writeUInt16LE(20, 4); common.copy(central, 6);
    central.writeUInt32LE(offset, 42);
    index.push(Buffer.concat([central, name]));
    parts.push(local);
    offset += local.length;
  }
  const listing = Buffer.concat(index);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(entries.length, 8); end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(listing.length, 12); end.writeUInt32LE(offset, 16);
  return Buffer.concat([...parts, listing, end]);
}
const KIT_ZIP = '360call-reference.zip';

// Insta360's iPhone SDK, as downloaded from Insta360, is offered beside the zip. It is far too
// large to pack or to hold in a browser's memory, so it is sent straight from the disk:
//   GET /chat/-?kit=sdk              with the key in the header (a command-line download), or
//   GET /chat/-?kit=ticket           ->  {"ticket"}, good for ten minutes, and then
//   GET /chat/-?kit=sdk&ticket=<ticket>   which a browser can simply be sent to
const KIT_SDK = { file: 'D:\\Downloads\\iOS-SDK-V1.11.3.zip', name: 'iOS-SDK-V1.11.3.zip' };
const kitTickets = new Map(); // ticket -> when it stops working

function handleKit(req, res, query, reply) {
  const kit = loadKit();
  const sent = String(req.headers[KEY_HEADER] || '');
  const wanted = String(query.get('kit'));
  const now = Date.now();
  for (const [ticket, until] of kitTickets) if (until < now) kitTickets.delete(ticket);
  const keyed = Boolean(kit.shareKey) && same(sent, kit.shareKey);
  // (A ticket only ever fetches the SDK, and only while the link it came from is still on.)
  const ticketed = Boolean(kit.shareKey) && wanted === 'sdk' && kitTickets.get(String(query.get('ticket'))) > now;
  if (req.method !== 'GET' || !(keyed || ticketed)) return reply(404, { error: 'This link does not work (any more).' });
  if (wanted === 'ticket') {
    const ticket = crypto.randomBytes(16).toString('hex');
    kitTickets.set(ticket, now + APP_TICKET_MS);
    return reply(200, { ticket });
  }
  if (wanted === 'sdk') {
    return fs.stat(KIT_SDK.file, (error, found) => {
      if (error) return reply(404, { error: 'That file is not here.' });
      res.writeHead(200, {
        ...CHAT_HEADERS, 'Content-Type': 'application/zip', 'Content-Length': found.size, 'Cache-Control': 'no-store',
        'X-Content-Type-Options': 'nosniff', 'Content-Disposition': `attachment; filename="${KIT_SDK.name}"`,
      });
      fs.createReadStream(KIT_SDK.file).on('error', () => res.destroy()).pipe(res);
    });
  }
  if (wanted === 'list') {
    const files = Object.keys(KIT_FILES).filter((id) => fs.existsSync(KIT_FILES[id].file))
      .map((id) => ({ id, name: KIT_FILES[id].name, size: fs.statSync(KIT_FILES[id].file).size }));
    const site = publicName();
    const test = kit.testRoom && site ? `https://${site}/call/#k=${shareKey(rooms[kit.testRoom])}` : '';
    const sdk = fs.existsSync(KIT_SDK.file) ? { name: KIT_SDK.name, size: fs.statSync(KIT_SDK.file).size } : null;
    return reply(200, { files, zip: KIT_ZIP, sdk, testLink: test, testTitle: kit.testRoom ? titleOf(kit.testRoom) : '' });
  }
  if (wanted === 'zip') {
    let data;
    try {
      data = makeZip(Object.values(KIT_FILES).filter((file) => fs.existsSync(file.file))
        .map((file) => ({ name: file.name, data: fs.readFileSync(file.file) })));
    } catch { return reply(500, { error: 'The files could not be packed.' }); }
    return res.writeHead(200, {
      ...CHAT_HEADERS, 'Content-Type': 'application/zip', 'Content-Length': data.length, 'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff', 'Content-Disposition': `attachment; filename="${KIT_ZIP}"`,
    }).end(data);
  }
  const kitFile = Object.prototype.hasOwnProperty.call(KIT_FILES, wanted) ? KIT_FILES[wanted] : null;
  if (!kitFile) return reply(404, { error: 'no such file' });
  return fs.readFile(kitFile.file, (error, data) => {
    if (error) return reply(404, { error: 'That file is not here.' });
    res.writeHead(200, {
      ...CHAT_HEADERS, 'Content-Type': 'application/octet-stream', 'Content-Length': data.length, 'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff', 'Content-Disposition': `attachment; filename="${kitFile.name}"`,
    }).end(data);
  });
}

async function disconnectRoom(roomName) {
  const sessions = await mediaApi('GET', '/v3/webrtcsessions/list?itemsPerPage=1000');
  for (const session of (sessions && sessions.items) || []) {
    if (roomOfStream(session.path || '') === roomName) await mediaApi('POST', `/v3/webrtcsessions/kick/${session.id}`);
  }
}

function clearChat(roomName) {
  // Through chatRoom, so that a chat saved on disk and not opened since the last start goes too.
  const chat = chatRoom(roomName);
  const files = filesDir(roomName);
  if (files) fs.rmSync(files, { recursive: true, force: true });
  chat.messages = [];
  chat.nextId = Math.max(chat.nextId, Date.now());
  saveChatSoon(roomName);
  // Pages that have the room open keep their old lines until reloaded; new arrivals see none.
}

async function handleAdmin(req, res, urlPath) {
  const reply = (status, body) => res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store',
  }).end(JSON.stringify(body));

  // The page itself holds nothing private and is served to this PC, the home network and (under
  // /call/admin) the https address; everything it asks for needs the owner's sign-in, or, until
  // the owner has signed in with Google once, the home network (see mayAdmin).
  if (!isThisPc(req) && !cameFromOutside(req)) return res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }).end('Not found');
  if (req.method === 'GET' && (urlPath === '/admin' || urlPath === '/admin/')) {
    return fs.readFile(path.join(__dirname, 'admin.html'), (error, data) => {
      if (error) return res.writeHead(500).end('admin.html is missing');
      res.writeHead(200, { 'Content-Type': TYPES['.html'], 'Cache-Control': 'no-store' }).end(data);
    });
  }
  if (!isOwner(req) && (ownerReady() || !isThisPc(req))) return reply(401, { error: 'Only for the owner.', owner: true });
  if (req.method === 'GET' && urlPath === '/admin/state') {
    const sent = String(req.headers[KEY_HEADER] || '');
    return reply(200, await adminState(sent.startsWith('u.') ? hashToken(sent.slice(2)) : ''));
  }
  // The developer kit's files, as downloads: /admin/kit/brief, /admin/kit/page, /admin/kit/server
  if (req.method === 'GET' && urlPath.startsWith('/admin/kit/')) {
    const wanted = urlPath.slice('/admin/kit/'.length);
    const kitFile = Object.prototype.hasOwnProperty.call(KIT_FILES, wanted) ? KIT_FILES[wanted] : null;
    if (!kitFile) return reply(404, { error: 'no such file' });
    return fs.readFile(kitFile.file, (error, data) => {
      if (error) return reply(404, { error: 'That file is not here.' });
      res.writeHead(200, {
        'Content-Type': kitFile.type, 'Content-Length': data.length, 'Cache-Control': 'no-store',
        'Content-Disposition': `attachment; filename="${kitFile.name}"`,
      }).end(data);
    });
  }
  if (req.method !== 'POST') return reply(405, { error: 'not allowed' });
  // Only this page sends JSON here; a form on some other web page cannot.
  if (!String(req.headers['content-type'] || '').startsWith('application/json')) return reply(415, { error: 'JSON only' });

  let body = '';
  for await (const chunk of req) {
    body += chunk;
    if (body.length > CHAT_MAX_BODY) return reply(413, { error: 'too long' });
  }
  let asked;
  try { asked = JSON.parse(body || '{}'); } catch { return reply(400, { error: 'not JSON' }); }

  const roomName = String(asked.room || '').trim();
  const exists = Object.prototype.hasOwnProperty.call(rooms, roomName);
  const typed = tidy(asked.password, 100);
  const tooShort = `Use at least ${PASSWORD_MIN} characters for the password.`;

  if (urlPath === '/admin/add-room') {
    const problem = createRoom(roomName, typed);
    return problem ? reply(400, { error: problem }) : reply(200, {});
  }
  // Lets an address that was shut out for wrong passwords try again at once, and forgets its
  // earlier lockouts (so the next one starts short again).
  // Accounts: {"user", "rooms": [...]} approves the account (if it was waiting) and sets the
  // rooms it may open; "remove" deletes it (also how a registration is declined); "signout"
  // signs it out everywhere; "password" sets a new password for someone who forgot theirs.
  // The client ID that switches on "Sign in with Google" (from the owner's Google Cloud project);
  // empty switches it off.
  if (urlPath === '/admin/google') {
    const clientId = asked.clientId === undefined ? googleClientId() : String(asked.clientId || '').trim();
    if (clientId && !GOOGLE_CLIENT.test(clientId)) return reply(400, { error: 'That is not a Google client ID. It ends in .apps.googleusercontent.com' });
    // The owner's Google address (see mayAdmin); empty gives the home network its rights back.
    const adminEmail = asked.adminEmail === undefined ? ownerEmail() : String(asked.adminEmail || '').trim().toLowerCase();
    if (adminEmail && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(adminEmail)) return reply(400, { error: 'That is not an email address.' });
    // (Set once, when the server is set up: after the owner has signed in it is changed only in google.json on this PC.)
    if (adminEmail !== ownerEmail() && ownerReady()) return reply(400, { error: 'The owner is already set up and cannot be changed here.' });
    // (Said for one client ID: another one needs its own address at Google.)
    const app = Boolean(clientId) && (asked.app === undefined ? googleForApp() && clientId === googleClientId() : asked.app === true);
    fs.writeFileSync(GOOGLE_FILE, JSON.stringify({ clientId, adminEmail, app }, null, 2) + '\n');
    return reply(200, {});
  }
  // The mail account that sends password-reset links. The password is kept (mail.json) and
  // never sent back to the page; left empty here, the one already kept stays.
  if (urlPath === '/admin/mail') {
    const old = (() => { try { return JSON.parse(fs.readFileSync(MAIL_FILE, 'utf8')) || {}; } catch { return {}; } })();
    const mail = { host: tidy(asked.host, 120), port: Number(asked.port) || 465, user: tidy(asked.user, 120), from: tidy(asked.from, 120), password: String(asked.password || '') || old.password || '' };
    if (mail.host && !/^[a-z0-9.-]+$/i.test(mail.host)) return reply(400, { error: 'That is not a mail server name.' });
    if (mail.from && !EMAIL.test(mail.from)) return reply(400, { error: 'The "from" address is not an email address.' });
    fs.writeFileSync(MAIL_FILE, JSON.stringify(mail, null, 2) + '\n');
    return reply(200, {});
  }
  if (urlPath === '/admin/mail-test') {
    return sendMail(String(asked.to || '').trim(), '360 Call: test message', 'Mail from your 360 Call server is working. Password-reset links will be sent this way.')
      .then(() => reply(200, {}), (problem) => reply(400, { error: problem.message }));
  }
  if (urlPath === '/admin/user') {
    const key = Object.prototype.hasOwnProperty.call(users, String(asked.id || '')) ? String(asked.id) : userKey(asked.user);
    const user = Object.prototype.hasOwnProperty.call(users, key) ? users[key] : null;
    if (!user) return reply(404, { error: 'There is no such account any more.' });
    if (isOwnerUser(user) && (asked.remove || asked.admin !== undefined)) return reply(400, { error: 'The owner cannot be removed, and stays an admin.' });
    if (asked.remove) delete users[key];
    else if (asked.admin !== undefined) {
      if (!user.approved) return reply(400, { error: 'Approve the account first.' });
      user.admin = Boolean(asked.admin);
    } else if (asked.signout) { user.tokens = []; user.signins = {}; }
    else if (asked.signoutDevice) {
      // One device only, named by the start of its token's hash (see "signins" in adminState).
      const named = String(asked.signoutDevice);
      if (named.length < 16) return reply(400, { error: 'no such device' });
      user.tokens = (user.tokens || []).filter((hash) => !hash.startsWith(named));
      tidySignins(user);
    }
    else if (asked.password !== undefined) {
      if (user.google) return reply(400, { error: 'This account signs in with Google and has no password here.' });
      if (typed.length < USER_PASSWORD_MIN) return reply(400, { error: `Use at least ${USER_PASSWORD_MIN} characters for the password.` });
      user.salt = crypto.randomBytes(16).toString('hex');
      user.hash = hashPassword(typed, user.salt);
      user.tokens = [];
      delete user.reset;
      delete user.resetAsked;
    } else {
      user.approved = true;
      user.rooms = (Array.isArray(asked.rooms) ? asked.rooms : user.rooms || []).map(String).filter(roomExists);
    }
    saveUsers();
    return reply(200, {});
  }
  if (urlPath === '/admin/unblock') {
    guessers.delete(String(asked.address || ''));
    return reply(200, {});
  }
  // The developer's download link: makes one (a new one switches off the old), or {"off": true}
  // switches it off.
  if (urlPath === '/admin/kit-link') {
    const kit = loadKit();
    kit.shareKey = asked.off ? '' : makeLinkKey();
    saveKit(kit);
    return reply(200, {});
  }
  // A room of its own for a developer to test in, so that nobody's phone rings for it.
  if (urlPath === '/admin/test-room') {
    const kit = loadKit();
    if (kit.testRoom) return reply(200, { room: kit.testRoom });
    let name;
    do { name = `r${crypto.randomBytes(5).toString('hex').slice(0, 8)}`; } while (roomExists(name));
    let title = 'Test room';
    for (let n = 2; roomCalled(title); n++) title = `Test room ${n}`;
    const problem = createRoom(name, '', title);
    if (problem) return reply(400, { error: problem });
    kit.testRoom = name;
    saveKit(kit);
    return reply(200, { room: name });
  }
  if (urlPath === '/admin/rename-room') {
    // Only the display name changes: nobody is disconnected, and links and phones go on working.
    const problem = setTitle(roomName, asked.newName);
    return problem ? reply(400, { error: problem }) : reply(200, {});
  }
  if (urlPath === '/admin/kick') {
    if (!/^[A-Za-z0-9-]{1,80}$/.test(String(asked.id || ''))) return reply(400, { error: 'no such connection' });
    const done = await mediaApi('POST', `/v3/webrtcsessions/kick/${asked.id}`);
    return reply(done ? 200 : 502, done ? {} : { error: 'The media server did not do it.' });
  }
  if (urlPath === '/admin/clear-chat') {
    clearChat(roomName);
    return reply(200, {});
  }
  if (!exists) return reply(404, { error: 'There is no room with that name.' });

  // How long a room's messages are kept: {"room", "days"}, 0 for as long as there is room.
  if (urlPath === '/admin/keep') {
    const days = Math.min(3650, Math.max(0, Math.round(Number(asked.days) || 0)));
    if (days) rooms[roomName].keepDays = days; else delete rooms[roomName].keepDays;
    saveRooms();
    pruneOldMessages();
    return reply(200, {});
  }
  // Removing a person: {"room", "by", "name"} stops that device writing to the room (it is told
  // so when it tries); "back": true lets it in again. Whoever knows the room's password can
  // still read it, so a password change goes with removing someone for good.
  if (urlPath === '/admin/remove-person') {
    const by = String(asked.by || '');
    if (!/^[a-f0-9]{16}$/.test(by)) return reply(400, { error: 'no such device' });
    const removed = (Array.isArray(rooms[roomName].removed) ? rooms[roomName].removed : []).filter((entry) => entry.by !== by);
    if (!asked.back) removed.push({ by, name: tidy(asked.name, 40) });
    if (removed.length) rooms[roomName].removed = removed; else delete rooms[roomName].removed;
    saveRooms();
    return reply(200, {});
  }

  if (urlPath === '/admin/delete-room') {
    fs.rmSync(chatFile(roomName), { force: true }); // while the room's id is still known
    fs.rmSync(filesDir(roomName), { recursive: true, force: true });
    delete rooms[roomName];
    saveRooms();
    for (const user of Object.values(users)) user.rooms = (user.rooms || []).filter((name) => name !== roomName);
    saveUsers();
    await disconnectRoom(roomName);
    clearChat(roomName);
    // (The room's entry stays until its emptied chat has been taken off the disk.)
    setTimeout(() => chatRooms.delete(roomName), 1000);
    return reply(200, {});
  }
  if (urlPath === '/admin/password') {
    if (!asked.generate && typed.length < PASSWORD_MIN) return reply(400, { error: tooShort });
    rooms[roomName].password = asked.generate ? makePassword() : typed;
    saveRooms();
    return reply(200, {});
  }
  if (urlPath === '/admin/new-link') {
    rooms[roomName].linkKey = makeLinkKey();
    saveRooms();
    return reply(200, {});
  }
  return reply(404, { error: 'not found' });
}

function answer(req, res) {
  const plainPath = (req.url || '').split('?')[0];
  if (plainPath === '/admin' || plainPath.startsWith('/admin/')) {
    return void handleAdmin(req, res, plainPath).catch(() => { if (!res.writableEnded) res.writeHead(500).end(); });
  }

  const media = MEDIA_PATH.exec(req.url || '');
  if (media) return passToMediaServer(req, res, media[1] + (media[2] || ''));

  const chat = CHAT_ROOM.exec((req.url || '').split('?')[0]);
  if (chat) {
    let roomName = chat[1];
    try { roomName = decodeURIComponent(roomName); } catch { /* keep it as sent */ }
    return handleChat(req, res, roomName, new URL(req.url, 'http://localhost').searchParams);
  }

  if (/^(\/call)?\/google$/.test((req.url || '').split('?')[0])) return handleGooglePage(req, res);

  if (req.method !== 'GET' && req.method !== 'HEAD') {
    res.writeHead(405).end();
    return;
  }

  let urlPath;
  try {
    urlPath = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
  } catch {
    res.writeHead(400).end();
    return;
  }
  // From outside, the page lives under /call (the https front takes that off before it gets
  // here). The same address is answered at home too, so that one link works in both places.
  if (urlPath === '/call') {
    res.writeHead(302, { Location: '/call/' + (req.url.includes('?') ? req.url.slice(req.url.indexOf('?')) : '') }).end();
    return;
  }
  if (urlPath.startsWith('/call/')) urlPath = urlPath.slice('/call'.length);
  const app = APP_PATH.exec(urlPath);
  if (app) return sendApp(req, res, app[1]);
  // The developer's download page (see handleKit). The page itself holds nothing private: the
  // files are only handed over for the key in the link.
  if (urlPath === '/kit') {
    return fs.readFile(path.join(__dirname, 'kit.html'), (error, data) => {
      if (error) return res.writeHead(404).end();
      res.writeHead(200, { 'Content-Type': TYPES['.html'], 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer' }).end(data);
    });
  }
  if (urlPath.endsWith('/')) urlPath += 'index.html';

  // Resolve inside ROOT only; anything that escapes it is refused.
  const file = path.resolve(ROOT, '.' + urlPath);
  if (file !== ROOT && !file.startsWith(ROOT + path.sep)) {
    res.writeHead(403).end();
    return;
  }

  fs.readFile(file, (error, data) => {
    if (error) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }).end('Not found');
      return;
    }
    res.writeHead(200, {
      'Content-Type': TYPES[path.extname(file).toLowerCase()] || 'application/octet-stream',
      // (The person detector under /vendor/ is large and never changes: browsers may keep it.)
      'Cache-Control': urlPath.startsWith('/vendor/') ? 'public, max-age=604800' : 'no-store',
    });
    res.end(req.method === 'HEAD' ? undefined : data);
  });
}

http.createServer(answer).listen(PORT, '0.0.0.0', () => {
  console.log(`Viewer: http://localhost:${PORT}/?room=x6`);
});

// Also on the ordinary web port, so that on the home network the admin page is simply
// http://home/admin with no number after it. The router does not pass this port in from outside.
// If another program has the port, keep trying quietly until it is free.
const PLAIN_PORT = 80;
function listenOnPlainPort() {
  const plain = http.createServer(answer);
  plain.on('error', () => setTimeout(listenOnPlainPort, 15000));
  plain.listen(PLAIN_PORT, '0.0.0.0', () => console.log(`Admin: http://home/admin (port ${PLAIN_PORT})`));
}
if (PORT !== PLAIN_PORT) listenOnPlainPort();
