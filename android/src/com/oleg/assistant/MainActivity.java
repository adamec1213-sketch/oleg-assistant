package com.oleg.assistant;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int PERM_AUDIO = 41;
    private WebView web;
    private TextToSpeech tts;
    private SpeechRecognizer speech;
    private boolean ttsReady = false;
    private boolean pendingVoice = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#090c13"));
        getWindow().setNavigationBarColor(Color.parseColor("#0a0d15"));
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#090c13"));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#090c13"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        initTts();
        initSpeech();

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO);
        }

        web.loadUrl("file:///android_asset/index.html");
    }

    private void initTts() {
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                try {
                    int res = tts.setLanguage(Locale.forLanguageTag("ru-RU"));
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.getDefault());
                    }
                    tts.setSpeechRate(1.0f);
                    tts.setPitch(1.0f);
                    ttsReady = true;
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void initSpeech() {
        try {
            speech = SpeechRecognizer.createSpeechRecognizer(this);
            speech.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { js("window.onVoiceState('listening')"); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rmsdB) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onError(int error) {
                    String msg;
                    if (error == SpeechRecognizer.ERROR_NO_MATCH) msg = "Не расслышал, попробуйте ещё раз";
                    else if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) msg = "Не дождался речи";
                    else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) msg = "Нет разрешения на микрофон";
                    else if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) msg = "Нет сети для распознавания";
                    else msg = "Ошибка распознавания речи";
                    js("window.onVoiceError(" + JSONObject.quote(msg) + ")");
                }
                @Override public void onResults(Bundle results) {
                    ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (list != null && !list.isEmpty()) {
                        js("window.onVoiceResult(" + JSONObject.quote(list.get(0)) + ")");
                    } else {
                        js("window.onVoiceError('Ничего не распознано')");
                    }
                }
                @Override public void onPartialResults(Bundle partialResults) { }
                @Override public void onEvent(int eventType, Bundle params) { }
            });
        } catch (Exception ignored) {
            speech = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (pendingVoice) {
                pendingVoice = false;
                if (granted) startVoiceOnUi();
                else js("window.onVoiceError('Разрешите доступ к микрофону в настройках')");
            }
        }
    }

    private void startVoiceOnUi() {
        if (speech == null) {
            js("window.onVoiceError('Распознавание речи недоступно на устройстве')");
            return;
        }
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU");
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            speech.startListening(intent);
        } catch (Exception e) {
            js("window.onVoiceError('Не удалось запустить распознавание')");
        }
    }

    private void js(final String code) {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    private String cleanForSpeech(String text) {
        if (text == null) return "";
        return text.replace("**", "").replace("`", "").replace("#", "").trim();
    }

    private class Bridge {
        @JavascriptInterface
        public void speak(final String text) {
            final String clean = cleanForSpeech(text);
            if (clean.isEmpty()) return;
            runOnUiThread(() -> {
                if (tts != null && ttsReady) {
                    try {
                        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "oleg");
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void stopSpeak() {
            runOnUiThread(() -> {
                if (tts != null && ttsReady) {
                    try { tts.stop(); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingVoice = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO);
                } else {
                    startVoiceOnUi();
                }
            });
        }

        @JavascriptInterface
        public void stopVoice() {
            runOnUiThread(() -> {
                if (speech != null) {
                    try { speech.stopListening(); speech.cancel(); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public String platform() {
            return "android";
        }

        @JavascriptInterface
        public String version() {
            return "0.1.0";
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) { }
        try { if (speech != null) speech.destroy(); } catch (Exception ignored) { }
        try { if (web != null) web.destroy(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
