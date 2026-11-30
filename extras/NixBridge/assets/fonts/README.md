# Terminal font

`JetBrainsMonoNerdFontMono-Regular.ttf` — JetBrains Mono patched by Nerd Fonts v3.4.0
(nixpkgs `nerd-fonts.jetbrains-mono` 3.4.0+2.304, the same file Nix-on-Droid's terminal uses as
`~/.termux/font.ttf`), sha256 in check-build.sh. Used by the Workstation terminal tabs so
nvim's file tree / bufferline icons draw (Android's monospace font has no Nerd Font glyphs).
Bundled rather than read from the Nix app: the privileged bridge doesn't parse font files the
unprivileged side can change.

Licences: JetBrains Mono — SIL Open Font License 1.1 (`JetBrainsMono-OFL.txt`); the Nerd Fonts
patcher and the added icon sets — `NerdFonts-LICENSE.txt` and `NerdFonts-license-audit.md`
(per icon set: MIT, CC BY 4.0, Apache 2.0, SIL OFL 1.1, …; attribution there).
