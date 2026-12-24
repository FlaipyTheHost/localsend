import 'package:flutter/foundation.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/util/native/channel/android_channel.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:logging/logging.dart';
import 'package:permission_handler/permission_handler.dart';

final _logger = Logger('KeepAlive');

/// Shows a permanent notification on Android that keeps the app reachable in the background,
/// even after it has been swiped away from the recent apps.
///
/// The quick tile only shows this device as reachable if [serverRunning] is true.
/// With [startOnBoot], the app also starts in the background after a reboot.
///
/// Must be called while the app is in the foreground, unless it is already running. Does nothing on other platforms.
Future<void> startKeepAlive({required bool startOnBoot, required bool serverRunning}) async {
  if (!checkPlatform([TargetPlatform.android])) {
    return;
  }

  await _start(startOnBoot: startOnBoot, serverRunning: serverRunning);

  // Android 13+: the service runs either way, but its notification is hidden without this permission.
  try {
    if (await Permission.notification.isDenied && await Permission.notification.request().isGranted) {
      // Post the notification again, now that it is allowed to be visible.
      await _start(startOnBoot: startOnBoot, serverRunning: serverRunning);
    }
  } catch (e) {
    _logger.warning('Could not request the notification permission', e);
  }
}

Future<void> stopKeepAlive() async {
  if (!checkPlatform([TargetPlatform.android])) {
    return;
  }
  await stopKeepAliveAndroid();
}

Future<void> _start({required bool startOnBoot, required bool serverRunning}) async {
  await startKeepAliveAndroid(
    channelName: t.settingsTab.general.runInBackground,
    title: t.appName,
    text: t.settingsTab.general.runInBackgroundNotification,
    exitLabel: t.tray.closeWindows,
    startOnBoot: startOnBoot,
    serverRunning: serverRunning,
  );
}
