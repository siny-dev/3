package com.siny.mobilebasic.modules;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.siny.mobilebasic.AppIdentity;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.siny.mobilebasic.MainActivity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Exercises the generic base-tool updater contract against a disposable local feed. */
@RunWith(AndroidJUnit4.class)
public final class AutoUpdateBaseFeedTest {
    private Context context;
    private SecureSettings settings;
    private String previousServer;
    private String previousToken;
    private String previousUpdateUrl;
    private AutoUpdateModule updater;
    private boolean ownsTestPendingUpdate;

    @Before public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        settings = new SecureSettings(context, AppIdentity.APP_ID);
        previousServer = settings.serverUrl();
        previousToken = settings.autosyncToken();
        previousUpdateUrl = settings.updateManifestUrl();
        updater = new AutoUpdateModule(context, settings);
    }

    @After public void restoreSettingsAndRemoveTestDownload() {
        if (ownsTestPendingUpdate) updater.clearPendingUpdateAfterSuccess();
        settings.save(previousServer, previousToken, previousUpdateUrl);
    }

    @Test public void templateUpdaterHandlesRollbackEmergencyAndAutomaticInstallBoundary() throws Exception {
        assumeTrue("Refusing to replace an existing pending update.", settings.pendingUpdatePath().isEmpty());
        Bundle args = InstrumentationRegistry.getArguments();
        String baseUrl = args.getString("localUpdateManifestUrl", "");
        long versionCode = Long.parseLong(args.getString("localUpdateVersionCode", "7"));
        assertTrue("The local test feed URL was not supplied.", baseUrl.startsWith("http://127.0.0.1:"));

        settings.save(previousServer, previousToken, baseUrl.replace("/manifest", "/rollback-manifest"));
        AutoUpdateModule.RollbackCatalog rollback = updater.getRollbackCatalog();
        assertEquals("The rollback picker must retain the full version history.", 580, rollback.versions.size());
        boolean foundStable = false;
        for (AutoUpdateModule.RollbackVersion version : rollback.versions) {
            if (version.stable && version.sourceVersionCode == 4) foundStable = true;
        }
        assertTrue("The marked stable source was not identified in the app rollback list.", foundStable);
        AutoUpdateModule.RollbackVersion stableRollback = null;
        for (AutoUpdateModule.RollbackVersion version : rollback.versions) {
            if (version.stable && version.sourceVersionCode == 4) stableRollback = version;
        }
        assertTrue("A verified stable rollback entry must be selectable.", stableRollback != null);
        AutoUpdateModule.Result rollbackResult = updater.checkAndDownloadRollback(stableRollback);
        ownsTestPendingUpdate = !settings.pendingUpdatePath().isEmpty();
        assertEquals("A selected rollback APK must be downloaded and verified: " + rollbackResult.message,
                "update-ready", rollbackResult.status);
        assertEquals(stableRollback.installVersionCode, settings.pendingUpdateVersionCode());
        assertEquals("1.0.0", settings.pendingUpdateVersionName());
        assertTrue("Rollback must remain optional, not mandatory.", !settings.pendingUpdateMandatory());
        updater.clearPendingUpdateAfterSuccess();
        ownsTestPendingUpdate = false;

        settings.save(previousServer, previousToken, baseUrl.replace("/manifest", "/emergency-manifest"));
        AutoUpdateModule.Result emergency = updater.checkAndDownload();
        ownsTestPendingUpdate = !settings.pendingUpdatePath().isEmpty();
        assertEquals("Emergency patch was not staged: " + emergency.message, "update-ready", emergency.status);
        assertTrue("Emergency patch must be mandatory.", emergency.mandatory);
        assertTrue("Emergency state must persist for the app-wide blocker.", settings.pendingUpdateMandatory());
        assertEquals(versionCode, settings.pendingUpdateVersionCode());
        assertEquals("Local emergency patch test", settings.pendingUpdateMessage());
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> assertTrue(
                    "Emergency release guidance was not shown in the app.",
                    containsText(activity.getWindow().getDecorView(), "Local emergency patch test")));
            scenario.onActivity(activity -> assertTrue(
                    "The requested emergency-patch label changed.",
                    containsText(activity.getWindow().getDecorView(), "긴급패치가 필요합니다")));
            scenario.onActivity(activity -> assertTrue(
                    "The requested rollback label changed.",
                    containsText(activity.getWindow().getDecorView(), "버전 롤백")));
        }
        updater.clearPendingUpdateAfterSuccess();
        ownsTestPendingUpdate = false;

        settings.save(previousServer, previousToken, baseUrl.replace("/manifest", "/bad-manifest"));
        AutoUpdateModule.Result invalid = updater.checkAndDownload();
        assertEquals("Bad-SHA update must be rejected.", "error", invalid.status);
        assertTrue("Invalid package must not be staged.", settings.pendingUpdatePath().isEmpty());

        settings.save(previousServer, previousToken, baseUrl);
        AutoUpdateModule.Result normal = updater.checkAndDownload();
        ownsTestPendingUpdate = !settings.pendingUpdatePath().isEmpty();
        assertEquals("New version was not staged: " + normal.message, "update-ready", normal.status);
        assertEquals(versionCode, settings.pendingUpdateVersionCode());
        AutoUpdateModule.Result install = updater.installPending(null);
        android.util.Log.i("BaseAutoUpdateTest", "PackageInstaller state: " + install.status);
        assertTrue("The verified update must reach Android's installer boundary.",
                "install-started".equals(install.status) || "needs-permission".equals(install.status));
        assertTrue("Installer result must not lose the verified package.", !settings.pendingUpdatePath().isEmpty());
    }

    @Test public void launchingTheBaseAppAutomaticallyChecksAndStagesAnUpdate() throws Exception {
        assumeTrue("Refusing to replace an existing pending update.", settings.pendingUpdatePath().isEmpty());
        Bundle args = InstrumentationRegistry.getArguments();
        String baseUrl = args.getString("localUpdateManifestUrl", "");
        assertTrue("The local test feed URL was not supplied.", baseUrl.startsWith("http://127.0.0.1:"));
        settings.save(previousServer, previousToken, baseUrl);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            long deadline = System.currentTimeMillis() + 30_000L;
            while (settings.pendingUpdatePath().isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(100L);
            }
            ownsTestPendingUpdate = !settings.pendingUpdatePath().isEmpty();
            assertTrue("Launching the base app did not automatically download its newer feed version.",
                    ownsTestPendingUpdate);
            assertEquals("Automatic launch update used the wrong versionCode.",
                    Long.parseLong(args.getString("localUpdateVersionCode", "7")),
                    settings.pendingUpdateVersionCode());
            assertTrue("The verified automatic update did not request Android's installer permission flow.",
                    settings.pendingUpdateAwaitingPermission());
            android.util.Log.i("BaseAutoUpdateTest", "Automatic launch update reached Android permission gate");
        }
    }

    private static boolean containsText(View view, String expected) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(expected)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (containsText(group.getChildAt(i), expected)) return true;
            }
        }
        return false;
    }
}
