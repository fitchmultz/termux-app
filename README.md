# Termux Fold

Termux Fold is a personal fork of [Termux](https://github.com/termux/termux-app) for ARM64 Android devices, designed around the Samsung Galaxy Z Fold 8. Work in two terminals on the unfolded screen, then close the phone and keep typing in the active session.

## Working on a Fold

- **Split the terminal.** Use **Sessions → Split** to run an editor beside a shell or stack two sessions. Each pane has its own scroll position and text size. The split returns when there's room again.
- **Keep frequently used keys in reach.** Customize the extra keys for shortcuts like Ctrl, Esc, and Tab. When the keyboard leaves little room, the controls collapse into a single scrollable row.
- **Prepare input before sending it.** Open **Sessions → Compose** to stage selected text or files in the Evidence Dock. Share a file from Android to insert its local path. Choose **Insert** to paste without pressing Enter or **Send** to submit it.
- **Start working offline.** Fresh installs include Git, SSH, tmux, ripgrep, jq, and other [command-line tools](tools/bootstrap/README.md). Bash stays the default. Updating the app leaves existing packages alone.

See the [workbench guide](FOLD_WORKBENCH.md) for gestures, pane controls, and saved drafts.

## Install or update

The latest [published APK](https://github.com/fitchmultz/termux-app/releases/tag/fold-v0.119.0-fold.19) is **fold-v0.119.0-fold.19**. This README describes **`fold/main` (`0.119.0-fold.26`, see `gradle.properties`)**, which includes changes beyond that release.

**Keep your existing data.** Back up first. To update Termux Fold, use an APK signed with the same Fold key and a higher version code, then choose **Update**. Uninstalling deletes Termux's private files. Stock Termux and Fold use the same Android package name but different signing keys, so one cannot update the other.

For clipboard and other Android APIs, install the [Termux:API companion](docs/TERMUX_API_COMPANION.md) signed with the same Fold key. The bundled command-line client alone isn't enough. Don't mix Fold and stock plugins.

See the [release profile](FOLD_PROFILE.md) and [signed update instructions](docs/CI_RUNNER.md#creating-a-signed-update) for compatibility and signing details. A signed workflow build uses the selected release tag, not later branch changes.

## Project references

- [Android background work and boot scripts](docs/ANDROID_BACKGROUND.md)
- [Fork changes](FORK_CHANGES.md) and [guide for AI agents exploring or editing this repo](AGENTS.md)
- [Upstream Termux documentation](https://github.com/termux/termux-app#readme) and [upstream license](https://github.com/termux/termux-app/blob/master/LICENSE.md). Upstream installation instructions apply to stock Termux only. See [LICENSE.md](LICENSE.md) for this fork's license and exceptions.
