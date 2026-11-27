package com.siny.mobilebasic.modules;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import com.siny.mobilebasic.AppIdentity;
import com.siny.mobilebasic.storage.MobileStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** GitHub-backed AutoSync. H255/local server endpoints are not part of this transport. */
public final class AutoSyncModule {
    public static final int API_MAJOR = 1;
    public static final long FOREGROUND_INTERVAL_MS = 10_000L;
    public static final long BACKGROUND_INTERVAL_MS = 15L * 60L * 1000L;
    private static final int MAX_WRITE_RETRIES = 3;
    private final Context context;
    private final MobileStore store;
    private final SecureSettings settings;
    private final Object runLock = new Object();

    public AutoSyncModule(Context context, MobileStore store, SecureSettings settings) {
        this.context = context.getApplicationContext(); this.store = store; this.settings = settings;
    }

    public Result syncOnce() {
        synchronized (runLock) {
            String repository = settings.repository().trim();
            String branch = settings.repositoryBranch().trim();
            String token;
            try { token = settings.githubToken(); }
            catch (RuntimeException failure) { return result("needs-credential", "GitHub 인증을 다시 연결하세요."); }
            if (repository.isEmpty()) return result("needs-configuration", "AutoSync 자료 저장소를 연결하세요.");
            if (token.isEmpty()) return result("needs-credential", "GitHub 저장소 인증을 연결하세요.");

            final GitHubContentsRepository remote;
            final GitHubContentsRepository.State[] state = new GitHubContentsRepository.State[1];
            try {
                remote = new GitHubContentsRepository(repository, AppIdentity.APP_ID, branch, token);
                state[0] = remote.load();
                JSONArray pending = store.claimPending();
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject operation = pending.optJSONObject(i);
                    if (operation == null) {
                        releaseClaimedFrom(pending, i);
                        return result("blocked", "로컬 동기화 대기열 형식을 확인하세요.");
                    }
                    try {
                        PushOutcome outcome = push(remote, state, operation);
                        if (outcome == PushOutcome.CONFLICT) {
                            releaseClaimedFrom(pending, i + 1);
                            return result("conflict", "같은 항목이 바뀌어 양쪽 내용을 보존했습니다. 충돌을 해결하세요.");
                        }
                    } catch (GitHubContentsRepository.RepoException failure) {
                        store.releaseOperation(operation.optString("op_id"));
                        releaseClaimedFrom(pending, i + 1);
                        if (failure.code == 401 || failure.code == 403)
                            return result("needs-credential", failure.getMessage());
                        if (failure.code == 429 || failure.code >= 500 || failure.code == 409)
                            return result("offline", "GitHub에 연결할 수 없습니다. 변경은 이 기기에 보관됩니다.");
                        return result("blocked", failure.getMessage());
                    } catch (IOException failure) {
                        store.releaseOperation(operation.optString("op_id"));
                        releaseClaimedFrom(pending, i + 1);
                        return result("offline", "인터넷을 사용할 수 없어 변경을 이 기기에 보관했습니다.");
                    } catch (JSONException failure) {
                        store.releaseOperation(operation.optString("op_id"));
                        releaseClaimedFrom(pending, i + 1);
                        return result("blocked", "AutoSync 저장 자료 형식을 확인하세요.");
                    }
                }
                state[0] = remote.load();
                store.applyServerState(toServerState(state[0].document));
                if (store.conflictCount() > 0) return result("conflict", "충돌한 작업은 양쪽 내용을 보존했습니다. 충돌을 해결하세요.");
                return result(store.pendingCount() > 0 ? "pending" : "synced",
                        store.pendingCount() > 0 ? "전송 대기 중" : "온라인 저장소와 동기화됨");
            } catch (GitHubContentsRepository.RepoException failure) {
                if (failure.code == 401 || failure.code == 403)
                    return result("needs-credential", failure.getMessage());
                return result("blocked", failure.getMessage());
            } catch (IOException failure) {
                return result("offline", "GitHub에 연결할 수 없습니다. 변경은 이 기기에 보관됩니다.");
            } catch (JSONException | IllegalArgumentException failure) {
                return result("blocked", "AutoSync 저장소 설정 또는 응답을 확인하세요.");
            }
        }
    }

    private PushOutcome push(GitHubContentsRepository remote, GitHubContentsRepository.State[] latest,
                             JSONObject operation) throws IOException, JSONException,
            GitHubContentsRepository.RepoException {
        String recordId = operation.getString("record_id");
        String operationId = operation.getString("op_id");
        long expectedRevision = operation.getLong("expected_revision");
        for (int attempt = 0; attempt < MAX_WRITE_RETRIES; attempt++) {
            JSONArray records = latest[0].document.getJSONArray("records");
            int index = findRecord(records, recordId);
            JSONObject current = index < 0 ? null : records.getJSONObject(index);
            if (current != null && operationId.equals(current.optString("last_operation_id"))) {
                store.markSynced(operation, current);
                return PushOutcome.SYNCED;
            }
            long currentRevision = current == null ? 0L : current.optLong("revision", 0L);
            if (currentRevision != expectedRevision) {
                JSONObject conflict = new JSONObject();
                if (current != null) conflict.put("current", current);
                store.markConflict(operation, conflict);
                return PushOutcome.CONFLICT;
            }

            JSONObject nextRecord = new JSONObject();
            nextRecord.put("record_id", recordId);
            nextRecord.put("revision", currentRevision + 1L);
            nextRecord.put("payload", operation.getJSONObject("payload"));
            nextRecord.put("deleted", operation.getBoolean("deleted"));
            nextRecord.put("updated_utc", utcNow());
            nextRecord.put("last_operation_id", operationId);
            JSONArray nextRecords = replaceRecord(records, index, nextRecord);
            JSONObject nextDocument = new JSONObject(latest[0].document.toString());
            nextDocument.put("cursor", latest[0].document.optLong("cursor", 0L) + 1L);
            nextDocument.put("records", nextRecords);
            GitHubContentsRepository.State candidate = new GitHubContentsRepository.State(nextDocument, latest[0].sha);
            try {
                latest[0] = remote.save(candidate);
                store.markSynced(operation, nextRecord);
                return PushOutcome.SYNCED;
            } catch (GitHubContentsRepository.RepoException race) {
                if (race.code != 409 && race.code != 422) throw race;
                latest[0] = remote.load();
            }
        }
        throw new GitHubContentsRepository.RepoException("동시 변경이 계속되어 저장을 보류했습니다.", 409);
    }

    private static JSONObject toServerState(JSONObject document) throws JSONException {
        JSONObject state = new JSONObject();
        state.put("app_id", document.getString("app_id"));
        state.put("cursor", document.getLong("cursor"));
        state.put("records", document.getJSONArray("records"));
        return state;
    }

    private static int findRecord(JSONArray records, String recordId) {
        for (int i = 0; i < records.length(); i++) {
            JSONObject item = records.optJSONObject(i);
            if (item != null && recordId.equals(item.optString("record_id"))) return i;
        }
        return -1;
    }

    private static JSONArray replaceRecord(JSONArray records, int index, JSONObject replacement) {
        JSONArray result = new JSONArray();
        for (int i = 0; i < records.length(); i++) {
            if (i == index) result.put(replacement);
            else result.put(records.opt(i));
        }
        if (index < 0) result.put(replacement);
        return result;
    }

    private static String utcNow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    private void releaseClaimedFrom(JSONArray operations, int first) {
        for (int i = first; i < operations.length(); i++) {
            JSONObject operation = operations.optJSONObject(i);
            if (operation != null) store.releaseOperation(operation.optString("op_id"));
        }
    }

    private Result result(String status, String detail) {
        return new Result(status, detail, store.pendingCount(), store.conflictCount());
    }

    private enum PushOutcome { SYNCED, CONFLICT }

    public static final class Result {
        public final String status, detail;
        public final int pending, conflicts;
        Result(String status, String detail, int pending, int conflicts) {
            this.status = status; this.detail = detail; this.pending = pending; this.conflicts = conflicts;
        }
    }
}
