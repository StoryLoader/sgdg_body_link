Pod::Spec.new do |s|
  s.name             = 'sgdg_body_link'
  s.version          = '0.1.0'
  s.summary          = 'Reads workouts and heart rate from Apple Health, and live heart rate from Bluetooth sensors.'
  s.homepage         = 'https://github.com/StoryLoader/sgdg_body_link'
  s.license          = { :type => 'MIT', :file => '../LICENSE' }
  s.author           = 'OllaGo'
  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*'
  s.dependency 'Flutter'
  s.frameworks       = 'HealthKit', 'CoreBluetooth', 'CoreLocation'
  s.platform         = :ios, '14.0'
  s.swift_version    = '5.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES', 'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386' }
end
