# Native Panes and Evidence Dock

## Native Terminal Splits

Each split pane owns an independent `TerminalView`, PTY size, scroll offset, selection, and font scale without requiring `tmux`:
- Single-pane mode displays a compact title header with permanent **Sessions** and (when a paired split is collapsed/maximized) **Restore split** buttons; dual-pane mode hides the global header in favor of per-pane headers (teal border + filled marker on the focused pane).
- Open splits via **Sessions → Split → Split with a new session** or long-press a drawer row → **Open beside current**. **Split** supports side-by-side, top/bottom, swap, 25%–75% divider drag/slider resize, maximize/restore, and keep-active-only (none of which kill the background session; only confirmed **Exit session** terminates it).
- Auto-collapses to the active pane below `600dp` of window width (cover screen) or when stacked panes no longer fit, restoring automatically when room returns. An even stack needs `312dp` of height: `48dp` header + `96dp` terminal + `4dp` borders per pane, plus a `16dp` divider. Uneven splits need more height to fit the smaller pane.

## Adaptive Extra Keys & Control Editor

Default right-aligned controls use `>= 48dp` touch targets and compact from two rows into one horizontally scrollable `48dp` row whenever usable height after system bars + IME drops below `336dp`:

| Row 1 | `Ctrl / Prev` | `Alt / Next` | `Up / PageUp` | `Esc` | `Tab` | `Sessions` |
|---|---|---|---|---|---|---|
| Row 2 | `+ (New)` | `Left` | `Down / PageDown` | `Right` | `Next` | `Keyboard / Compose` |

Open **Sessions → Customize controls** (or **Settings → Termux → Terminal I/O → Customize controls**) to drag/reorder keys, add rows, define literal-text or macro keys, **Save**, **Cancel**, or **Reset** to Fold defaults or `termux.properties` `extra-keys`.

## Evidence Dock

Open via **Sessions → Compose** or swipe up on **Keyboard** (collapses when closed, restoring saved toolbar visibility):
- Targets a specific **Termux session** (never auto-submits without explicit user action). Drafts cap at `16,384` chars and persist per session across lifecycle boundaries (**More → Recover a saved draft** recovers or deletes orphaned drafts).
- **Add files**, Android share-sheet intents, and terminal selection **Stage selection in Dock** stream `content://` URIs off-UI into `~/.local/share/termux/evidence/` (max `32 MiB`/file, `8` files/draft, all-or-nothing batch import) and insert local path references. Removing a draft chip never deletes already-imported files on disk.
- **Insert** pastes without Enter; **Send ↵** confirms pasting + Enter. Both use atomic `TerminalEmulator.tryPaste` and block multiline delivery when the foreground app has not enabled bracketed paste (DECSET 2004).
