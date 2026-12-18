#
# flutter_native_callkit — CallKit + PushKit for Flutter (iOS part).
#
Pod::Spec.new do |s|
  s.name             = 'flutter_native_callkit'
  s.version          = '0.1.0'
  s.summary          = 'Native call screens for Flutter messengers: CallKit + PushKit.'
  s.description      = 'CallKit + PushKit for Flutter messengers: one call at a time, by id, private by default.'
  s.homepage         = 'https://github.com/kennss/flutter_native_callkit'
  s.license          = { :file => '../LICENSE' }
  s.author           = { 'Calida Lab' => 'Kennt Kim' }
  s.source           = { :path => '.' }
  s.source_files     = 'flutter_native_callkit/Sources/flutter_native_callkit/**/*.swift'
  s.resource_bundles = { 'flutter_native_callkit_privacy' => ['flutter_native_callkit/Sources/flutter_native_callkit/PrivacyInfo.xcprivacy'] }
  s.dependency 'Flutter'
  s.frameworks       = 'CallKit', 'PushKit', 'AVFoundation'
  s.platform         = :ios, '15.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES', 'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386' }
  s.swift_version    = '5.0'
end
