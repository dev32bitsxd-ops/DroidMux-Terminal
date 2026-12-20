package com.termux.terminal;

/**
 * DroidMux addition: a shell implemented in Java instead of a subprocess. The terminal emulator talks to it
 * instead of to a pty. Input from the user arrives in {@link #onInput}; output goes out through {@link VirtualHost}.
 */
public interface VirtualShell {

    /** Output channel handed to the shell. Both methods may be called from any thread. */
    interface VirtualHost {
        /** Send bytes to the terminal screen. */
        void output(byte[] data, int length);

        /** End the session with the given status. */
        void exit(int status);
    }

    /** Called on the main thread once the terminal size is known. */
    void onStart(VirtualHost host, int columns, int rows);

    /** User input, called on the main thread. */
    void onInput(byte[] data, int offset, int count);

    /** Terminal size changed, called on the main thread. */
    void onResize(int columns, int rows);

    /** Session is being killed, called on the main thread. */
    void onKill();
}
