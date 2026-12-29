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

Keep boot scripts alive while supervised daemons run. When sessions, tracked tasks, wake locks, and pending file results are all empty, `TermuxService` stops and Android freezes cached processes within seconds.

If your existing `~/.termux/boot` script polls the `termux-services` supervisor, switch it to the recipe below. APK updates run existing boot scripts without rewriting them.

Start `termux-services` with `service-daemon start` (preserving `$PREFIX/var/run/service-daemon.pid` so `profile.d/start-services.sh` does not start a duplicate supervisor on shell login), then block on the supervisor PID with `exec waitpid` instead of polling with `tail -s 5 --pid=... -f /dev/null` (17,280 extra wakeups/day):

```sh
#!/data/data/com.termux/files/usr/bin/sh
export SVDIR="$PREFIX/var/service" LOGDIR="$PREFIX/var/log"
service-daemon start >/dev/null 2>&1
exec waitpid "$(cat "$PREFIX/var/run/service-daemon.pid")"
```

Notification **Exit** stops `TermuxService`, kills terminal sessions and pending-result plugin tasks, and untracks non-plugin boot tasks without killing them (so boot processes keep running until Android kills the process). Force-stopping Termux kills all processes and suppresses boot/update broadcasts until manually launched.

## Temporary Files on Service Shutdown

`TermuxService.onDestroy()` clears `$TMPDIR` files older than the configured age asynchronously on a single daemon executor (default: `3` days; cancelled if `TermuxService` starts again). To disable automatic exit cleanup in `~/.termux/termux.properties`:

```properties
delete-tmpdir-files-older-than-x-days-on-exit = -1
```
