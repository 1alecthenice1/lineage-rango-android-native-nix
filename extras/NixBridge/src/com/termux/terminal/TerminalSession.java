package com.termux.terminal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * NixBridge (2026-11-30): replaces Termux's TerminalSession, which started a local process
 * through JNI and pumped its pty with threads. In the Workstation screen the process lives in
 * ws-agent (the unprivileged Nix app) and bytes travel over the Workstation link, so this
 * session only feeds the emulator (main thread) and hands keyboard input and size changes to a
 * {@link Transport}. The public surface used by TerminalView and TerminalEmulator is kept.
 * Based on termux-app 8629e63 terminal-emulator/…/TerminalSession.java (Apache-2.0).
 */
public final class TerminalSession extends TerminalOutput {

    /** where input and size changes go (ws-agent's term_input / term_resize) */
    public interface Transport {
        void input(byte[] data);
        void resize(int columns, int rows);
    }

    /** output kept while no emulator exists yet (the size isn't known until shown) */
    private static final int EARLY_MAX = 256 * 1024;

    public final String id;
    public final String host;
    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    TerminalEmulator mEmulator;
    TerminalSessionClient mClient;
    private final Transport mTransport;
    private final Integer mTranscriptRows;
    private ByteArrayOutputStream mEarly = new ByteArrayOutputStream();
    private final byte[] mUtf8InputBuffer = new byte[5];
    private int mColumns, mRows;
    private boolean mRunning = true;
    private int mExitStatus;

    public TerminalSession(String id, String host, String name, Integer transcriptRows,
                           TerminalSessionClient client, Transport transport) {
        this.id = id;
        this.host = host;
        this.mSessionName = name;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mTransport = transport;
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mEmulator != null) mEmulator.updateTerminalSessionClient(client);
    }

    /** The view's size: create or reflow the emulator, and tell the remote pty. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            if (mEarly != null && mEarly.size() > 0) {
                byte[] b = mEarly.toByteArray();
                mEmulator.append(b, b.length);
            }
            mEarly = null;
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
        if (columns != mColumns || rows != mRows) {
            mColumns = columns;
            mRows = rows;
            if (mRunning) mTransport.resize(columns, rows);
        }
    }

    public int getColumns() { return mColumns; }

    public int getRows() { return mRows; }

    /** Output from the remote process (main thread). */
    public void feed(byte[] data) {
        if (data.length == 0) return;
        if (mEmulator == null) {
            mEarly.write(data, 0, data.length);
            if (mEarly.size() > EARLY_MAX) {                     // keep the newest output only
                byte[] all = mEarly.toByteArray();
                mEarly = new ByteArrayOutputStream();
                mEarly.write(all, all.length - EARLY_MAX, EARLY_MAX);
            }
            return;
        }
        mEmulator.append(data, data.length);
        notifyScreenUpdate();
    }

    /** A redraw from ws-agent (term_snapshot): clear everything, then replay the output. */
    public void replace(byte[] snapshot) {
        if (mEmulator == null) {
            mEarly = new ByteArrayOutputStream();
            feed(snapshot);
            return;
        }
        byte[] ris = "\033c".getBytes(StandardCharsets.US_ASCII);   // full reset: screen + scrollback
        mEmulator.append(ris, ris.length);
        feed(snapshot);
        notifyScreenUpdate();
    }

    /** The remote process ended (term_exit). reconnectable: a tmux tab whose session may
     *  still be there (a dropped ssh connection) — Enter re-attaches instead of closing. */
    public void ended(int exitCode, boolean reconnectable) {
        synchronized (this) {
            mRunning = false;
            mExitStatus = exitCode;
        }
        String msg = "\r\n[" + (reconnectable ? "Disconnected" : "Process completed")
                + (exitCode > 0 ? " (code " + exitCode + ")" : exitCode < 0 ? " (signal " + (-exitCode) + ")" : "")
                + (reconnectable ? " - press Enter to reconnect, long-press the tab to close]" : " - press Enter]");
        feed(msg.getBytes(StandardCharsets.UTF_8));
        mClient.onSessionFinished(this);
    }

    /** The terminal title as set through escape sequences, or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /** Write data to the remote process. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (!isRunning() || count <= 0) return;
        byte[] copy = new byte[count];
        System.arraycopy(data, offset, copy, 0, count);
        mTransport.input(copy);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. (Termux) */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }
        int p = 0;
        if (prependEscape) mUtf8InputBuffer[p++] = 27;
        if (codePoint <= 0b1111111) {
            mUtf8InputBuffer[p++] = (byte) codePoint;
        } else if (codePoint <= 0b11111111111) {
            mUtf8InputBuffer[p++] = (byte) (0b11000000 | (codePoint >> 6));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= 0b1111111111111111) {
            mUtf8InputBuffer[p++] = (byte) (0b11100000 | (codePoint >> 12));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else {
            mUtf8InputBuffer[p++] = (byte) (0b11110000 | (codePoint >> 18));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[p++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, p);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the client that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    public void reset() {
        if (mEmulator == null) return;
        mEmulator.reset();
        notifyScreenUpdate();
    }

    public synchronized boolean isRunning() {
        return mRunning;
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }
}
