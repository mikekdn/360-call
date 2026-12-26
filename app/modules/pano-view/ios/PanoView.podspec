Pod::Spec.new do |s|
  s.name           = 'PanoView'
  s.version        = '1.0.0'
  s.summary        = 'The 360 view, call sound and phone motion of 360 Call'
  s.license        = 'UNLICENSED'
  s.author         = '360 Call'
  s.homepage       = 'https://example.com'
  s.platforms      = { :ios => '16.4' }
  s.swift_version  = '5.9'
  s.source         = { git: '' }
  s.static_framework = true
  s.dependency 'ExpoModulesCore'
  s.dependency 'react-native-webrtc'
  s.dependency 'JitsiWebRTC'
  s.source_files = '**/*.swift'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
end
