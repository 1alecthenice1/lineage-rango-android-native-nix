package com.termux.view;

/**
 * NixBridge (not from Termux): extra actions for the text-selection menu, offered when the
 * TerminalViewClient implements this — "Open link" (the selection is a URL) and "Attach to
 * chat" (the selection goes with the next Workstation message). Replaces Termux's "More…",
 * which opened a context menu this app doesn't have.
 */
public interface SelectionActions {
    void onAttachSelection(String text);

    void onOpenLink(String url);
}
