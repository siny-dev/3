package com.siny.mobilebasic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.siny.mobilebasic.modules.AutoSyncModule;
import com.siny.mobilebasic.modules.AutoUpdateModule;
import com.siny.mobilebasic.modules.MobileJobs;
import com.siny.mobilebasic.modules.SecureSettings;
import com.siny.mobilebasic.storage.MobileStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A feature-free app shell with the shared update and sync modules wired in. */
public final class MainActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "mobile-basic-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean syncRunning = new AtomicBoolean(false);
    private final AtomicBoolean updateRunning = new AtomicBoolean(false);
    private MobileStore store;
    private SecureSettings settings;
    private AutoSyncModule autosync;
    private AutoUpdateModule autoupdate;
    private LinearLayout root;
    private FrameLayout screen;
    private FrameLayout mandatoryUpdateOverlay;
    private TextView syncStatus;
    private TextView updateStatus;
    private TextView appVersionStatus;
    private String moduleFailure = "";

    private final Runnable syncTick = new Runnable() {
        @Override public void run() {
            runSync();
            handler.postDelayed(this, AutoSyncModule.FOREGROUND_INTERVAL_MS);
        }
    };
    private final Runnable updateTick = new Runnable() {
        @Override public void run() {
            runUpdateCheck();
            handler.postDelayed(this, AutoUpdateModule.FOREGROUND_INTERVAL_MS);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new SecureSettings(this, AppIdentity.APP_ID);
        store = new MobileStore(this);
        autosync = new AutoSyncModule(this, store, settings);
        autoupdate = new AutoUpdateModule(this, settings);
        moduleFailure = verifyModuleContract();
        MobileJobs.schedule(this);
        buildUi();
        if (!moduleFailure.isEmpty()) {
            showSync("기본 모듈 확인 필요: " + moduleFailure);
            showUpdate("자동 업데이트를 시작하지 않았습니다.");
        } else {
            showLocalSyncState();
            showUpdate("앱 버전 " + installedVersionText() + " · 업데이트 확인 대기 중");
        }
    }

    @Override protected void onResume() {
        super.onResume();
        syncMandatoryUpdateGate();
        if (moduleFailure.isEmpty()) {
            handler.removeCallbacks(syncTick);
            handler.post(syncTick);
            handler.removeCallbacks(updateTick);
            handler.post(updateTick);
        }
    }

    @Override protected void onPause() {
        handler.removeCallbacks(syncTick);
        handler.removeCallbacks(updateTick);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        worker.shutdown();
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(24));
        root.setBackgroundColor(0xfff7f8fa);

        TextView title = new TextView(this);
        title.setText(AppIdentity.APP_NAME);
        title.setTextSize(26);
        title.setTextColor(0xff17202a);
        title.setTypeface(null, 1);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("AutoUpdate · AutoSync 기본 셸");
        subtitle.setTextSize(15);
        subtitle.setTextColor(0xff586575);
        LinearLayout.LayoutParams subtitleParams = new LinearLayout.LayoutParams(-1, -2);
        subtitleParams.topMargin = dp(4);
        root.addView(subtitle, subtitleParams);

        appVersionStatus = new TextView(this);
        appVersionStatus.setText(installedVersionText());
        appVersionStatus.setTextSize(14);
        appVersionStatus.setTextColor(0xff364152);
        LinearLayout.LayoutParams versionParams = new LinearLayout.LayoutParams(-1, -2);
        versionParams.topMargin = dp(20);
        root.addView(appVersionStatus, versionParams);

        syncStatus = statusText();
        updateStatus = statusText();
        addStatusBlock("AutoSync", syncStatus);
        addStatusBlock("AutoUpdate", updateStatus);

        Button checkButton = actionButton("최신 버전 확인");
        checkButton.setOnClickListener(v -> runUpdateCheck(true));
        root.addView(checkButton, actionParams());

        Button rollbackButton = actionButton("버전 롤백");
        rollbackButton.setOnClickListener(v -> showRollbackVersions());
        root.addView(rollbackButton, actionParams());

        Button syncButton = actionButton("동기화 확인");
        syncButton.setOnClickListener(v -> runSync());
        root.addView(syncButton, actionParams());

        Button settingsButton = actionButton("모듈 설정");
        settingsButton.setOnClickListener(v -> showSettings());
        LinearLayout.LayoutParams settingsParams = actionParams();
        settingsParams.topMargin = dp(20);
        root.addView(settingsButton, settingsParams);

        TextView identity = new TextView(this);
        identity.setText("앱 ID: " + AppIdentity.APP_ID);
        identity.setTextSize(12);
        identity.setTextColor(0xff687586);
        LinearLayout.LayoutParams identityParams = new LinearLayout.LayoutParams(-1, -2);
        identityParams.topMargin = dp(18);
        root.addView(identity, identityParams);

        scroll.addView(root);
        screen = new FrameLayout(this);
        screen.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        setContentView(screen);
        syncMandatoryUpdateGate();
    }

    private TextView statusText() {
        TextView view = new TextView(this);
        view.setTextSize(14);
        view.setTextColor(0xff364152);
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
        view.setBackgroundColor(0xffffffff);
        return view;
    }

    private void addStatusBlock(String title, TextView content) {
        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextSize(17);
        heading.setTextColor(0xff17202a);
        heading.setTypeface(null, 1);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(-1, -2);
        headingParams.topMargin = dp(24);
        root.addView(heading, headingParams);
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(-1, -2);
        contentParams.topMargin = dp(8);
        root.addView(content, contentParams);
    }

    private Button actionButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(52));
        return button;
    }

    private LinearLayout.LayoutParams actionParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(10);
        return params;
    }

    private void showLocalSyncState() {
        if (settings.repository().trim().isEmpty()) {
            showSync("이 기기에 앱 자료를 저장합니다. 다른 기기 동기화는 서버 설정 후 사용할 수 있습니다.");
        } else {
            showSync("AutoSync 서버 연결을 확인하고 있습니다.");
        }
    }

    private void runSync() {
        if (!moduleFailure.isEmpty()) return;
        if (settings.repository().trim().isEmpty()) {
            showLocalSyncState();
            return;
        }
        if (!syncRunning.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                AutoSyncModule.Result result = null;
                String failure = null;
                try {
                    result = autosync.syncOnce();
                } catch (RuntimeException e) {
                    failure = "AutoSync 오류 · 설정과 저장 상태를 확인하세요.";
                } finally {
                    syncRunning.set(false);
                }
                AutoSyncModule.Result completed = result;
                String error = failure;
                handler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (error != null) showSync(error);
                    else if (completed != null) {
                        if ("needs-configuration".equals(completed.status)) showLocalSyncState();
                        else showSync("AutoSync " + completed.detail + " · 대기 " + completed.pending
                                + " · 충돌 " + completed.conflicts);
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            syncRunning.set(false);
        }
    }

    private void runUpdateCheck() { runUpdateCheck(false); }

    private void runUpdateCheck(boolean userRequested) {
        if (!moduleFailure.isEmpty()) return;
        if (!settings.pendingUpdatePath().isEmpty()) {
            syncMandatoryUpdateGate();
            if (userRequested && settings.pendingUpdateInstallAttempted()) {
                settings.resetPendingUpdateInstallAttempted();
                settings.clearPendingUpdateAwaitingPermission();
            }
            if (settings.pendingUpdateAwaitingPermission()) {
                if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                    // Android may return to the app without granting this permission.
                    // Do not reopen Settings on every 10-minute poll; the visible
                    // mandatory-update action remains available for an explicit retry.
                    if (userRequested) applyUpdate();
                    else showUpdate("Android의 업데이트 설치 허용이 필요합니다.");
                    return;
                }
                settings.clearPendingUpdateAwaitingPermission();
                settings.resetPendingUpdateInstallAttempted();
            }
            if (!settings.pendingUpdateInstallAttempted()) applyUpdate();
            else showUpdate("업데이트 설치 요청 중 · " + settings.pendingUpdateVersionName());
            return;
        }
        if (!updateRunning.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                AutoUpdateModule.Result result = null;
                String failure = null;
                try {
                    result = autoupdate.checkAndDownload();
                } catch (RuntimeException e) {
                    failure = "AutoUpdate 확인 실패 · 인터넷 연결을 확인하고 다시 시도하세요.";
                } finally {
                    updateRunning.set(false);
                }
                AutoUpdateModule.Result completed = result;
                String error = failure;
                handler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (error != null) showUpdate(error);
                    else if (completed != null) {
                        String candidate = completed.versionCode > 0
                                ? " · 새 버전 " + (completed.versionName.isEmpty() ? "확인됨" : completed.versionName)
                                  + " (" + completed.versionCode + ")" : "";
                        showUpdate("현재 " + installedVersionText() + candidate + " · " + completed.message);
                        if ("update-ready".equals(completed.status)) {
                            syncMandatoryUpdateGate();
                            applyUpdate();
                        }
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            updateRunning.set(false);
        }
    }

    private void applyUpdate() {
        AutoUpdateModule.Result result = autoupdate.installPending(this);
        showUpdate("AutoUpdate · " + result.message);
        syncMandatoryUpdateGate();
        if ("needs-permission".equals(result.status)) {
            Toast.makeText(this, "설치 권한을 허용한 뒤 다시 업데이트를 확인하세요.", Toast.LENGTH_LONG).show();
        }
    }

    private void syncMandatoryUpdateGate() {
        if (screen == null || settings == null) return;
        boolean required = settings.pendingUpdateMandatory() && !settings.pendingUpdatePath().isEmpty();
        if (!required) {
            if (mandatoryUpdateOverlay != null) {
                screen.removeView(mandatoryUpdateOverlay);
                mandatoryUpdateOverlay = null;
            }
            return;
        }
        if (mandatoryUpdateOverlay != null) return;
        mandatoryUpdateOverlay = new FrameLayout(this);
        mandatoryUpdateOverlay.setBackgroundColor(0xffffffff);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(28), dp(24), dp(28), dp(24));
        TextView title = new TextView(this);
        title.setText("긴급패치가 필요합니다");
        title.setTextSize(26);
        title.setTypeface(null, 1);
        title.setTextColor(0xff102a2e);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView detail = new TextView(this);
        String detailText = AppIdentity.APP_NAME + "을 계속 사용하기 전에 "
                + settings.pendingUpdateVersionName() + " 긴급패치를 설치해야 합니다. "
                + "Android가 설치 확인을 요청하면 화면의 안내를 따라 주세요.";
        String emergencyMessage = settings.pendingUpdateMessage();
        if (!emergencyMessage.isEmpty()) detailText += "\n\n" + emergencyMessage;
        detail.setText(detailText);
        detail.setTextSize(18);
        detail.setTextColor(0xff41535b);
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(-1, -2);
        detailParams.topMargin = dp(20);
        panel.addView(detail, detailParams);
        Button retry = actionButton("긴급패치 적용");
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(-1, -2);
        retryParams.topMargin = dp(28);
        panel.addView(retry, retryParams);
        retry.setOnClickListener(v -> {
            settings.clearPendingUpdateAwaitingPermission();
            settings.resetPendingUpdateInstallAttempted();
            applyUpdate();
        });
        mandatoryUpdateOverlay.addView(panel, new FrameLayout.LayoutParams(-1, -1));
        screen.addView(mandatoryUpdateOverlay, new FrameLayout.LayoutParams(-1, -1));
        mandatoryUpdateOverlay.bringToFront();
    }

    private void showRollbackVersions() {
        if (!settings.pendingUpdatePath().isEmpty()) {
            Toast.makeText(this, "현재 준비된 업데이트를 먼저 마쳐 주세요.", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            worker.execute(() -> {
                AutoUpdateModule.RollbackCatalog catalog = null;
                String failure = null;
                try { catalog = autoupdate.getRollbackCatalog(); }
                catch (Exception e) { failure = "롤백 목록을 불러오지 못했습니다. 인터넷 연결을 확인하세요."; }
                AutoUpdateModule.RollbackCatalog found = catalog;
                String error = failure;
                handler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (error != null) {
                        showUpdate(error);
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                    } else if (found == null || found.versions.isEmpty()) {
                        Toast.makeText(this, "롤백할 수 있는 버전이 없습니다.", Toast.LENGTH_LONG).show();
                    } else {
                        String[] labels = new String[found.versions.size()];
                        for (int i = 0; i < labels.length; i++) {
                            AutoUpdateModule.RollbackVersion version = found.versions.get(i);
                            labels[i] = (version.stable ? "★ 안정 버전 · " : "")
                            + version.versionName + " · 롤백 설치 번호 " + version.installVersionCode;
                        }
                        new AlertDialog.Builder(this).setTitle("롤백할 버전 선택")
                                .setItems(labels, (dialog, which) -> confirmRollback(found.versions.get(which)))
                                .setNegativeButton("취소", null).show();
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            Toast.makeText(this, "롤백 목록을 불러오지 못했습니다.", Toast.LENGTH_LONG).show();
        }
    }

    private void confirmRollback(AutoUpdateModule.RollbackVersion version) {
        String label = (version.stable ? "★ 안정 버전 · " : "") + version.versionName;
        new AlertDialog.Builder(this).setTitle("이 버전으로 롤백할까요?")
                .setMessage(label + "을(를) 롤백합니다.")
                .setPositiveButton("롤백", (dialog, which) -> startRollback(version))
                .setNegativeButton("취소", null).show();
    }

    private void startRollback(AutoUpdateModule.RollbackVersion version) {
        if (!updateRunning.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                AutoUpdateModule.Result result = autoupdate.checkAndDownloadRollback(version);
                handler.post(() -> {
                    updateRunning.set(false);
                    if (isFinishing() || isDestroyed()) return;
                    showUpdate("AutoUpdate · " + result.message);
                    if ("update-ready".equals(result.status)) applyUpdate();
                    else Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                });
            });
        } catch (RejectedExecutionException e) {
            updateRunning.set(false);
            Toast.makeText(this, "롤백 작업을 시작하지 못했습니다.", Toast.LENGTH_LONG).show();
        }
    }

    private void showSettings() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(8), dp(18), dp(4));

        TextView explanation = new TextView(this);
        explanation.setText("서버 주소가 비어 있으면 앱 자료는 이 기기에만 저장됩니다. 다른 기기와 동기화하려면 AutoSync 서버 주소와 발급된 앱 토큰이 필요합니다.");
        explanation.setText("AutoSync 자료는 H255 서버가 아니라 비공개 GitHub 저장소에 저장합니다. 저장소 쓰기 권한이 있는 GitHub 인증이 필요합니다.");
        form.addView(explanation);

        EditText server = field("GitHub 저장소 (소유자/이름)", settings.repository(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        form.addView(server);
        EditText token = field("GitHub 저장소 쓰기 토큰", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setTransformationMethod(PasswordTransformationMethod.getInstance());
        form.addView(token);
        CheckBox clearToken = new CheckBox(this);
        clearToken.setText("저장된 GitHub 인증 삭제");
        form.addView(clearToken);
        EditText update = field("앱별 AutoUpdate manifest URL (HTTPS)", settings.updateManifestUrl(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        form.addView(update);

        new AlertDialog.Builder(this).setTitle("모듈 설정").setView(form).setPositiveButton("저장", (dialog, which) -> {
            try {
                String nextToken = clearToken.isChecked() ? "" : token.getText().toString();
                if (!clearToken.isChecked() && nextToken.isEmpty()) nextToken = settings.githubToken();
                settings.save(server.getText().toString(), nextToken, update.getText().toString());
                MobileJobs.schedule(this);
                showLocalSyncState();
                runSync();
                runUpdateCheck();
            } catch (Exception e) {
                Toast.makeText(this, "설정을 저장하지 못했습니다. 입력값을 확인하세요.", Toast.LENGTH_LONG).show();
            }
        }).setNegativeButton("취소", null).show();
    }

    private EditText field(String hint, String value, int inputType) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setText(value);
        input.setInputType(inputType);
        return input;
    }

    private String verifyModuleContract() {
        try (InputStream in = getAssets().open("app-modules.json");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            JSONObject manifest = new JSONObject(out.toString(StandardCharsets.UTF_8.name()));
            if (!"autoupdate-app-modules-v1".equals(manifest.optString("contract"))
                    || !AppIdentity.APP_ID.equals(manifest.optString("app_id"))) {
                return "앱 설정 ID가 맞지 않습니다.";
            }
            JSONArray modules = manifest.getJSONArray("modules");
            boolean update = false;
            boolean sync = false;
            for (int i = 0; i < modules.length(); i++) {
                JSONObject item = modules.getJSONObject(i);
                String id = item.optString("module_id");
                int api = item.optInt("api_major");
                if ("AutoUpdate".equals(id) && api == AutoUpdateModule.API_MAJOR) update = true;
                if ("AutoSync".equals(id) && api == AutoSyncModule.API_MAJOR) sync = true;
            }
            return update && sync ? "" : "AutoUpdate/AutoSync API 1 설정이 필요합니다.";
        } catch (Exception e) {
            return "앱 모듈 manifest를 읽지 못했습니다.";
        }
    }

    private void showSync(String text) {
        if (syncStatus != null) syncStatus.setText(text);
    }

    private void showUpdate(String text) {
        if (updateStatus != null) updateStatus.setText(text);
    }

    private String installedVersionText() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return (info.versionName == null ? "unknown" : info.versionName) + " (versionCode " + code + ")";
        } catch (Exception e) {
            return "설치 버전을 확인할 수 없습니다.";
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
