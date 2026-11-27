package com.siny.mobilebasic.modules;

import android.content.Context;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.siny.mobilebasic.AppIdentity;
import com.siny.mobilebasic.storage.MobileStore;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import com.siny.mobilebasic.modules.SyncJobService;
import com.siny.mobilebasic.modules.UpdateJobService;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Exercises the Android AutoSync client against an isolated loopback server and an independent peer writer. */
@RunWith(AndroidJUnit4.class)
public final class AutoSyncLocalHostTest {
    private Context context;
    private SecureSettings settings;
    private MobileStore store;
    private AutoSyncModule autosync;
    private String endpoint;
    private String token;
    private String recordId;

    @Before public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        settings = new SecureSettings(context, AppIdentity.APP_ID);
        store = new MobileStore(context);
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        endpoint = args.getString("localAutoSyncServerUrl", "").trim();
        token = args.getString("localAutoSyncToken", "");
        assertTrue("The isolated AutoSync server was not supplied.",
                endpoint.startsWith("http://127.0.0.1:") || endpoint.startsWith("http://10.0.2.2:"));
        assertTrue("The isolated AutoSync test token is too short.", token.length() >= 32);
        settings.save(endpoint, token, "");
        autosync = new AutoSyncModule(context, store, settings);
        recordId = "android-sync-" + AppIdentity.APP_ID.replace('-', '_');
    }

    @After public void cleanSyntheticAppData() {
        JobScheduler jobs = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (jobs != null) jobs.cancelAll();
        if (store != null) store.close();
        if (settings != null) settings.save("", "", "");
        if (context != null) context.deleteDatabase("autosync-" + AppIdentity.APP_ID + ".db");
    }

    @Test public void appStoreSyncsWithPeerConflictsAndRecoversOfflineQueue() throws Exception {
        assertLocalHostReachable();
        assertBackgroundJobsUseAndroidIntervals();
        assertSynced(autosync.syncOnce(), "initial pull");

        store.saveRecord(recordId, payload("Android first write", "android"));
        assertSynced(autosync.syncOnce(), "Android push");
        JSONObject remote = findRecord(readState(), recordId);
        assertEquals("Android first write", remote.getJSONObject("payload").getString("text"));
        assertEquals(1L, remote.getLong("revision"));

        peerWrite(recordId, 1L, payload("peer first edit", "peer"), "peer-edit-operation-1");
        store.saveRecord(recordId, payload("local wins", "android"));
        AutoSyncModule.Result conflict = autosync.syncOnce();
        assertEquals("conflict", conflict.status);
        assertEquals(1, store.conflictCount());
        assertEquals("local wins", store.getRecord(recordId).payload.getString("text"));
        store.resolveConflict(recordId, true);
        assertSynced(autosync.syncOnce(), "keep-local conflict recovery");
        remote = findRecord(readState(), recordId);
        assertEquals("local wins", remote.getJSONObject("payload").getString("text"));
        assertEquals(0, store.conflictCount());

        long revision = remote.getLong("revision");
        peerWrite(recordId, revision, payload("peer wins", "peer"), "peer-edit-operation-2");
        store.saveRecord(recordId, payload("local loses", "android"));
        conflict = autosync.syncOnce();
        assertEquals("conflict", conflict.status);
        assertEquals(1, store.conflictCount());
        store.resolveConflict(recordId, false);
        assertSynced(autosync.syncOnce(), "keep-server conflict recovery");
        remote = findRecord(readState(), recordId);
        assertEquals("peer wins", remote.getJSONObject("payload").getString("text"));

        store.deleteRecord(recordId);
        assertSynced(autosync.syncOnce(), "tombstone propagation");
        remote = findRecord(readState(), recordId);
        assertTrue("A synced delete must arrive as a tombstone.", remote.getBoolean("deleted"));

        String offlineId = recordId + "-offline";
        store.saveRecord(offlineId, payload("keep while offline", "android"));
        settings.save("http://127.0.0.1:1", token, "");
        AutoSyncModule.Result offline = autosync.syncOnce();
        assertEquals("offline", offline.status);
        assertEquals("Offline changes must stay queued.", 1, store.pendingCount());

        settings.save(endpoint, "invalid-local-test-token-0000000000000000", "");
        AutoSyncModule.Result unauthorized = autosync.syncOnce();
        assertEquals("needs-credential", unauthorized.status);
        assertEquals("Authentication failure must not discard the queue.", 1, store.pendingCount());

        settings.save(endpoint, token, "");
        assertSynced(autosync.syncOnce(), "offline queue replay");
        remote = findRecord(readState(), offlineId);
        assertEquals("keep while offline", remote.getJSONObject("payload").getString("text"));
    }

    private void assertBackgroundJobsUseAndroidIntervals() {
        MobileJobs.schedule(context);
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        assertNotNull("Android JobScheduler must be available.", scheduler);
        JobInfo syncJob = null;
        JobInfo updateJob = null;
        for (JobInfo job : scheduler.getAllPendingJobs()) {
            String service = job.getService().getClassName();
            if (SyncJobService.class.getName().equals(service)) syncJob = job;
            if (UpdateJobService.class.getName().equals(service)) updateJob = job;
        }
        assertNotNull("Configured AutoSync must schedule its background job.", syncJob);
        assertNotNull("AutoUpdate must schedule its background job.", updateJob);
        assertEquals(AutoSyncModule.BACKGROUND_INTERVAL_MS, syncJob.getIntervalMillis());
        assertEquals(AutoUpdateModule.BACKGROUND_INTERVAL_MS, updateJob.getIntervalMillis());
        assertEquals(JobInfo.NETWORK_TYPE_ANY, syncJob.getNetworkType());
        assertEquals(JobInfo.NETWORK_TYPE_ANY, updateJob.getNetworkType());
        assertTrue(syncJob.isPersisted());
        assertTrue(updateJob.isPersisted());
        assertEquals("AutoSync should check at the requested foreground cadence.", 10_000L,
                AutoSyncModule.FOREGROUND_INTERVAL_MS);
        assertEquals("AutoUpdate should check every ten foreground minutes.", 10L * 60L * 1000L,
                AutoUpdateModule.FOREGROUND_INTERVAL_MS);
    }

    private void assertLocalHostReachable() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                endpoint + "/v1/apps/" + AppIdentity.APP_ID + "/state").toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            assertEquals("The emulator must reach its isolated host using the configured debug network policy.",
                    200, connection.getResponseCode());
        } finally {
            connection.disconnect();
        }
    }

    private void assertSynced(AutoSyncModule.Result result, String step) {
        assertEquals(step + " should finish synced: " + result.detail, "synced", result.status);
        assertEquals(step + " should leave no pending operations", 0, result.pending);
        assertEquals(step + " should leave no conflicts", 0, result.conflicts);
    }

    private JSONObject payload(String text, String source) throws Exception {
        return new JSONObject().put("kind", "synthetic-autosync-test")
                .put("text", text).put("source", source).put("test_run", "local-avd");
    }

    private JSONObject findRecord(JSONObject state, String id) throws Exception {
        assertEquals(AppIdentity.APP_ID, state.getString("app_id"));
        JSONArray records = state.getJSONArray("records");
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            if (id.equals(record.optString("record_id"))) return record;
        }
        throw new AssertionError("The synthetic record was not present on the isolated AutoSync server: " + id);
    }

    private JSONObject readState() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(endpoint + "/v1/apps/" + AppIdentity.APP_ID + "/state")
                .toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            int status = connection.getResponseCode();
            assertEquals("The isolated server must accept the test credential.", 200, status);
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(readAll(input));
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Writes via the HTTP protocol as a second peer, independent of MobileStore and AutoSyncModule. */
    private JSONObject peerWrite(String id, long expectedRevision, JSONObject value, String operationId) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                endpoint + "/v1/apps/" + AppIdentity.APP_ID + "/records/" + id).toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("If-Match", Long.toString(expectedRevision));
        connection.setRequestProperty("Idempotency-Key", operationId);
        connection.setDoOutput(true);
        byte[] body = new JSONObject().put("payload", value).put("deleted", false)
                .toString().getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(body.length);
        try (OutputStream output = connection.getOutputStream()) { output.write(body); }
        try {
            int status = connection.getResponseCode();
            InputStream response = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            JSONObject parsed;
            try (InputStream input = response) { parsed = new JSONObject(readAll(input)); }
            assertEquals("The independent peer write should be accepted.", 200, status);
            return parsed;
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream input) throws Exception {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }
}
