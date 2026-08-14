package io.quarkus.subway.client;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;

public class SubwayClient implements Closeable {

    private final String host;
    private final int port;
    private final String token;
    private final Vertx vertx;
    private final HttpClient httpClient;

    public SubwayClient(String serverTarget, String token) {
        String[] parts = serverTarget.split(":");
        this.host = parts[0];
        this.port = parts.length > 1 ? Integer.parseInt(parts[1]) : 80;
        this.token = token;
        this.vertx = Vertx.vertx();
        this.httpClient = vertx.createHttpClient();
    }

    public NegotiateResult negotiate(String releaseId, List<ManifestEntry> entries) throws IOException {
        String json = buildManifestJson(releaseId, entries);
        String body = postJson("/api/v2/negotiate", json);
        return parseNegotiateResponse(body);
    }

    public UploadResult upload(String releaseId, Iterable<UploadEntry> entries) throws IOException {
        return upload(releaseId, entries, Collections.emptyMap(), null);
    }

    public UploadResult upload(String releaseId, Iterable<UploadEntry> entries,
            Map<String, String> extraQueryParams) throws IOException {
        return upload(releaseId, entries, extraQueryParams, null);
    }

    public UploadResult upload(String releaseId, Iterable<UploadEntry> entries,
            UploadProgressListener listener) throws IOException {
        return upload(releaseId, entries, Collections.emptyMap(), listener);
    }

    public UploadResult upload(String releaseId, Iterable<UploadEntry> entries,
            Map<String, String> extraQueryParams, UploadProgressListener listener) throws IOException {
        StringBuilder path = new StringBuilder("/api/v2/upload-async?releaseId=").append(releaseId);
        for (Map.Entry<String, String> param : extraQueryParams.entrySet()) {
            path.append('&').append(param.getKey()).append('=').append(param.getValue());
        }

        int total = entries instanceof Collection<?> c ? c.size() : -1;

        try {
            HttpClientRequest request = httpClient
                    .request(HttpMethod.POST, port, host, path.toString())
                    .toCompletionStage().toCompletableFuture().join();

            request.setChunked(true);
            request.putHeader("Content-Type", "application/octet-stream");
            if (token != null) {
                request.putHeader("Authorization", "Bearer " + token);
            }

            var responseFuture = request.response()
                    .compose(resp -> {
                        int status = resp.statusCode();
                        return resp.body().map(buf -> {
                            String respBody = buf.toString();
                            if (status == 401) {
                                throw new CompletionException(new UnauthorizedException(status, respBody));
                            }
                            if (status != 200) {
                                throw new CompletionException(
                                        new IOException("Upload failed (HTTP " + status + "): " + respBody));
                            }
                            return respBody;
                        });
                    })
                    .toCompletionStage().toCompletableFuture();

            int current = 0;
            for (UploadEntry entry : entries) {
                request.write(buildFrame(entry.path(), entry.content()));
                current++;
                if (listener != null) {
                    listener.onFileUploaded(entry.path(), entry.content().length, current, total);
                }
            }
            request.end();

            String responseBody = responseFuture.join();
            return parseUploadResponse(responseBody);
        } catch (CompletionException e) {
            if (e.getCause() instanceof UnauthorizedException ua) {
                throw ua;
            }
            throw new IOException("Upload failed", e.getCause());
        }
    }

    public CommitResult commit(String releaseId) throws IOException {
        return commit(releaseId, null);
    }

    public CommitResult commit(String releaseId, CommitProgressListener listener) throws IOException {
        String json = "{\"releaseId\":\"" + releaseId + "\"}";
        CompletableFuture<CommitResult> resultFuture = new CompletableFuture<>();

        try {
            HttpClientRequest request = httpClient
                    .request(HttpMethod.POST, port, host, "/api/v2/commit")
                    .toCompletionStage().toCompletableFuture().join();

            request.putHeader("Content-Type", "application/json");
            request.putHeader("Accept", "text/event-stream");
            if (token != null) {
                request.putHeader("Authorization", "Bearer " + token);
            }

            request.response().onSuccess(resp -> {
                int status = resp.statusCode();
                if (status == 401) {
                    resultFuture.completeExceptionally(new UnauthorizedException(status, ""));
                    return;
                }
                StringBuilder buf = new StringBuilder();
                resp.handler(chunk -> {
                    buf.append(chunk.toString());
                    processSseBuffer(buf, listener, resultFuture);
                });
                resp.endHandler(v -> {
                    if (!resultFuture.isDone()) {
                        String remaining = buf.toString().trim();
                        if (!remaining.isEmpty()) {
                            for (String line : remaining.split("\n")) {
                                if (line.startsWith("data:")) {
                                    handleSseData(line.substring(5).trim(), listener, resultFuture);
                                }
                            }
                        }
                        if (!resultFuture.isDone()) {
                            resultFuture.completeExceptionally(
                                    new IOException("SSE stream ended without complete event"));
                        }
                    }
                });
            }).onFailure(resultFuture::completeExceptionally);

            request.end(Buffer.buffer(json));
            return resultFuture.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UnauthorizedException ua) {
                throw ua;
            }
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Commit failed", e.getCause());
        }
    }

    private static void processSseBuffer(StringBuilder buf, CommitProgressListener listener,
            CompletableFuture<CommitResult> resultFuture) {
        String text = buf.toString();
        int idx;
        while ((idx = text.indexOf("\n\n")) >= 0) {
            String event = text.substring(0, idx);
            text = text.substring(idx + 2);
            buf.setLength(0);
            buf.append(text);
            for (String line : event.split("\n")) {
                if (line.startsWith("data:")) {
                    handleSseData(line.substring(5).trim(), listener, resultFuture);
                }
            }
        }
    }

    private static void handleSseData(String data, CommitProgressListener listener,
            CompletableFuture<CommitResult> resultFuture) {
        String type = parseJsonString(data, "type");
        if ("complete".equals(type)) {
            boolean success = data.contains("\"success\":true");
            String message = parseJsonString(data, "message");
            List<String> missing = parseJsonStringArray(data, "missing");
            List<String> errors = parseJsonStringArray(data, "errors");
            resultFuture.complete(new CommitResult(success, message, missing, errors));
        } else if (listener != null) {
            int current = parseJsonInt(data, "current");
            int total = parseJsonInt(data, "total");
            String name = parseJsonString(data, "name");
            listener.onProgress(type, current, total, name);
        }
    }

    @Override
    public void close() {
        httpClient.close().toCompletionStage().toCompletableFuture().join();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    // --- static utilities ---

    public static Buffer buildFrame(String path, byte[] content) {
        byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
        Buffer frame = Buffer.buffer(2 + pathBytes.length + 4 + content.length);
        frame.appendUnsignedShort(pathBytes.length);
        frame.appendBytes(pathBytes);
        frame.appendInt(content.length);
        frame.appendBytes(content);
        return frame;
    }

    public static byte[] buildFrameBytes(String path, byte[] content) {
        byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(2 + pathBytes.length + 4 + content.length);
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeShort(pathBytes.length);
            dos.write(pathBytes);
            dos.writeInt(content.length);
            dos.write(content);
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    // --- private helpers ---

    private String postJson(String path, String json) throws IOException {
        try {
            HttpClientRequest request = httpClient
                    .request(HttpMethod.POST, port, host, path)
                    .toCompletionStage().toCompletableFuture().join();

            request.putHeader("Content-Type", "application/json");
            if (token != null) {
                request.putHeader("Authorization", "Bearer " + token);
            }

            var responseFuture = request.response()
                    .compose(resp -> {
                        int status = resp.statusCode();
                        return resp.body().map(buf -> {
                            String respBody = buf.toString();
                            if (status == 401) {
                                throw new CompletionException(new UnauthorizedException(status, respBody));
                            }
                            if (status != 200) {
                                throw new CompletionException(
                                        new IOException("HTTP " + status + ": " + respBody));
                            }
                            return respBody;
                        });
                    })
                    .toCompletionStage().toCompletableFuture();

            request.end(Buffer.buffer(json));

            return responseFuture.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UnauthorizedException ua) {
                throw ua;
            }
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Request failed", e.getCause());
        }
    }

    static String buildManifestJson(String releaseId, List<ManifestEntry> entries) {
        StringBuilder json = new StringBuilder("{\"releaseId\":\"").append(releaseId)
                .append("\",\"entries\":[");
        for (int i = 0; i < entries.size(); i++) {
            ManifestEntry e = entries.get(i);
            if (i > 0) json.append(",");
            json.append(String.format(
                    "{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                    e.path(), e.size(), e.sha256()));
        }
        json.append("]}");
        return json.toString();
    }

    private static NegotiateResult parseNegotiateResponse(String body) {
        boolean needAll = body.contains("\"needAll\":true");
        int alreadyHave = parseJsonInt(body, "alreadyHave");

        List<String> needed = new ArrayList<>();
        if (!needAll) {
            int idx = body.indexOf("\"needed\"");
            if (idx >= 0) {
                int arrStart = body.indexOf("[", idx);
                int arrEnd = body.indexOf("]", arrStart);
                if (arrStart >= 0 && arrEnd >= 0) {
                    String arr = body.substring(arrStart + 1, arrEnd);
                    for (String part : arr.split(",")) {
                        String trimmed = part.trim();
                        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                            needed.add(trimmed.substring(1, trimmed.length() - 1));
                        }
                    }
                }
            }
        }

        return new NegotiateResult(needAll, needed, alreadyHave);
    }

    private static UploadResult parseUploadResponse(String body) {
        return new UploadResult(parseJsonInt(body, "received"), parseJsonInt(body, "failed"));
    }

    private static CommitResult parseCommitResponse(String body) {
        boolean success = body.contains("\"success\":true");
        String message = parseJsonString(body, "message");
        List<String> missing = parseJsonStringArray(body, "missing");
        List<String> errors = parseJsonStringArray(body, "errors");
        return new CommitResult(success, message, missing, errors);
    }

    private static List<String> parseJsonStringArray(String body, String key) {
        List<String> result = new ArrayList<>();
        int idx = body.indexOf("\"" + key + "\"");
        if (idx >= 0) {
            int arrStart = body.indexOf("[", idx);
            int arrEnd = body.indexOf("]", arrStart);
            if (arrStart >= 0 && arrEnd >= 0) {
                String arr = body.substring(arrStart + 1, arrEnd);
                for (String part : arr.split(",")) {
                    String trimmed = part.trim();
                    if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                        result.add(trimmed.substring(1, trimmed.length() - 1));
                    }
                }
            }
        }
        return result;
    }

    private static int parseJsonInt(String json, String key) {
        String search = "\"" + key + "\":";
        int idx = json.indexOf(search);
        if (idx < 0) return 0;
        int start = idx + search.length();
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
            end++;
        }
        if (start == end) return 0;
        return Integer.parseInt(json.substring(start, end));
    }

    private static String parseJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        int idx = json.indexOf(search);
        if (idx < 0) return "";
        int start = idx + search.length();
        int end = json.indexOf("\"", start);
        if (end < 0) return "";
        return json.substring(start, end);
    }
}
