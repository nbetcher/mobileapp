package io.rebble.libpebblecommon.automation

/** Outcome of setting the watch clock and reading it back. [skewSeconds] is watch minus phone. */
public sealed interface TimeSyncResult {
    public data class Success(val skewSeconds: Long) : TimeSyncResult
    public data class Mismatch(val skewSeconds: Long) : TimeSyncResult
    public data object Timeout : TimeSyncResult
}
