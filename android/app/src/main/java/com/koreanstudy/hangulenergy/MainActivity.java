package com.koreanstudy.hangulenergy;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.tts.TextToSpeech;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final String APP_URL = "https://appassets.androidplatform.net/assets/index.html";
    private static final String REMOTE_INDEX_URL = "https://raw.githubusercontent.com/hunchin79/korean/main/index.html";
    private static final String CACHED_INDEX_NAME = "cached_index.html";
    private static final String PREFS_NAME = "hangul_updater_prefs";
    private static final String KEY_APK_UPDATE_TIME = "apk_update_time";

    private WebView webView;
    private ValueCallback<Uri[]> pendingFilePathCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ActivityResultLauncher<Intent> createBackupFileLauncher;
    private String pendingBackupContent = null;
    private volatile boolean isDestroyedFlag = false;

    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private String pendingSpeechText = null;
    private float pendingSpeechRate = 0.9f;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        clearStaleCacheIfApkUpdated();

        webView = new WebView(this);
        setContentView(webView);

        // Initialize Android native Korean TTS
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int res = tts.setLanguage(Locale.KOREAN);
                ttsReady = (res != TextToSpeech.LANG_MISSING_DATA
                        && res != TextToSpeech.LANG_NOT_SUPPORTED);
                if (ttsReady && pendingSpeechText != null) {
                    String text = pendingSpeechText;
                    float rate = pendingSpeechRate;
                    pendingSpeechText = null;
                    speakNative(text, rate);
                }
            }
        });

        // Register gallery / file picker launcher for <input type="file" accept="image/*">
        fileChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (pendingFilePathCallback == null) return;
                    Uri[] results = null;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        if (data.getData() != null) {
                            results = new Uri[]{data.getData()};
                        } else if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                            int count = data.getClipData().getItemCount();
                            results = new Uri[count];
                            for (int i = 0; i < count; i++) {
                                results[i] = data.getClipData().getItemAt(i).getUri();
                            }
                        }
                    }
                    pendingFilePathCallback.onReceiveValue(results);
                    pendingFilePathCallback = null;
                }
        );

        // Register native Save As launcher for backup .json file export
        createBackupFileLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    boolean savedOk = false;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null && result.getData().getData() != null) {
                        Uri uri = result.getData().getData();
                        if (pendingBackupContent != null) {
                            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null) {
                                    os.write(pendingBackupContent.getBytes(StandardCharsets.UTF_8));
                                    os.flush();
                                    savedOk = true;
                                }
                            } catch (Exception e) {
                                runOnUiThread(() -> Toast.makeText(this, "백업 파일 저장 실패: " + e.getMessage(), Toast.LENGTH_LONG).show());
                            }
                        }
                    }
                    pendingBackupContent = null;
                    if (savedOk) {
                        runOnUiThread(() -> Toast.makeText(this, "백업 파일을 저장했어요!", Toast.LENGTH_SHORT).show());
                    }
                    notifyJsBackupResult(savedOk);
                }
        );

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        // Serve local assets over secure HTTPS origin so localStorage & IndexedDB work reliably
        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null
                        && "appassets.androidplatform.net".equals(url.getHost())
                        && "/assets/index.html".equals(url.getPath())) {
                    File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
                    if (cached.exists() && cached.length() > 10000) {
                        try {
                            WebResourceResponse resp = new WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    new FileInputStream(cached)
                            );
                            Map<String, String> headers = new HashMap<>();
                            headers.put("Cache-Control", "no-store, no-cache, must-revalidate");
                            resp.setResponseHeaders(headers);
                            return resp;
                        } catch (Exception ignored) {
                            // Fall back to bundled asset
                        }
                    }
                }
                return assetLoader.shouldInterceptRequest(url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams
            ) {
                if (pendingFilePathCallback != null) {
                    pendingFilePathCallback.onReceiveValue(null);
                }
                pendingFilePathCallback = filePathCallback;

                boolean wantsImageOnly = false;
                if (fileChooserParams != null && fileChooserParams.getAcceptTypes() != null) {
                    for (String t : fileChooserParams.getAcceptTypes()) {
                        if (t != null && t.trim().startsWith("image/")) {
                            wantsImageOnly = true;
                            break;
                        }
                    }
                }
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(wantsImageOnly ? "image/*" : "*/*");
                String chooserTitle = wantsImageOnly ? "캐릭터 사진 선택" : "백업 파일 선택";
                Intent chooser = Intent.createChooser(intent, chooserTitle);
                try {
                    fileChooserLauncher.launch(chooser);
                } catch (Exception e) {
                    pendingFilePathCallback.onReceiveValue(null);
                    pendingFilePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.addJavascriptInterface(new AndroidTtsBridge(), "AndroidTTS");
        webView.addJavascriptInterface(new AndroidHapticBridge(), "AndroidHaptic");
        webView.addJavascriptInterface(new AndroidBackupBridge(), "AndroidBackup");
        webView.loadUrl(APP_URL);

        // Background check for GitHub index.html updates (offline-safe)
        checkForWebUpdateInBackground();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });
    }

    private void clearStaleCacheIfApkUpdated() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long apkUpdateTime = pi.lastUpdateTime;
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            long savedTime = prefs.getLong(KEY_APK_UPDATE_TIME, 0L);
            if (apkUpdateTime != savedTime) {
                File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
                if (cached.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cached.delete();
                }
                prefs.edit().putLong(KEY_APK_UPDATE_TIME, apkUpdateTime).apply();
            }
        } catch (Exception ignored) {
        }
    }

    private void checkForWebUpdateInBackground() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(REMOTE_INDEX_URL + "?t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setUseCaches(false);
                conn.setRequestProperty("Cache-Control", "no-cache");
                conn.setRequestProperty("User-Agent", "HangulEnergyGame-Android");

                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;

                byte[] remoteBytes = readAllBytes(conn.getInputStream());
                if (remoteBytes.length < 20000) return;

                String text = new String(remoteBytes, StandardCharsets.UTF_8);
                if (!text.contains("<!DOCTYPE html>") || !text.contains("</html>")) return;

                byte[] currentBytes = readCurrentlyActiveIndexBytes();
                if (currentBytes != null && Arrays.equals(sha256(remoteBytes), sha256(currentBytes))) {
                    return; // Already up to date
                }

                File tmpFile = new File(getFilesDir(), CACHED_INDEX_NAME + ".tmp");
                File targetFile = new File(getFilesDir(), CACHED_INDEX_NAME);
                try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    fos.write(remoteBytes);
                    fos.flush();
                }
                if (!tmpFile.renameTo(targetFile)) {
                    // Fallback direct write if rename fails
                    try (FileOutputStream fos = new FileOutputStream(targetFile)) {
                        fos.write(remoteBytes);
                        fos.flush();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }

                runOnUiThread(() -> {
                    if (!isDestroyedFlag && webView != null) {
                        Toast.makeText(this, "최신 업데이트를 반영합니다!", Toast.LENGTH_SHORT).show();
                        webView.reload();
                    }
                });
            } catch (Exception ignored) {
                // Offline or network error: silently keep using cached/bundled index.html
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private byte[] readCurrentlyActiveIndexBytes() {
        File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
        if (cached.exists() && cached.length() > 10000) {
            try (InputStream is = new FileInputStream(cached)) {
                return readAllBytes(is);
            } catch (Exception ignored) {
            }
        }
        try (InputStream is = getAssets().open("index.html")) {
            return readAllBytes(is);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = is.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    private static byte[] sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(data);
    }

    private void speakNative(String text, float rate) {
        if (tts == null || !ttsReady) {
            pendingSpeechText = text;
            pendingSpeechRate = rate;
            return;
        }
        float safeRate = Math.max(0.5f, Math.min(1.8f, rate));
        tts.setSpeechRate(safeRate);
        tts.setPitch(1.06f);
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "utt_" + System.currentTimeMillis());
    }

    public class AndroidTtsBridge {
        @JavascriptInterface
        public void speak(String text, float rate) {
            runOnUiThread(() -> speakNative(text, rate));
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                if (tts != null) tts.stop();
            });
        }
    }

    private void vibrateNative(long[] timings) {
        if (timings == null || timings.length == 0) return;
        try {
            Vibrator vibrator = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;

            if (timings.length == 1) {
                long dur = Math.max(10L, Math.min(800L, timings[0]));
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    vibrator.vibrate(dur);
                }
            } else {
                long[] pattern = new long[timings.length + 1];
                pattern[0] = 0L; // Start immediately
                for (int i = 0; i < timings.length; i++) {
                    pattern[i + 1] = Math.max(0L, Math.min(800L, timings[i]));
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    vibrator.vibrate(pattern, -1);
                }
            }
        } catch (Exception ignored) {
        }
    }

    public class AndroidHapticBridge {
        @JavascriptInterface
        public void vibrate(String patternCsv) {
            if (patternCsv == null || patternCsv.trim().isEmpty()) return;
            String[] parts = patternCsv.split(",");
            long[] timings = new long[parts.length];
            for (int i = 0; i < parts.length; i++) {
                try {
                    timings[i] = Long.parseLong(parts[i].trim());
                } catch (NumberFormatException e) {
                    timings[i] = 40L;
                }
            }
            runOnUiThread(() -> vibrateNative(timings));
        }
    }

    private void notifyJsBackupResult(boolean ok) {
        runOnUiThread(() -> {
            if (!isDestroyedFlag && webView != null) {
                webView.evaluateJavascript(
                        "window.__onAndroidBackupSaved && window.__onAndroidBackupSaved(" + ok + ");",
                        null
                );
            }
        });
    }

    public class AndroidBackupBridge {
        @JavascriptInterface
        public void saveFile(String suggestedName, String content) {
            runOnUiThread(() -> {
                pendingBackupContent = content != null ? content : "";
                String safeName = (suggestedName != null && !suggestedName.trim().isEmpty())
                        ? suggestedName.trim()
                        : "hangul-pokemon-backup.json";
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, safeName);
                try {
                    createBackupFileLauncher.launch(intent);
                } catch (Exception e) {
                    pendingBackupContent = null;
                    Toast.makeText(MainActivity.this, "저장 창을 열 수 없어요.", Toast.LENGTH_SHORT).show();
                    notifyJsBackupResult(false);
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        isDestroyedFlag = true;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
