# Workstation: Claude Code on the Fold (build 24+)

A native screen in the Nix bridge app (`extras/NixBridge`, launcher icon "Workstation") for
working with [Claude Code](https://docs.anthropic.com/en/docs/claude-code) on the unfolded
Fold: a chat with Claude, a file browser and code editor, diff cards to keep or drop each
change, and terminal tabs — one app instead of switching between a terminal and a chat.

## The split: the agent stays unprivileged

The bridge is a privileged system app (it can record audio, post notifications, talk to the
security chip). Claude Code runs commands. Those two must not meet in one process, so:

- **The agent** (`ws-agent`, a small Python program on Anthropic's Claude Agent SDK) runs in
  the Nix environment of Nix-on-Droid — the unprivileged `nix_app` domain from the native-Nix
  patches. Claude, its tools, the shells and the project files all live there. Every tool use
  that needs approval is sent to the screen and decided by the user.
- **The screen** only displays and sends the user's words, decisions and keystrokes. It runs no
  code from the Nix side and has no network permission.

They talk over an abstract unix socket the agent opens. The bridge starts the agent through
Nix-on-Droid's `RUN_COMMAND` with a fresh 32-byte token; the first line on the socket must
carry it, so other apps on the phone can't drive the agent. SELinux already allows the bridge
to connect into `nix_app` (`patches/system/sepolicy` 0003, the rule the Nix bridge itself
uses) — Workstation adds no new rule and no new permission. The agent keeps the conversation
and replays it when the screen reconnects, so closing the screen loses nothing. If the agent
dies while the screen is connected (killed, crashed, replaced by an update), the screen starts
it again by itself (build 28+; when it's in the background, on the next return), at most once
per 2 minutes so an agent that fails at start shows "Start again" instead of looping.

The agent is in [android-native-nix](https://github.com/1alecthenice1/android-native-nix)
`session/workstation/` (a home-manager module: `workstation.enable = true`); the protocol
below is all the screen depends on.

## What the screen does

- **Chat** with streaming replies, tool cards, and permission cards: Allow / Deny / Always
  for commands, **Keep / Drop** for file edits with a side-by-side (wide) or unified (narrow)
  diff. There is no "skip permissions" switch.
- **Files and editor**: a project browser and [CodeMirror 6](https://codemirror.net/) (MIT)
  with syntax highlighting; saving refuses to overwrite a file that changed since it was
  opened (Claude may have edited it). The file open in the editor goes with each message, so
  Claude knows what you are looking at.
- **Terminal tabs** (build 25+): Termux's `terminal-emulator` + `terminal-view` libraries
  (Apache-2.0, vendored in `src/com/termux` with the changes listed in
  `assets/licenses/termux/NOTICE.md`). The shells are pseudo-terminals owned by the agent —
  the screen only draws them, Termux's own JNI process code is left out. Every tab runs in
  tmux, so shells survive the agent restarting; tabs on another machine are `ssh -t <host>
  tmux new-session -A …` and come back with **Reconnect** after a dropped connection — by
  themselves (build 28+): a dropped remote tab retries every 15 s while the screen is open,
  for about 10 minutes, without taking the keyboard focus, so a tab to a machine that is
  rebooting reattaches when it is back. Extra
  keys in two rows (ESC, TAB, CTRL, ALT, arrows, `| ~ / -`; HOME, END, PGUP, PGDN, DEL,
  `_ = { } [ ] " $`), pinch to zoom, JetBrains Mono Nerd Font
  (OFL-1.1 + the Nerd Fonts licences, in `assets/fonts/`) so editor icons draw.
- **Run** on shell code blocks in Claude's replies types the command into the terminal
  without pressing Enter. **Attach to chat** (long-press a terminal selection) sends terminal
  output with the next message; **Open link** opens a selected URL.
- **Notifications** while the screen is closed: Claude needs a decision, Claude finished, a
  terminal rang the bell (`long-job; printf '\a'`) or a tab ended.
- **Dictation**: the microphone records on the phone and the agent transcribes offline with
  whisper — no audio leaves the phone.
- **Layouts follow the fold**: unfolded = files | chat, terminal below (drag the bar between
  them to resize; double-tap it for the default; typing in the terminal has its own size); folded = one pane at a
  time (Back returns to the chat); half-folded on a table = code on top, chat below.
- **Other machines**: the agent can relay a project to another machine over SSH, and
  terminals can open there. Which machines appear is the agent's configuration — the app
  names none. With several, the terminal bar's host button opens a menu and remembers the
  last choice. A typical loop: copy commands on one machine, reboot into the other, open a
  tab there and run them. A tab to a machine that is still booting shows "Disconnected —
  press Enter to reconnect".

## Security properties

- The page (a WebView with bundled assets, network loads blocked, no file or content access)
  talks to the native side through one message port. The native side forwards only chat and
  file operations to the agent; **terminal operations never come from the page**. Even
  injected content in a rendered reply can't type into a shell.
- **Run** passes printable text only (control characters that could act as Enter or start an
  escape sequence are stripped, natively and again in the agent), pastes with bracketed paste
  so the shell waits for Enter, and asks for confirmation in a native dialog before typing
  several lines.
- Notifications carry the event only ("Bell", "Finished"), never terminal output.
- The terminal font is bundled in the app rather than read from the Nix side: the privileged
  app doesn't parse font files that unprivileged code can change.
- When an update installs a newer agent than the one running (terminals keep an agent
  alive), the screen offers a restart instead of talking to old code.

## Protocol (JSON lines over the socket)

| screen → agent | agent → screen |
|---|---|
| `hello {token}` (first line) | `replay` … history … `replay_done {busy, project, host, hosts, terms, stale}` |
| `prompt {text, attachments}` (files, selections, terminal text) | `you`, `delta` (streaming), `message`, `thinking`, `status` |
| `decision {id, allow, always}`, `interrupt` | `tool`, `tool_result`, `ask {diff?}`, `answered` |
| `ls`, `read`, `write {base_hash}` | `listing`, `file`, `saved`, `conflict` |
| `sessions`, `resume`, `project {host?}`, `folders {host?}` | `sessions`, `ready`, `folders` |
| `transcribe {audio}` | `transcript` |
| `term_open {host, tmux}`, `term_input`, `term_resize`, `term_attach`, `term_paste`, `term_close {kill}` | `term_opened`, `term_output`, `term_snapshot`, `term_bell`, `term_exit` |

Terminal data is base64. A terminal's last 256 KB of output is kept for `term_attach`, then
its size is nudged so full-screen programs repaint; reading pauses while 1 MB waits for a slow
screen.

## Development

`steps/nixbridge-dev.sh build` compiles the same sources without a ROM build into a dev copy
(`…nixbridge.dev`). An ordinary app can't reach `nix_app`'s sockets, so the dev copy talks to
the agent over TCP on 127.0.0.1 and gets the INTERNET permission — the ROM bridge never does
(`steps/check-build.sh` checks both, and that the terminal classes, font and licences are in
the APK). The web page is bundled with `steps/workstation-web.sh` (CodeMirror, esbuild);
licences of the bundled packages are in `assets/ws/cm-licenses.txt`.
