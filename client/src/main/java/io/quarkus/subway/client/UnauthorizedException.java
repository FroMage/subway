package io.quarkus.subway.client;

import java.io.IOException;

public class UnauthorizedException extends IOException {

    private final int statusCode;
    private final String body;

    public UnauthorizedException(int statusCode, String body) {
        super("HTTP " + statusCode + ": " + body);
        this.statusCode = statusCode;
        this.body = body;
    }

    public int statusCode() {
        return statusCode;
    }

    public String body() {
        return body;
    }
}
