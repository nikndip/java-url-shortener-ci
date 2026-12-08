package ru.shortener.core;

public final class LinkUnavailableException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final InactiveReason reason;

    public LinkUnavailableException(String message, InactiveReason reason) {
        super(message);
        this.reason = reason;
    }

    public InactiveReason reason() {
        return reason;
    }
}
