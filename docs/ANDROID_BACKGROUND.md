# Background Sessions on Android

A pane showing `[Process completed (signal 9) - press Enter]` means Android or another process sent `SIGKILL` (even if other Termux panes stayed alive).

## Child-Process Restrictions (Android 12+)

Android's phantom/child-process monitor (default 32 across all apps) and excessive-CPU policy can kill background child processes regardless of battery exemptions or Recents pinning ([termux/termux-app#2366](https://github.com/termux/termux-app/issues/2366)). On Galaxy Z Fold 8 (Android 17 / One UI 9):
1. Enable **Settings → Developer options → Disable child process restrictions** (re-verify after OS updates).
2. Inspect recurring kills promptly before log rollover:
   ```sh
   adb logcat -d -b events -b system -v threadtime | grep -Ei 'am_kill|phantom|lmkd|termux'
   ```

## Start programs at boot

After device reboot (first unlock) or Termux Fold APK update, this fork executes regular files in `~/.termux/boot` in name order without needing a separate Termux:Boot APK (stock plugin APKs have incompatible signing keys).

Keep boot scripts alive while supervised daemons run—if all sessions, tracked tasks, and wake locks exit, `TermuxService` stops and Android freezes cached processes within seconds:

```sh
#!/data/data/com.termux/files/usr/bin/sh
export SVDIR="$PREFIX/var/service" LOGDIR="$PREFIX/var/log"
service-daemon start >/dev/null 2>&1
exec tail -s 5 --pid="$(cat "$PREFIX/var/run/service-daemon.pid")" -f /dev/null
```

Notification **Exit** stops `TermuxService` and untracks boot tasks until Termux is reopened; force-stopping Termux suppresses boot/update broadcasts until manually launched.

## Temporary Files on Service Shutdown

If clearing `$TMPDIR` on service destroy causes slow shutdowns or ANRs with large temp trees, disable automatic exit cleanup in `~/.termux/termux.properties`:

```properties
delete-tmpdir-files-older-than-x-days-on-exit = -1
```
