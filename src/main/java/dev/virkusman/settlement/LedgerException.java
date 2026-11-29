package dev.virkusman.settlement;

import org.springframework.http.HttpStatus;

public class LedgerException extends RuntimeException {

    public enum Kind {
        ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND),
        ENTRY_NOT_FOUND(HttpStatus.NOT_FOUND),
        BATCH_NOT_FOUND(HttpStatus.NOT_FOUND),
        INSUFFICIENT_FUNDS(HttpStatus.UNPROCESSABLE_ENTITY),
        UNBALANCED_ENTRY(HttpStatus.UNPROCESSABLE_ENTITY),
        INVALID_ENTRY(HttpStatus.UNPROCESSABLE_ENTITY),
        CURRENCY_MISMATCH(HttpStatus.UNPROCESSABLE_ENTITY),
        IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY),
        ALREADY_REVERSED(HttpStatus.CONFLICT),
        DUPLICATE_ACCOUNT(HttpStatus.CONFLICT),
        CONTENTION(HttpStatus.SERVICE_UNAVAILABLE);

        private final HttpStatus status;

        Kind(HttpStatus status) {
            this.status = status;
        }

        public HttpStatus status() {
            return status;
        }

        public String slug() {
            return name().toLowerCase().replace('_', '-');
        }
    }

    private final Kind kind;

    public LedgerException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
