package io.github.gijzelaerr.s7;

import java.time.Duration;

/** Durations as the millisecond counts sockets take. */
final class Timeouts {

    private Timeouts() {
    }

    /** {@code timeout} in whole milliseconds, rounded up, at most {@link Integer#MAX_VALUE}; it must be positive. */
    static int millis(Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("A timeout must be positive, got " + timeout);
        }
        if (timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) >= 0) {
            return Integer.MAX_VALUE;
        }
        return (int) timeout.plusNanos(999_999).toMillis();
    }

    /** {@code interval} in seconds; it must not be negative. */
    static double seconds(Duration interval) {
        if (interval.isNegative()) {
            throw new IllegalArgumentException("A duration must not be negative, got " + interval);
        }
        return interval.toSeconds() + interval.getNano() / 1e9;
    }
}
