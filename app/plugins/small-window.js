const { AndroidConfig, withAndroidManifest } = require('expo/config-plugins');

/** Lets the call go on in Android's small window over other apps. */
module.exports = (config) => withAndroidManifest(config, (made) => {
  const { $ } = AndroidConfig.Manifest.getMainActivityOrThrow(made.modResults);
  $['android:supportsPictureInPicture'] = 'true';
  // (The window changes size without the app starting again.)
  const changes = new Set(($['android:configChanges'] ?? '').split('|').filter(Boolean));
  for (const one of ['screenSize', 'smallestScreenSize', 'screenLayout', 'orientation']) changes.add(one);
  $['android:configChanges'] = [...changes].join('|');
  return made;
});
