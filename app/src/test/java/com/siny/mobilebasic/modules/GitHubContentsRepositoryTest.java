package com.siny.mobilebasic.modules;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Queue;

public final class GitHubContentsRepositoryTest {
    @Test public void pullsMissingStateAsEmptyAndWritesItToGithubContents() throws Exception {
        FakeRequester fake = new FakeRequester();
        fake.add(200, "{\"private\":true,\"permissions\":{\"push\":true}}");
        fake.add(404, "{\"message\":\"Not Found\"}");
        fake.add(201, "{\"content\":{\"sha\":\"file-sha-1\"}}");
        GitHubContentsRepository repository = new GitHubContentsRepository(
                "siny-dev/autosync-ma-test", "ma-test", "main", "test-token",
                GitHubContentsRepository.DEFAULT_API_ROOT, fake);

        GitHubContentsRepository.State state = repository.load();
        assertEquals(0, state.document.getJSONArray("records").length());
        assertEquals(0L, state.document.getLong("cursor"));
        GitHubContentsRepository.State written = repository.save(state);

        assertEquals("file-sha-1", written.sha);
        assertEquals("PUT", fake.calls.get(2).method);
        assertTrue(fake.calls.get(2).url.startsWith("https://api.github.com/repos/siny-dev/autosync-ma-test/contents/space/ma-test/state.json"));
        JSONObject put = new JSONObject(new String(fake.calls.get(2).body, StandardCharsets.UTF_8));
        assertEquals("main", put.getString("branch"));
        JSONObject savedState = new JSONObject(new String(Base64.getDecoder().decode(put.getString("content")), StandardCharsets.UTF_8));
        assertEquals("ma-test", savedState.getString("app_id"));
        assertFalse(fake.calls.get(2).authorization.isEmpty());
    }

    @Test public void refusesPublicRepositoriesBeforeReadingApplicationData() {
        FakeRequester fake = new FakeRequester();
        fake.add(200, "{\"private\":false,\"permissions\":{\"push\":true}}");
        GitHubContentsRepository repository = new GitHubContentsRepository(
                "siny-dev/public-repo", "ma-test", "main", "test-token",
                GitHubContentsRepository.DEFAULT_API_ROOT, fake);
        GitHubContentsRepository.RepoException error = assertThrows(
                GitHubContentsRepository.RepoException.class, repository::load);
        assertEquals(400, error.code);
        assertEquals(1, fake.calls.size());
    }

    @Test public void detectsGithubCompareAndSwapConflicts() throws Exception {
        FakeRequester fake = new FakeRequester();
        fake.add(409, "{\"message\":\"Conflict\"}");
        GitHubContentsRepository repository = new GitHubContentsRepository(
                "siny-dev/private-repo", "ma-test", "main", "test-token",
                GitHubContentsRepository.DEFAULT_API_ROOT, fake);
        JSONObject stateJson = new JSONObject("{\"schema\":1,\"app_id\":\"ma-test\",\"cursor\":0,\"records\":[]}");
        GitHubContentsRepository.State state = new GitHubContentsRepository.State(stateJson, "old-sha");
        GitHubContentsRepository.RepoException error = assertThrows(
                GitHubContentsRepository.RepoException.class, () -> repository.save(state));
        assertEquals(409, error.code);
    }

    private static final class FakeRequester implements GitHubContentsRepository.Requester {
        final Queue<GitHubContentsRepository.Response> responses = new ArrayDeque<>();
        final ArrayList<Call> calls = new ArrayList<>();
        void add(int code, String body) { responses.add(new GitHubContentsRepository.Response(code, body)); }
        @Override public GitHubContentsRepository.Response request(String method, String url, String authorization, byte[] body) throws IOException {
            calls.add(new Call(method, url, authorization, body));
            GitHubContentsRepository.Response response = responses.poll();
            if (response == null) throw new IOException("No fake response queued");
            return response;
        }
    }

    private static final class Call {
        final String method, url, authorization; final byte[] body;
        Call(String method, String url, String authorization, byte[] body) {
            this.method = method; this.url = url; this.authorization = authorization; this.body = body;
        }
    }
}
