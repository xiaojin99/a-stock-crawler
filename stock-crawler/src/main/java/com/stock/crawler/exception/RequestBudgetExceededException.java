package com.stock.crawler.exception;

import java.net.SocketTimeoutException;

/** Local queue/operation budget exhaustion is distinct from a provider transport failure. */
public final class RequestBudgetExceededException extends SocketTimeoutException {
    public RequestBudgetExceededException(String message) { super(message); }
    public RequestBudgetExceededException(String message, Throwable cause) {
        super(message); initCause(cause);
    }
}
