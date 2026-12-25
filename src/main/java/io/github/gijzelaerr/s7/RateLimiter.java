package io.github.gijzelaerr.s7;

import java.util.function.LongSupplier;

/**
 * A per-client request rate limiter (python-snap7's {@code RequestRateLimiter}). {@link Algorithm#FIXED} spaces
 * requests evenly; {@link Algorithm#TOKEN_BUCKET} allows bursts of {@code burstCapacity} and refills at the rate. A
 * rate of zero disables limiting.
 */
public final class RateLimiter {
    /** How requests are spaced. */
    public enum Algorithm { FIXED, TOKEN_BUCKET }

    /** What happens to a request that would exceed the rate. */
    public enum Behavior { BLOCK, RAISE }

    private final double rate;
    private final Algorithm algorithm;
    private final Behavior behavior;
    private final int burstCapacity;
    private final LongSupplier clockNanos;
    private double nextRequest;
    private double tokens;
    private double lastRefill;

    /** A disabled limiter. */
    public RateLimiter() {
        this(0, Algorithm.FIXED, Behavior.BLOCK, null);
    }

    public RateLimiter(double maxRequestsPerSecond, Algorithm algorithm, Behavior behavior, Integer burstCapacity) {
        this(maxRequestsPerSecond, algorithm, behavior, burstCapacity, System::nanoTime);
    }

    RateLimiter(double maxRequestsPerSecond, Algorithm algorithm, Behavior behavior, Integer burstCapacity,
            LongSupplier clockNanos) {
        if (!Double.isFinite(maxRequestsPerSecond) || maxRequestsPerSecond < 0) {
            throw new IllegalArgumentException("max_requests_per_second must be a finite non-negative number");
        }
        if (burstCapacity != null && burstCapacity < 1) {
            throw new IllegalArgumentException("rate_limit_burst must be at least 1");
        }
        this.rate = maxRequestsPerSecond;
        this.algorithm = algorithm;
        this.behavior = behavior;
        this.burstCapacity = burstCapacity != null ? burstCapacity : Math.max(1, (int) Math.ceil(rate));
        this.clockNanos = clockNanos;
        double now = now();
        this.nextRequest = now;
        this.tokens = this.burstCapacity;
        this.lastRefill = now;
    }

    private double now() {
        return clockNanos.getAsLong() / 1e9;
    }

    /** Whether limiting is active. */
    public boolean isEnabled() {
        return rate > 0;
    }

    /** The most requests per second; 0 without a limit. */
    public double getRate() {
        return rate;
    }

    /** Reserves one request and returns the delay it must wait, in seconds. */
    synchronized double reserve() {
        if (!isEnabled()) {
            return 0;
        }
        double now = now();
        if (algorithm == Algorithm.FIXED) {
            double delay = Math.max(0, nextRequest - now);
            if (delay > 0 && behavior != Behavior.BLOCK) {
                reject();
            }
            nextRequest = now + delay + 1.0 / rate;
            return delay;
        }
        if (now > lastRefill) {
            tokens = Math.min(burstCapacity, tokens + (now - lastRefill) * rate);
            lastRefill = now;
        }
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return 0;
        }
        double delay = (lastRefill - now) + (1.0 - tokens) / rate;
        if (behavior != Behavior.BLOCK) {
            reject();
        }
        tokens = 0;
        lastRefill = now + delay;
        return delay;
    }

    private void reject() {
        throw new S7RateLimitException(String.format(java.util.Locale.ROOT,
                "Request rejected: rate limit of %s requests/second exceeded", formatG(rate)));
    }

    private static String formatG(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }

    /** Waits for (or reserves) permission to send one request. */
    public void acquire() {
        double delay = reserve();
        if (delay > 0) {
            try {
                Thread.sleep((long) Math.ceil(delay * 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new S7Exception("Interrupted while waiting for the rate limit", e);
            }
        }
    }
}
