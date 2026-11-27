package com.siny.mobilebasic.modules;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.Base64;

/** GitHub Contents API transport for the per-app online AutoSync state file. */
public final class GitHubContentsRepository {
    public static final String DEFAULT_API_ROOT = "https://api.github.com";
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_STATE_BYTES = 8 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private final String owner;
    private final String repository;
    private final String appId;
    private final String branch;
    private final String token;
    private final String apiRoot;
    private final Requester requester;

    public static boolean isValidRepository(String value) {
        if (value == null) return false;
        String[] parts = value.trim().split("/", -1);
        return parts.length == 2 && parts[0].matches("[A-Za-z0-9-]{1,39}")
                && parts[1].matches("[A-Za-z0-9._-]{1,100}");
    }

    public GitHubContentsRepository(String ownerAndRepository, String appId, String branch, String token) {
        this(ownerAndRepository, appId, branch, token, DEFAULT_API_ROOT, GitHubContentsRepository::httpRequest);
    }

    GitHubContentsRepository(String ownerAndRepository, String appId, String branch, String token,
                             String apiRoot, Requester requester) {
        String[] parts = ownerAndRepository == null ? new String[0] : ownerAndRepository.trim().split("/", -1);
        if (!isValidRepository(ownerAndRepository)) {
            throw new IllegalArgumentException("GitHub repository must be owner/name.");
        }
        if (appId == null || !appId.matches("[a-z0-9](?:[a-z0-9.-]{0,62}[a-z0-9])?"))
            throw new IllegalArgumentException("AutoSync app_id is invalid.");
        if (branch == null || !branch.matches("[A-Za-z0-9._/-]{1,100}") || branch.contains(".."))
            throw new IllegalArgumentException("AutoSync branch is invalid.");
        if (token == null || token.trim().isEmpty()) throw new IllegalArgumentException("GitHub authorization is required.");
        URI root = URI.create(apiRoot);
        if (!"https".equalsIgnoreCase(root.getScheme()) || root.getHost() == null
                || root.getUserInfo() != null || root.getQuery() != null || root.getFragment() != null) {
            throw new IllegalArgumentException("GitHub API must use trusted HTTPS.");
        }
        this.owner = parts[0]; this.repository = parts[1]; this.appId = appId;
        this.branch = branch; this.token = token.trim();
        this.apiRoot = apiRoot.endsWith("/") ? apiRoot.substring(0, apiRoot.length() - 1) : apiRoot;
        this.requester = requester;
    }

    public State load() throws IOException, JSONException, RepoException {
        Response metadata = send("GET", "/repos/" + owner + "/" + repository, null);
        if (metadata.code == 401 || metadata.code == 403 || metadata.code == 404)
            throw new RepoException("GitHub 저장소 접근 권한을 확인하세요.", metadata.code);
        if (metadata.code != 200) throw new RepoException("GitHub 저장소 확인에 실패했습니다.", metadata.code);
        JSONObject repo = new JSONObject(new String(metadata.body, StandardCharsets.UTF_8));
        if (!repo.optBoolean("private", false))
            throw new RepoException("개인 동기화 자료 보호를 위해 AutoSync 자료 저장소는 비공개여야 합니다.", 400);
        JSONObject permissions = repo.optJSONObject("permissions");
        if (permissions != null && !permissions.optBoolean("push", false))
            throw new RepoException("GitHub 저장소 쓰기 권한이 없습니다.", 403);

        Response response = send("GET", contentsPath() + "?ref=" + encodeQuery(branch), null);
        if (response.code == 404) return emptyState();
        if (response.code == 401 || response.code == 403) throw new RepoException("GitHub 저장소 접근 권한을 확인하세요.", response.code);
        if (response.code != 200) throw new RepoException("AutoSync 자료를 읽지 못했습니다.", response.code);
        JSONObject file = new JSONObject(new String(response.body, StandardCharsets.UTF_8));
        if (!"file".equals(file.optString("type")) || !"base64".equals(file.optString("encoding")))
            throw new RepoException("GitHub AutoSync 파일 응답이 올바르지 않습니다.", response.code);
        String sha = file.optString("sha", "");
        String encoded = file.optString("content", "").replace("\n", "").replace("\r", "");
        if (sha.isEmpty() || encoded.isEmpty()) throw new RepoException("GitHub AutoSync 파일이 비어 있습니다.", response.code);
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(encoded); }
        catch (IllegalArgumentException invalid) { throw new RepoException("AutoSync 저장 파일의 Base64가 손상되었습니다.", response.code); }
        if (bytes.length > MAX_STATE_BYTES) throw new RepoException("AutoSync 자료가 지원 크기를 초과했습니다.", response.code);
        JSONObject state = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        validateState(state);
        return new State(state, sha);
    }

    public State save(State state) throws IOException, JSONException, RepoException {
        validateState(state.document);
        byte[] bytes = (state.document.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STATE_BYTES) throw new RepoException("AutoSync 자료가 지원 크기를 초과했습니다.", 413);
        JSONObject body = new JSONObject();
        body.put("message", "AutoSync state update for " + appId);
        body.put("content", Base64.getEncoder().encodeToString(bytes));
        body.put("branch", branch);
        if (!state.sha.isEmpty()) body.put("sha", state.sha);
        Response response = send("PUT", contentsPath(), body);
        if (response.code == 409 || response.code == 422) throw new RepoException("AutoSync 동시 변경 감지", response.code);
        if (response.code == 401 || response.code == 403) throw new RepoException("GitHub 저장소 쓰기 권한을 확인하세요.", response.code);
        if (response.code != 200 && response.code != 201) throw new RepoException("AutoSync 자료를 저장하지 못했습니다.", response.code);
        JSONObject result = new JSONObject(new String(response.body, StandardCharsets.UTF_8));
        JSONObject content = result.optJSONObject("content");
        String sha = content == null ? "" : content.optString("sha", "");
        if (sha.isEmpty()) throw new RepoException("GitHub 저장 확인 응답에 파일 SHA가 없습니다.", response.code);
        return new State(new JSONObject(state.document.toString()), sha);
    }

    private State emptyState() throws JSONException {
        JSONObject document = new JSONObject();
        document.put("schema", 1); document.put("app_id", appId); document.put("cursor", 0L);
        document.put("records", new JSONArray());
        return new State(document, "");
    }

    private void validateState(JSONObject document) throws RepoException, JSONException {
        if (document == null || document.optInt("schema", 0) != 1 || !appId.equals(document.optString("app_id")))
            throw new RepoException("AutoSync 저장 자료의 앱 식별 정보가 맞지 않습니다.", 422);
        if (document.optLong("cursor", -1) < 0) throw new RepoException("AutoSync 저장 자료의 커서가 올바르지 않습니다.", 422);
        JSONArray records = document.optJSONArray("records");
        if (records == null || records.length() > 20_000) throw new RepoException("AutoSync 저장 자료의 목록이 올바르지 않습니다.", 422);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < records.length(); i++) {
            JSONObject row = records.optJSONObject(i);
            if (row == null) throw new RepoException("AutoSync 저장 자료에 잘못된 항목이 있습니다.", 422);
            String id = row.optString("record_id", "");
            if (!id.matches("[A-Za-z0-9._:-]{1,128}") || !ids.add(id)
                    || row.optLong("revision", -1) < 1 || row.optJSONObject("payload") == null
                    || !row.has("deleted")) {
                throw new RepoException("AutoSync 저장 자료에 잘못된 항목이 있습니다.", 422);
            }
        }
    }

    private String contentsPath() {
        return "/repos/" + owner + "/" + repository + "/contents/space/" + appId + "/state.json";
    }

    private Response send(String method, String path, JSONObject body) throws IOException, RepoException {
        Response response = requester.request(method, apiRoot + path,
                "Bearer " + token, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8));
        if (response.body.length > MAX_RESPONSE_BYTES) throw new RepoException("GitHub API 응답이 너무 큽니다.", response.code);
        return response;
    }

    private static Response httpRequest(String method, String url, String authorization, byte[] body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestMethod(method); connection.setConnectTimeout(CONNECT_TIMEOUT_MS); connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", authorization);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        connection.setRequestProperty("User-Agent", "Siny-AutoSync-Android");
        if (body != null) {
            connection.setDoOutput(true); connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) { output.write(body); }
        }
        try {
            int code = connection.getResponseCode();
            InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new Response(code, readLimited(input));
        } finally { connection.disconnect(); }
    }

    private static byte[] readLimited(InputStream input) throws IOException {
        if (input == null) return new byte[0];
        try (InputStream in = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) != -1) {
                if (output.size() + count > MAX_RESPONSE_BYTES) throw new IOException("GitHub response exceeds limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static String encodeQuery(String value) {
        return value.replace("%", "%25").replace(" ", "%20").replace("/", "%2F");
    }

    public static final class State {
        public final JSONObject document;
        public final String sha;
        State(JSONObject document, String sha) { this.document = document; this.sha = sha == null ? "" : sha; }
    }

    public interface Requester {
        Response request(String method, String url, String authorization, byte[] body) throws IOException;
    }

    public static final class Response {
        public final int code; public final byte[] body;
        Response(int code, byte[] body) { this.code = code; this.body = body == null ? new byte[0] : body; }
        Response(int code, String body) { this(code, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8)); }
    }

    public static final class RepoException extends Exception {
        public final int code;
        RepoException(String message, int code) { super(message); this.code = code; }
    }
}
