package io.github.gijzelaerr.s7;

/** The request rate limit refused a request. */
public class S7RateLimitException extends S7Exception {
    private static final long serialVersionUID = 1L;

    public S7RateLimitException(String message) {
        super(message);
    }

    public S7RateLimitException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7RateLimitException(String message, Throwable cause) {
        super(message, cause);
    }
}
