import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:flutter/services.dart';

/// Hands the excluded Wi-Fi networks to the root watcher on Android. While it is armed the
/// watcher stops and starts the service by itself, so the in-app SSID check stands down.
class RootSsidManager {
  final MethodChannel _channel;
  bool _active = false;

  RootSsidManager([this._channel = const MethodChannel('$packageName/root_ssid')]);

  bool get active => _active;

  Future<bool> sync(List<String> ssids) async {
    if (!system.isAndroid) {
      return false;
    }
    try {
      _active =
          await _channel.invokeMethod<bool>('sync', {'ssids': ssids}) ?? false;
    } catch (error) {
      commonPrint.log('root ssid sync error $error', logLevel: LogLevel.warning);
      _active = false;
    }
    return _active;
  }

  /// Whether the root watcher is up and on an excluded Wi-Fi right now.
  Future<bool> isHome() async {
    if (!system.isAndroid) {
      return false;
    }
    try {
      return await _channel.invokeMethod<bool>('isHome') ?? false;
    } catch (_) {
      return false;
    }
  }
}

final rootSsidManager = RootSsidManager();
