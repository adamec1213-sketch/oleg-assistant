package com.oleg.assistant;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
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
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int PERM_AUDIO = 41;
    private static final int MODE_IDLE = 0;
    private static final int MODE_MAIN = 1;
    private static final int MODE_STOP = 2;
    private static final long SILENCE_MS = 2000L;
    private static final Pattern STOP_WORDS = Pattern.compile(
            "(?iu)\\b(стоп|хватит|достаточно|замолчи|прекрати|перестань|тихо|молчи|стой|хорош|отмена|stop)\\b");
    private static final Pattern TOP_MISHEAR = Pattern.compile("(?iu)^(топ|стоп)(\\s+(топ|стоп))*$");
    private String activeSpeechNorm = "";

    private WebView web;
    private TextToSpeech tts;
    private SpeechRecognizer speech;
    private boolean ttsReady = false;
    private boolean pendingVoice = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int listenMode = MODE_IDLE;
    private boolean ttsSpeaking = false;
    private String activeUtteranceId = null;
    private int utteranceSeq = 0;
    private int voiceSeq = 0;
    private Runnable stopRestart;
    private Runnable silenceCheck;
    private Runnable pendingTtsTimeout;
    private int stopAttempts = 0;
    private boolean awaitingTtsStart = false;
    private String pendingSpeechText = null;

    // Silence auto-stop state for main voice input
    private boolean speechHeard = false;
    private boolean mainEnding = false;
    private long lastVoiceAt = 0L;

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

    // ---------- TTS ----------

    private void initTts() {
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                try {
                    int res = tts.setLanguage(Locale.forLanguageTag("ru-RU"));
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.getDefault());
                    }
                    applyMaleVoice();
                    tts.setSpeechRate(1.0f);
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) {
                            runOnUiThread(() -> onTtsStarted(utteranceId));
                        }
                        @Override public void onDone(String utteranceId) {
                            runOnUiThread(() -> onTtsEnded(utteranceId));
                        }
                        @Override public void onError(String utteranceId) {
                            runOnUiThread(() -> onTtsEnded(utteranceId));
                        }
                        @Override public void onStop(String utteranceId, boolean interrupted) {
                            runOnUiThread(() -> onTtsEnded(utteranceId));
                        }
                    });
                    ttsReady = true;
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void applyMaleVoice() {
        int bestScore = Integer.MIN_VALUE;
        Voice best = null;
        try {
            if (tts.getVoices() == null) return;
            for (Voice v : tts.getVoices()) {
                if (v == null || v.getLocale() == null) continue;
                if (!"ru".equals(v.getLocale().getLanguage())) continue;
                String name = v.getName() == null ? "" : v.getName().toLowerCase(Locale.ROOT);
                if (name.contains("language")) continue;
                String feats = v.getFeatures() == null ? "" : v.getFeatures().toString().toLowerCase(Locale.ROOT);
                // Google TTS Russian voices: rud/ruf are male, ruc/rue/dfc are female.
                boolean female = name.contains("ruc") || name.contains("rue") || name.contains("dfc")
                        || feats.contains("female");
                boolean male = !female && (name.contains("rud") || name.contains("ruf") || feats.contains("male"));
                int score = (male ? 100 : 0) - (female ? 60 : 0);
                if (name.contains("-local")) score += 20;
                if (name.contains("rud")) score += 5;
                if ("RU".equalsIgnoreCase(v.getLocale().getCountry())) score += 10;
                if (v.getQuality() >= Voice.QUALITY_HIGH) score += 3;
                if (best == null || score > bestScore) {
                    best = v;
                    bestScore = score;
                }
            }
        } catch (Exception e) {
            Log.i("OlegTTS", "voices error " + e);
        }
        if (best != null) {
            try {
                tts.setVoice(best);
                tts.setPitch(1.0f);
                Log.i("OlegTTS", "selected " + best.getName() + " score=" + bestScore);
                return;
            } catch (Exception e) {
                Log.i("OlegTTS", "setVoice error " + e);
            }
        }
        // Fallback: make the default voice sound deeper.
        tts.setPitch(0.8f);
        Log.i("OlegTTS", "fallback pitch 0.8");
    }

    private void onTtsStarted(String id) {
        if (id == null || activeUtteranceId == null || !activeUtteranceId.equals(id)) return;
        Log.i("OlegTTS", "started " + id);
        ttsSpeaking = true;
        if (listenMode == MODE_MAIN || listenMode == MODE_STOP) return;
        stopAttempts = 0;
        scheduleStopRestart(0);
    }

    private void onTtsEnded(String id) {
        if (activeUtteranceId == null || id == null || !activeUtteranceId.equals(id)) return;
        Log.i("OlegTTS", "ended " + id);
        ttsSpeaking = false;
        awaitingTtsStart = false;
        pendingSpeechText = null;
        cancelPendingTts();
        activeUtteranceId = null;
        activeSpeechNorm = "";
        if (listenMode == MODE_STOP) {
            cancelStopRestart();
            listenMode = MODE_IDLE;
            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
        }
    }

    private void stopTtsSpeech() {
        ttsSpeaking = false;
        awaitingTtsStart = false;
        pendingSpeechText = null;
        cancelPendingTts();
        activeUtteranceId = null;
        activeSpeechNorm = "";
        try { if (tts != null) tts.stop(); } catch (Exception ignored) { }
    }

    private void cancelPendingTts() {
        if (pendingTtsTimeout != null) {
            handler.removeCallbacks(pendingTtsTimeout);
            pendingTtsTimeout = null;
        }
    }

    private void beginTtsSpeak() {
        awaitingTtsStart = false;
        cancelPendingTts();
        if (tts == null || !ttsReady || activeUtteranceId == null || pendingSpeechText == null) return;
        String id = activeUtteranceId;
        String text = pendingSpeechText;
        pendingSpeechText = null;
        try {
            Log.i("OlegTTS", "ttsBeginSpeak " + id);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id);
        } catch (Exception e) {
            Log.i("OlegTTS", "tts speak error " + e);
            stopTtsSpeech();
            cancelStopRestart();
            listenMode = MODE_IDLE;
            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
        }
    }

    // ---------- Speech recognition ----------

    private void initSpeech() {
        try {
            speech = SpeechRecognizer.createSpeechRecognizer(this);
            speech.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    if (listenMode == MODE_MAIN) {
                        speechHeard = false;
                        mainEnding = false;
                        lastVoiceAt = System.currentTimeMillis();
                        js("window.onVoiceState('listening')");
                        startSilenceWatch();
                    } else if (listenMode == MODE_STOP) {
                        Log.i("OlegTTS", "stop ready");
                        if (awaitingTtsStart) beginTtsSpeak();
                    }
                }
                @Override public void onBeginningOfSpeech() {
                    if (listenMode == MODE_MAIN) {
                        speechHeard = true;
                        lastVoiceAt = System.currentTimeMillis();
                    }
                }
                @Override public void onRmsChanged(float rmsdB) {
                    if (listenMode == MODE_MAIN && !mainEnding && rmsdB >= 4.0f) {
                        speechHeard = true;
                        lastVoiceAt = System.currentTimeMillis();
                    }
                }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() {
                    if (listenMode == MODE_MAIN) {
                        // Recognizer itself detected the end of speech; make sure we stop after 2s of silence.
                        speechHeard = true;
                        long now = System.currentTimeMillis();
                        if (lastVoiceAt <= 0 || lastVoiceAt > now) lastVoiceAt = now;
                    }
                }
                @Override public void onError(int error) {
                    int mode = listenMode;
                    if (mode == MODE_STOP) {
                        Log.i("OlegTTS", "stop error " + error);
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || speech == null) {
                            cancelStopRestart();
                            if (awaitingTtsStart) beginTtsSpeak();
                            listenMode = MODE_IDLE;
                        } else if (ttsSpeaking || awaitingTtsStart) {
                            // Start speaking right away if the recognizer failed before TTS even began.
                            if (awaitingTtsStart) beginTtsSpeak();
                            scheduleStopRestart(80);
                        } else {
                            listenMode = MODE_IDLE;
                        }
                        return;
                    }
                    if (mode != MODE_MAIN) return;
                    stopSilenceWatch();
                    listenMode = MODE_IDLE;
                    String msg;
                    if (error == SpeechRecognizer.ERROR_NO_MATCH) msg = "Не расслышал, попробуйте ещё раз";
                    else if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) msg = "Не дождался речи";
                    else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) msg = "Нет разрешения на микрофон";
                    else if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) msg = "Нет сети для распознавания";
                    else msg = "Ошибка распознавания речи";
                    js("window.onVoiceError(" + JSONObject.quote(msg) + ")");
                }
                @Override public void onResults(Bundle results) {
                    int mode = listenMode;
                    ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (mode == MODE_STOP) {
                        Log.i("OlegTTS", "stop result " + list);
                        if (isStopCommand(list)) {
                            handleVoiceStop();
                        } else if (ttsSpeaking || awaitingTtsStart) {
                            if (awaitingTtsStart) beginTtsSpeak();
                            startRecognizer(MODE_STOP);
                        } else {
                            listenMode = MODE_IDLE;
                        }
                        return;
                    }
                    if (mode != MODE_MAIN) return;
                    stopSilenceWatch();
                    listenMode = MODE_IDLE;
                    if (list != null && !list.isEmpty()) {
                        js("window.onVoiceResult(" + JSONObject.quote(list.get(0)) + ")");
                    } else {
                        js("window.onVoiceError('Ничего не распознано')");
                    }
                }
                @Override public void onPartialResults(Bundle partialResults) {
                    if (listenMode == MODE_STOP) {
                        ArrayList<String> list = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        Log.i("OlegTTS", "stop partial " + list);
                        if (isStopCommand(list)) handleVoiceStop();
                    } else if (listenMode == MODE_MAIN && !mainEnding) {
                        lastVoiceAt = System.currentTimeMillis();
                    }
                }
                @Override public void onEvent(int eventType, Bundle params) { }
            });
        } catch (Exception ignored) {
            speech = null;
        }
    }

    private Intent buildIntent(int mode) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU");
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, mode == MODE_STOP ? 3 : 1);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, mode == MODE_STOP);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        // Ask the recognizer to stop after ~2 seconds of silence.
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_MS);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        return intent;
    }

    private void startRecognizer(int mode) {
        if (speech == null) {
            if (mode == MODE_MAIN) js("window.onVoiceError('Распознавание речи недоступно на устройстве')");
            return;
        }
        listenMode = mode;
        Log.i("OlegTTS", "startListening mode=" + mode);
        if (mode == MODE_MAIN) {
            voiceSeq++;
            speechHeard = false;
            mainEnding = false;
            lastVoiceAt = System.currentTimeMillis();
        }
        try {
            speech.startListening(buildIntent(mode));
        } catch (Exception e) {
            listenMode = MODE_IDLE;
            if (mode == MODE_MAIN) {
                stopSilenceWatch();
                js("window.onVoiceError('Не удалось запустить распознавание')");
            } else if (ttsSpeaking || awaitingTtsStart) {
                scheduleStopRestart(150);
            }
        }
    }

    private void startMainVoiceWithDelay(long delayMs) {
        if (speech == null) {
            js("window.onVoiceError('Распознавание речи недоступно на устройстве')");
            return;
        }
        listenMode = MODE_IDLE;
        handler.postDelayed(() -> {
            if (listenMode == MODE_IDLE) startRecognizer(MODE_MAIN);
        }, delayMs);
    }

    // ---------- 2-second silence auto-stop ----------

    private void startSilenceWatch() {
        stopSilenceWatch();
        final int seq = voiceSeq;
        silenceCheck = new Runnable() {
            @Override public void run() {
                if (listenMode != MODE_MAIN || mainEnding || seq != voiceSeq) return;
                long now = System.currentTimeMillis();
                if (speechHeard && now - lastVoiceAt >= SILENCE_MS) {
                    mainEnding = true;
                    try { if (speech != null) speech.stopListening(); } catch (Exception ignored) { }
                    handler.postDelayed(() -> {
                        if (listenMode == MODE_MAIN && mainEnding && seq == voiceSeq) {
                            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
                            stopSilenceWatch();
                            listenMode = MODE_IDLE;
                            js("window.onVoiceError('Не расслышал, попробуйте ещё раз')");
                        }
                    }, 1500);
                    return;
                }
                handler.postDelayed(this, 200);
            }
        };
        handler.postDelayed(silenceCheck, 200);
    }

    private void stopSilenceWatch() {
        if (silenceCheck != null) {
            handler.removeCallbacks(silenceCheck);
            silenceCheck = null;
        }
    }

    // ---------- Voice barge-in: "стоп/хватит/..." stops TTS ----------

    private String normalizeForMatch(String s) {
        if (s == null) return "";
        s = s.toLowerCase(Locale.ROOT).replace('ё', 'е');
        return s.replaceAll("[^a-zа-я0-9]+", " ").trim();
    }

    private boolean isStopCommand(ArrayList<String> list) {
        if (list == null) return false;
        for (String text : list) {
            if (text == null) continue;
            String t = normalizeForMatch(text);
            if (t.isEmpty() || t.length() > 80) continue;
            // Ignore the TTS voice itself if the microphone picked up a word from the reply.
            if (!activeSpeechNorm.isEmpty() && activeSpeechNorm.contains(t)) continue;
            if (STOP_WORDS.matcher(t).find()) return true;
            // "стоп" is sometimes recognized as "топ" (possibly repeated).
            if (TOP_MISHEAR.matcher(t).matches()) return true;
        }
        return false;
    }

    private void handleVoiceStop() {
        Log.i("OlegTTS", "stop command detected");
        cancelStopRestart();
        listenMode = MODE_IDLE;
        boolean wasSpeaking = ttsSpeaking || awaitingTtsStart;
        stopTtsSpeech();
        try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
        if (wasSpeaking) js("if (window.onSpeakStopped) window.onSpeakStopped()");
    }

    private void scheduleStopRestart(long delayMs) {
        cancelStopRestart();
        if (!ttsSpeaking && !awaitingTtsStart) { listenMode = MODE_IDLE; return; }
        if (speech == null) { listenMode = MODE_IDLE; awaitingTtsStart = false; if (pendingSpeechText != null) beginTtsSpeak(); return; }
        if (++stopAttempts > 80) { listenMode = MODE_IDLE; if (awaitingTtsStart) beginTtsSpeak(); return; }
        listenMode = MODE_STOP;
        stopRestart = () -> {
            stopRestart = null;
            if ((ttsSpeaking || awaitingTtsStart) && listenMode == MODE_STOP) startRecognizer(MODE_STOP);
        };
        handler.postDelayed(stopRestart, delayMs);
    }

    private void cancelStopRestart() {
        if (stopRestart != null) {
            handler.removeCallbacks(stopRestart);
            stopRestart = null;
        }
    }

    // ---------- permissions / UI bridge ----------

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (pendingVoice) {
                pendingVoice = false;
                if (granted) startMainVoiceWithDelay(0);
                else js("window.onVoiceError('Разрешите доступ к микрофону в настройках')");
            }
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
                        cancelStopRestart();
                        cancelPendingTts();
                        if (listenMode == MODE_STOP) {
                            listenMode = MODE_IDLE;
                            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
                        }
                        String id = "oleg-" + (++utteranceSeq);
                        activeUtteranceId = id;
                        activeSpeechNorm = normalizeForMatch(clean);
                        pendingSpeechText = clean;
                        ttsSpeaking = true;
                        Log.i("OlegTTS", "speak " + id + " chars=" + clean.length());
                        if (speech == null || listenMode == MODE_MAIN) {
                            beginTtsSpeak();
                        } else {
                            // Prepare the stop-command listener first, start speaking as soon as it is ready.
                            awaitingTtsStart = true;
                            stopAttempts = 0;
                            startRecognizer(MODE_STOP);
                            if (awaitingTtsStart) {
                                pendingTtsTimeout = () -> {
                                    pendingTtsTimeout = null;
                                    if (awaitingTtsStart) beginTtsSpeak();
                                };
                                handler.postDelayed(pendingTtsTimeout, 1000);
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void stopSpeak() {
            runOnUiThread(() -> {
                stopTtsSpeech();
                cancelStopRestart();
                if (listenMode == MODE_STOP) {
                    listenMode = MODE_IDLE;
                    try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(() -> {
                boolean hadActive = (listenMode != MODE_IDLE) || ttsSpeaking || awaitingTtsStart;
                stopTtsSpeech();
                cancelStopRestart();
                if (hadActive) {
                    listenMode = MODE_IDLE;
                    try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingVoice = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO);
                } else {
                    startMainVoiceWithDelay(hadActive ? 180 : 0);
                }
            });
        }

        @JavascriptInterface
        public void stopVoice() {
            runOnUiThread(() -> {
                stopSilenceWatch();
                if (speech != null) {
                    try { speech.cancel(); } catch (Exception ignored) { }
                }
                if (listenMode == MODE_MAIN) listenMode = MODE_IDLE;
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
        try { cancelPendingTts(); cancelStopRestart(); stopSilenceWatch(); } catch (Exception ignored) { }
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) { }
        try { if (speech != null) speech.destroy(); } catch (Exception ignored) { }
        try { if (web != null) web.destroy(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
