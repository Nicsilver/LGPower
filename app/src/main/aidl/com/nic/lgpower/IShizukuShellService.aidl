package com.nic.lgpower;

/**
 * Binder interface between the app and its Shizuku UserService (running as the ADB shell
 * or root user). The UserService executes one read-only shell command at a time, keeps the
 * captured output in memory bounded by maxBytes, and returns small metadata; the app then
 * pulls the output in chunks so large system logcat dumps never exceed Binder's ~1 MB
 * transaction limit.
 *
 * Transaction 16777114 is the reserved "destroy" transaction Shizuku sends when the
 * service is unbound/removed (see Shizuku-API docs).
 */
interface IShizukuShellService {
    void destroy() = 16777114;

    /**
     * Runs [command] through /system/bin/sh -c with a hard timeout. Keeps at most
     * [maxBytes] bytes of combined stdout+stderr: the first bytes when [keepTail] is
     * false, the last bytes when it is true. Returns key=value metadata (exit, timedOut,
     * bytes, truncated, durationMs, error).
     */
    String run(String command, int timeoutMs, int maxBytes, boolean keepTail) = 1;

    /** Returns up to [length] bytes of the last command's output starting at [offset]. */
    byte[] readChunk(int offset, int length) = 2;
}
