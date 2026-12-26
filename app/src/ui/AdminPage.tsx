import { WebView } from 'react-native-webview';

import { app } from '../app/app';
import { cards } from '../app/cards';

/**
 * The server's own admin page, drawn to sit in a card of the app: the accounts, or one room's name,
 * password, link, chat and people. It asks the app for the signed-in account's key, which is what
 * the server goes by.
 */
export function AdminPage({ server, room }: { server: string; room?: string }) {
  const page = `${server}${server.startsWith('https:') ? '/call/admin' : '/admin'}`;
  return (
    <WebView
      source={{ uri: `${page}?card=1&${room ? `room=${encodeURIComponent(room)}` : 'only=users'}` }}
      // (As JSON, so that whatever is in the key stays a piece of text.)
      injectedJavaScriptBeforeContentLoaded={`window.X6Admin = { key: () => ${JSON.stringify(app.accountKey)} }; true;`}
      injectedJavaScriptBeforeContentLoadedForMainFrameOnly
      // Keeps the page to itself: the key must not go to any other place.
      onShouldStartLoadWithRequest={({ url }) => url.split(/[?#]/)[0] === page}
      originWhitelist={[server]}
      incognito setSupportMultipleWindows={false}
      onError={() => cards.tell('Admin', 'Could not reach the server.')}
      style={{ flex: 1, backgroundColor: 'transparent' }} />
  );
}
