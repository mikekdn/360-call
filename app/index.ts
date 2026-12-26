import { registerRootComponent } from 'expo';

import { AppRegistry } from 'react-native';

import App from './App';
import { startLog } from './src/ui/logFile';

startLog();
// Android stops the clocks of an app that is not on screen unless a task runs. This one does nothing but
// run, for as long as modules/pano-view says: during a call, and while rooms are listened to.
AppRegistry.registerHeadlessTask('KeepGoing', () => () => new Promise(() => {}));

// registerRootComponent calls AppRegistry.registerComponent('main', () => App);
// It also ensures that whether you load the app in Expo Go or in a native build,
// the environment is set up appropriately
registerRootComponent(App);
