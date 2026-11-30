# Termux terminal-emulator + terminal-view (vendored)

Source: https://github.com/termux/termux-app, commit `8629e63` (2026-09-26), directories
`terminal-emulator/src/main/java/com/termux/terminal` and
`terminal-view/src/main/java/com/termux/view`, vendored as `extras/NixBridge/src/com/termux`
(this notice and the licence ship inside the APK under `assets/licenses/termux/`). These two libraries are licensed under the
**Apache License 2.0** (`LICENSE-Apache-2.0.txt`; termux-app's LICENSE.md lists them as
exceptions to the app's GPLv3, they derive from jackpal's Android-Terminal-Emulator). No other
termux-app code is used.

Used by the Workstation screen's terminal tabs (lineage/rango/nixbridge/Terminals.java): the
shells run in ws-agent in the Nix app, these classes only emulate and draw the terminal.

Changes made here (2026-11-30):
- `terminal/TerminalSession.java`: rewritten — no local process, JNI or I/O threads; output is
  fed from the Workstation link, input and size changes go to a `Transport` (ws-agent's
  term_input / term_resize); output before the first size is buffered (256 KB); `replace()`
  for redraw snapshots, `ended()` for a remote exit.
- `terminal/JNI.java` and the native `jni/termux.c`: not included.
- All files: `androidx.annotation` imports and annotations (`@NonNull`, `@Nullable`,
  `@RequiresApi`) removed (framework APIs only).
- `view/textselection/TextSelectionCursorController.java`: the Copy / Paste / More… menu
  labels inlined instead of `R.string`.
- `view/textselection/TextSelectionHandleView.java`: the selection-handle drawables looked up
  by name (`handle()`); the two drawables are in `res/drawable/text_select_handle_*`.
- `view/textselection/TextSelectionCursorController.java`: "More…" (a context menu this app
  doesn't have) replaced by "Open link" (the selection is a URL) and "Attach to chat", offered
  when the client implements the new `view/SelectionActions.java` (written here, not Termux's).
- `terminal/TerminalSession.ended()` takes a "reconnectable" flag (tmux tabs: "Disconnected -
  press Enter to reconnect").
