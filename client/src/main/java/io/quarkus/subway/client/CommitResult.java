package io.quarkus.subway.client;

import java.util.List;

public record CommitResult(boolean success, String message, List<String> missing, List<String> errors) {
}
