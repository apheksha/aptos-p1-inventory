package com.aptos.inventory.web;

/**
 * An HTTP status plus a JSON body. Services return these (instead of throwing) because the
 * idempotency store has to persist the exact response and replay it later.
 */
public record ApiResponse(int status, String body) {

    public static ApiResponse of(int status, Object payload) {
        return new ApiResponse(status, Json.write(payload));
    }

    public static ApiResponse error(int status, String code, String message) {
        return of(status, Json.obj("error", code, "message", message));
    }

    /** Thrown while validating a request; carries the response to send back. */
    public static final class Rejected extends RuntimeException {
        private final ApiResponse response;

        public Rejected(int status, String code, String message) {
            super(code + ": " + message);
            this.response = error(status, code, message);
        }

        public ApiResponse response() {
            return response;
        }
    }
}
