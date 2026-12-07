# Locked Offline Bootstrap (`tools/bootstrap/`)

Generates the reproducible `apt-android-7` `arm64-v8a` bootstrap ZIP embedded into fresh Termux Fold installations, adding `git`, `openssh`, `tmux`, `jq`, `ripgrep`, `fd`, `fzf`, `rsync`, `tree`, `zip`, `wget`, `zsh`, `zsh-completions`, `lsd`, `bat`, `git-delta`, `direnv`, `git-lfs`, `chezmoi`, and `termux-api` (121 total packages in `bootstrap.lock.json`) without first-launch network access.

## Existing Installations & Boundaries

- **Never overwrites nonempty `$PREFIX`:** `TermuxInstaller` returns early when `/data/data/com.termux/files/usr` is already populated. On existing installs, run `pkg update && pkg install ...` explicitly.
- **No auto-started daemons or baked secrets:** `sshd` and `ssh-agent` stay disabled; SSH host keys generate on-device during first-launch offline `postinst`, never inside the APK. Node/Python/compilers and the Fold-signed `com.termux.api` APK ([../../docs/TERMUX_API_COMPANION.md](../../docs/TERMUX_API_COMPANION.md)) remain separate.

## lsof eventpoll backport

`tools/bootstrap/lsof/` backports the upstream Linux `eventpoll` crash fix onto the locked Termux `lsof` package as a distinctly versioned, hash-pinned local `.deb` included in fresh Fold prefixes. Existing prefixes require installing that updated package explicitly rather than merely updating the Termux Fold APK.

## Delivery, Verification & Maintenance

- `bootstrap.lock.InRelease` + `bootstrap.lock.json` pin PGP-authenticated Termux Releases metadata and every `.deb` URL, version, architecture, and SHA-256; `snapshots.json` provides a content-addressed public archive fallback (using the same-repo GitHub REST asset fallback on HTTP 5xx browser-URL failures) without relaxing any member hash check.
- `bootstrap.py` validates package/control paths, dpkg `.md5sums`, ELF `arm64`/API closure, and manifest-preserved owner-execute bits, emitting deterministic ZIP archives.

```sh
# Fast unit suites:
python3 -B -m unittest discover -s tools/bootstrap

# Refresh lock intentionally (requires review + snapshot archive):
python3 tools/bootstrap/bootstrap.py lock
python3 tools/bootstrap/snapshot.py archive
```
