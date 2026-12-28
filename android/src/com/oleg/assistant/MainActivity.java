package com.oleg.assistant;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int PERM_AUDIO = 41;
    private static final int REQ_VISOR_SCOPES = 57;
    private static final int REQ_MEDIA_IMAGES = 58;
    private static final int REQ_NOTIF = 59;
    private static final int REQ_FILE_CHOOSER = 60;
    private static final int MODE_IDLE = 0;
    private static final int MODE_MAIN = 1;
    private static final int MODE_STOP = 2;
    private static final int MODE_WAKE = 3;
    private static final long SILENCE_MS = 2000L;
    private static final Pattern WAKE_WORD = Pattern.compile("(?iu)\\b(олег|олек|лег)\\b");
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

    // Local barge-in detector: hears the user over the TTS voice and stops playback immediately.
    private AudioRecord bargeRecord;
    private Thread bargeThread;
    private volatile boolean bargeRunning = false;
    private AudioRecord wakeRecord;
    private Thread wakeThread;
    private volatile boolean wakeVadRunning = false;
    private AudioManager audioManager;
    private boolean scoOn = false;
    private VisorKit visorKit;
    private String pendingPhotoText = null;
    private volatile boolean meetingRecording = false;
    private Thread meetingThread;
    private ByteArrayOutputStream meetingPcm;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean wakeEnabled = true;
    private boolean wakeForeground = false;
    private Runnable wakeRestart;
    private boolean wakeFinalizing = false;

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
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(Intent.createChooser(i, "Выберите файл"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        visorKit = new VisorKit(this);
        initTts();
        initSpeech();

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO);
        }
        NotificationHelper.ensureChannels(this);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }

        web.loadUrl("file:///android_asset/index.html");
    }

    // ---------- Bluetooth headset / Ray-Ban Meta routing ----------

    private boolean hasBluetoothAudio() {
        if (audioManager == null) return false;
        try {
            for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void logAudioDevices(String tag) {
        if (audioManager == null) return;
        try {
            StringBuilder out = new StringBuilder();
            for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                out.append(d.getType()).append(':').append(d.getProductName()).append(' ');
            }
            StringBuilder in = new StringBuilder();
            for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                in.append(d.getType()).append(':').append(d.getProductName()).append(' ');
            }
            Log.i("OlegTTS", tag + " out=[" + out.toString().trim() + "] in=[" + in.toString().trim()
                    + "] mode=" + audioManager.getMode() + " scoOn=" + audioManager.isBluetoothScoOn());
        } catch (Exception ignored) { }
    }

    private void beginVoiceAudio() {
        if (audioManager == null) return;
        if (!hasBluetoothAudio()) return;
        try {
            AudioDeviceInfo sco = null;
            for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) { sco = d; break; }
            }
            boolean wasOn = scoOn;
            if (!wasOn) {
                logAudioDevices("audio before bt");
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (sco != null) {
                    boolean ok = audioManager.setCommunicationDevice(sco);
                    Log.i("OlegTTS", "setCommunicationDevice sco=" + ok);
                } else {
                    audioManager.startBluetoothSco();
                    audioManager.setBluetoothScoOn(true);
                }
                scoOn = true;
                Log.i("OlegTTS", "voice audio -> bluetooth headset");
            } else if (sco != null) {
                // Re-assert the route: SCO may have been dropped while recording paused.
                audioManager.setCommunicationDevice(sco);
            }
        } catch (Exception e) {
            Log.i("OlegTTS", "beginVoiceAudio err " + e);
        }
    }

    private void endVoiceAudio() {
        if (audioManager == null || !scoOn) return;
        scoOn = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            } else {
                audioManager.stopBluetoothSco();
                audioManager.setBluetoothScoOn(false);
            }
            audioManager.setMode(AudioManager.MODE_NORMAL);
            Log.i("OlegTTS", "voice audio -> phone");
        } catch (Exception e) {
            Log.i("OlegTTS", "endVoiceAudio err " + e);
        }
    }

    private void maybeEndVoiceAudio() {
        if (listenMode == MODE_IDLE && !ttsSpeaking && !awaitingTtsStart) {
            // Keep the headset audio route alive while wake word is listening, so it doesn't flip A2DP <-> SCO after every answer.
            if (wakeEnabled && wakeForeground && hasBluetoothAudio()) beginVoiceAudio();
            else endVoiceAudio();
        }
    }

    // ---------- Wake word «Олег» ----------

    private void cancelWakeRestart() {
        if (wakeRestart != null) {
            handler.removeCallbacks(wakeRestart);
            wakeRestart = null;
        }
    }

    private void stopWakeIfActive() {
        stopWakeIfActiveAndReport();
    }

    /** Stops the wake listener (recognizer or level detector); returns true when something was running. */
    private boolean stopWakeIfActiveAndReport() {
        cancelWakeRestart();
        boolean had = false;
        if (wakeRecord != null || wakeThread != null) {
            stopWakeVad();
            had = true;
        }
        if (listenMode == MODE_WAKE) {
            listenMode = MODE_IDLE;
            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
            had = true;
        }
        return had;
    }

    private void scheduleWakeRestart(long delayMs) {
        if (!wakeEnabled || !wakeForeground) return;
        if (listenMode != MODE_IDLE || ttsSpeaking || awaitingTtsStart) return;
        cancelWakeRestart();
        wakeRestart = () -> {
            wakeRestart = null;
            if (!wakeEnabled || !wakeForeground || listenMode != MODE_IDLE || ttsSpeaking || awaitingTtsStart) return;
            startWakeListener();
        };
        handler.postDelayed(wakeRestart, delayMs);
    }

    /** Idle wake listener. With a Bluetooth headset use the microphone level, so the glasses don't beep every few seconds. */
    private void startWakeListener() {
        if (!wakeEnabled || !wakeForeground) return;
        if (listenMode != MODE_IDLE || ttsSpeaking || awaitingTtsStart) return;
        // Always use the quiet level detector + transcription: no repeated Google SpeechRecognizer sessions and no blinking mic.
        beginVoiceAudio();
        startWakeVad();
    }

    private void startWakeVad() {
        stopWakeVad();
        try {
            int minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 3200;
            wakeRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf * 2, 6400));
            if (wakeRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                try { wakeRecord.release(); } catch (Exception ignored) { }
                wakeRecord = null;
                Log.i("OlegTTS", "wake vad init failed, fallback to recognizer");
                startRecognizer(MODE_WAKE);
                return;
            }
            wakeVadRunning = true;
            wakeRecord.startRecording();
            Log.i("OlegTTS", "wake vad start");
            wakeThread = new Thread(this::wakeVadLoop, "oleg-wake-vad");
            wakeThread.start();
        } catch (Exception e) {
            Log.i("OlegTTS", "wake vad err " + e);
            stopWakeVad();
            startRecognizer(MODE_WAKE);
        }
    }

    private void stopWakeVad() {
        wakeVadRunning = false;
        AudioRecord rec = wakeRecord;
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) { }
        }
        Thread t = wakeThread;
        wakeThread = null;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(250); } catch (Exception ignored) { }
        }
        if (rec != null) {
            try { rec.release(); } catch (Exception ignored) { }
        }
        wakeRecord = null;
    }

    private static void writePcm(java.io.ByteArrayOutputStream out, short[] data, int len) {
        for (int i = 0; i < len; i++) {
            int v = data[i];
            out.write(v & 0xff);
            out.write((v >> 8) & 0xff);
        }
    }

    private static byte[] makeWav(byte[] pcm, int rate) {
        int dataLen = pcm.length;
        byte[] wav = new byte[44 + dataLen];
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes());
        b.putInt(36 + dataLen);
        b.put("WAVE".getBytes());
        b.put("fmt ".getBytes());
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(rate);
        b.putInt(rate * 2);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes());
        b.putInt(dataLen);
        b.put(pcm);
        return wav;
    }

    private void wakeVadLoop() {
        final int FRAME = 320; // 20 ms at 16 kHz
        short[] buf = new short[FRAME];
        final java.util.ArrayDeque<short[]> pre = new java.util.ArrayDeque<>();
        java.io.ByteArrayOutputStream pcm = null;
        boolean recording = false;
        int silentFrames = 0;
        int recFrames = 0;
        double slow = 0.0;
        int warm = 0, hot = 0;
        long lastLog = 0;
        AudioRecord rec = wakeRecord;
        if (rec == null) return;
        while (wakeVadRunning) {
            int n;
            try { n = rec.read(buf, 0, buf.length); } catch (Exception e) { break; }
            if (n <= 0) {
                if (n < 0) break;
                continue;
            }
            double sum = 0.0;
            for (int i = 0; i < n; i++) {
                double v = buf[i] / 32768.0;
                sum += v * v;
            }
            double rms = Math.sqrt(sum / n);
            short[] frame = java.util.Arrays.copyOf(buf, n);
            if (!recording) {
                if (warm < 25) {
                    slow = (warm == 0) ? rms : slow * 0.8 + rms * 0.2;
                    warm++;
                } else if (rms <= slow * 1.4 + 0.003) {
                    slow = slow * 0.985 + rms * 0.015;
                }
                pre.addLast(frame);
                if (pre.size() > 25) pre.removeFirst(); // 0.5 s pre-roll so the start of «Олег» is never lost
                double thr = slow * 1.8 + 0.008;
                if (warm >= 15 && rms > thr) hot++; else hot = Math.max(0, hot - 1);
                if (hot >= 3) {
                    recording = true;
                    silentFrames = 0;
                    recFrames = 0;
                    hot = 0;
                    pcm = new java.io.ByteArrayOutputStream();
                    for (short[] f : pre) writePcm(pcm, f, f.length);
                    recFrames += pre.size();
                    pre.clear();
                    Log.i("OlegTTS", "wake capture start rms=" + Math.round(rms * 1000) + " slow=" + Math.round(slow * 1000));
                }
            } else {
                writePcm(pcm, frame, n);
                recFrames++;
                double quietThr = slow * 1.25 + 0.004;
                if (rms < quietThr) silentFrames++; else silentFrames = 0;
                boolean done = (recFrames >= 45 && silentFrames >= 28) || recFrames >= 300; // 0.56 s silence or 6 s max
                if (done) {
                    byte[] data = pcm.toByteArray();
                    recording = false;
                    if (data.length >= 8000) { // at least 0.25 s
                        byte[] wav = makeWav(data, 16000);
                        final String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
                        Log.i("OlegTTS", "wake capture done bytes=" + data.length + " frames=" + recFrames);
                        runOnUiThread(() -> {
                            if (wakeEnabled && wakeForeground) {
                                stopWakeVad();
                                js("if(window.onWakeAudio) window.onWakeAudio(" + JSONObject.quote(b64) + ",'audio/wav')");
                            }
                        });
                        break;
                    }
                    pcm = null;
                    pre.clear();
                    hot = 0;
                }
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastLog >= 600) {
                lastLog = now;
                Log.i("OlegTTS", "wake rms=" + Math.round(rms * 1000) + " slow=" + Math.round(slow * 1000)
                        + " hot=" + hot + " rec=" + recording);
            }
        }
    }

    private boolean containsWakeWord(ArrayList<String> list) {
        if (list == null) return false;
        for (String s : list) {
            if (s == null) continue;
            if (WAKE_WORD.matcher(normalizeForMatch(s)).find()) return true;
        }
        return false;
    }

    /** Returns the text after the wake word, "" for wake word only, or null when there is no wake word. */
    private String extractWakeCommand(ArrayList<String> list) {
        if (list == null) return null;
        boolean sawWake = false;
        for (String s : list) {
            if (s == null) continue;
            String low = s.toLowerCase(Locale.ROOT).replace('ё', 'е');
            java.util.regex.Matcher m = WAKE_WORD.matcher(low);
            if (m.find()) {
                sawWake = true;
                String tail = s.substring(Math.min(s.length(), m.end()));
                tail = tail.replaceAll("^[^\\p{L}\\p{N}]+", "").trim();
                if (!tail.isEmpty()) return tail;
            }
        }
        return sawWake ? "" : null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        wakeForeground = true;
        scheduleWakeRestart(900);
        js("if(window.onNativeResume) window.onNativeResume()");
    }

    @Override
    protected void onPause() {
        wakeForeground = false;
        cancelWakeRestart();
        boolean wasWake = stopWakeIfActiveAndReport();
        maybeEndVoiceAudio();
        super.onPause();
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
        // With a Bluetooth headset the local level detector stops playback; no Google listener restarts (and no beeps in the glasses).
        if (hasBluetoothAudio()) return;
        if (listenMode == MODE_MAIN || listenMode == MODE_STOP) return;
        stopAttempts = 0;
        scheduleStopRestart(0);
    }

    private void onTtsEnded(String id) {
        if (activeUtteranceId == null || id == null || !activeUtteranceId.equals(id)) return;
        Log.i("OlegTTS", "ended " + id);
        stopBargeIn();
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
        maybeEndVoiceAudio();
        scheduleWakeRestart(600);
    }

    private void stopTtsSpeech() {
        stopBargeIn();
        ttsSpeaking = false;
        awaitingTtsStart = false;
        pendingSpeechText = null;
        cancelPendingTts();
        activeUtteranceId = null;
        activeSpeechNorm = "";
        try { if (tts != null) tts.stop(); } catch (Exception ignored) { }
        maybeEndVoiceAudio();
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
            beginVoiceAudio();
            startBargeIn();
            final String speakId = id;
            Runnable doSpeak = () -> {
                if (!speakId.equals(activeUtteranceId) || !ttsSpeaking) return;
                try {
                    Log.i("OlegTTS", "ttsSpeakNow " + speakId);
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, speakId);
                } catch (Exception e) {
                    Log.i("OlegTTS", "tts speak error " + e);
                }
            };
            // Give Bluetooth SCO / the recorder a moment to settle, so the first words are not swallowed.
            if (hasBluetoothAudio()) handler.postDelayed(doSpeak, 300); else doSpeak.run();
        } catch (Exception e) {
            Log.i("OlegTTS", "tts speak error " + e);
            stopTtsSpeech();
            cancelStopRestart();
            listenMode = MODE_IDLE;
            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
        }
    }

    // ---------- Local barge-in via microphone level ----------

    private void startBargeIn() {
        stopBargeIn();
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
            int minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 3200;
            bargeRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf * 2, 6400));
            if (bargeRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.i("OlegTTS", "barge init failed state=" + bargeRecord.getState());
                try { bargeRecord.release(); } catch (Exception ignored) { }
                bargeRecord = null;
                return;
            }
            bargeRunning = true;
            bargeRecord.startRecording();
            Log.i("OlegTTS", "barge start state=" + bargeRecord.getRecordingState());
            bargeThread = new Thread(this::bargeLoop, "oleg-barge");
            bargeThread.start();
        } catch (Exception e) {
            Log.i("OlegTTS", "barge start err " + e);
            stopBargeIn();
        }
    }

    private void stopBargeIn() {
        bargeRunning = false;
        AudioRecord rec = bargeRecord;
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) { }
        }
        Thread t = bargeThread;
        bargeThread = null;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(250); } catch (Exception ignored) { }
        }
        if (rec != null) {
            try { rec.release(); } catch (Exception ignored) { }
        }
        bargeRecord = null;
    }

    private void bargeLoop() {
        short[] buf = new short[320]; // 20 ms at 16 kHz
        double fast = 0.0, slow = 0.0;
        int warm = 0, hot = 0;
        long lastLog = 0;
        AudioRecord rec = bargeRecord;
        if (rec == null) return;
        while (bargeRunning) {
            int n;
            try { n = rec.read(buf, 0, buf.length); } catch (Exception e) { break; }
            if (n <= 0) {
                if (n < 0) break;
                continue;
            }
            double sum = 0.0;
            for (int i = 0; i < n; i++) {
                double v = buf[i] / 32768.0;
                sum += v * v;
            }
            double rms = Math.sqrt(sum / n);
            if (warm < 25) {
                // ~0.5 s warm-up: learn the echo level of the TTS voice.
                slow = (warm == 0) ? rms : slow * 0.8 + rms * 0.2;
                fast = (warm == 0) ? rms : fast * 0.7 + rms * 0.3;
                warm++;
            } else {
                fast = fast * 0.72 + rms * 0.28;
                double threshold = slow * 1.5 + 0.004;
                if (fast > threshold && rms > slow * 1.2 + 0.003) {
                    hot++;
                } else {
                    hot = Math.max(0, hot - 1);
                }
                if (hot == 0) slow = slow * 0.985 + rms * 0.015;
                if (hot >= 4) {
                    Log.i("OlegTTS", "barge trigger rms=" + Math.round(rms * 1000) + " fast=" + Math.round(fast * 1000) + " slow=" + Math.round(slow * 1000));
                    runOnUiThread(() -> {
                        if (ttsSpeaking || awaitingTtsStart) handleVoiceStop();
                    });
                    break;
                }
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastLog >= 350) {
                lastLog = now;
                Log.i("OlegTTS", "rms=" + Math.round(rms * 1000) + " fast=" + Math.round(fast * 1000)
                        + " slow=" + Math.round(slow * 1000) + " hot=" + hot + " n=" + n);
            }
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
                    } else if (listenMode == MODE_WAKE) {
                        Log.i("OlegTTS", "wake ready");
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
                    if (mode == MODE_WAKE) {
                        listenMode = MODE_IDLE;
                        Log.i("OlegTTS", "wake error " + error);
                        scheduleWakeRestart(error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ? 4000 : 250);
                        return;
                    }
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
                    maybeEndVoiceAudio();
                    scheduleWakeRestart(2500);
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
                    if (mode == MODE_WAKE) {
                        Log.i("OlegTTS", "wake result " + list);
                        listenMode = MODE_IDLE;
                        cancelWakeRestart();
                        String cmd = extractWakeCommand(list);
                        if (cmd != null && !cmd.isEmpty()) {
                            maybeEndVoiceAudio();
                            js("if(window.onWakeCommand) window.onWakeCommand(" + JSONObject.quote(cmd) + ")");
                        } else if (cmd != null) {
                            // Wake word only: listen for the command itself.
                            handler.postDelayed(() -> {
                                if (listenMode == MODE_IDLE && !ttsSpeaking && !awaitingTtsStart) startRecognizer(MODE_MAIN);
                            }, 80);
                        } else {
                            scheduleWakeRestart(700);
                        }
                        return;
                    }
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
                    maybeEndVoiceAudio();
                    scheduleWakeRestart(2500);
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
                    } else if (listenMode == MODE_WAKE) {
                        ArrayList<String> list = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (!wakeFinalizing && containsWakeWord(list)) {
                            wakeFinalizing = true;
                            Log.i("OlegTTS", "wake partial " + list);
                            try { if (speech != null) speech.stopListening(); } catch (Exception ignored) { }
                        }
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
        boolean supportPartials = (mode == MODE_STOP || mode == MODE_WAKE);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, supportPartials ? 3 : 1);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, supportPartials);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        // Longer silence windows for wake/stop sessions keep them alive (and quiet in the glasses) for longer.
        long completeSilence = (mode == MODE_STOP || mode == MODE_WAKE) ? 20000L : SILENCE_MS;
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeSilence);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, Math.min(completeSilence, 1500L));
        return intent;
    }

    private void startRecognizer(int mode) {
        if (speech == null) {
            if (mode == MODE_MAIN) js("window.onVoiceError('Распознавание речи недоступно на устройстве')");
            return;
        }
        listenMode = mode;
        Log.i("OlegTTS", "startListening mode=" + mode);
        if (mode == MODE_MAIN || mode == MODE_STOP || mode == MODE_WAKE) beginVoiceAudio();
        if (mode == MODE_WAKE) wakeFinalizing = false;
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
        if (delayMs <= 0 && hasBluetoothAudio() && !scoOn) delayMs = 700; // let Bluetooth SCO connect before recording
        final long d = delayMs;
        handler.postDelayed(() -> {
            if (listenMode == MODE_IDLE) startRecognizer(MODE_MAIN);
        }, d);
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
        maybeEndVoiceAudio();
        scheduleWakeRestart(700);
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
        } else if (requestCode == REQ_MEDIA_IMAGES) {
            askCameraWithConsent();
        }
    }

    // ---------- Ray-Ban Meta camera via Visor VDK ----------

    private void requestMediaPermissionThenCamera() {
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{perm}, REQ_MEDIA_IMAGES);
        } else {
            askCameraWithConsent();
        }
    }

    private void askCameraWithConsent() {
        final String text = pendingPhotoText == null ? "" : pendingPhotoText;
        if (visorKit == null) { photoError(text, "Visor не установлен"); return; }
        Log.i("OlegVisor", "takePhoto start, text=" + text);
        visorKit.takePhoto(new VisorKit.PhotoCallback() {
            @Override public void onPhoto(String captureJson) {
                new Thread(() -> deliverPhoto(text, captureJson), "oleg-photo").start();
            }
            @Override public void onScopeNeeded() {
                openVisorConsent();
            }
            @Override public void onError(String message) {
                photoError(text, readableVisorError(message));
            }
        });
    }

    private void openVisorConsent() {
        try {
            Intent i = new Intent("com.macedonga.visor.kit.action.REQUEST_SCOPES");
            i.setPackage("com.macedonga.visor");
            i.putExtra("com.macedonga.visor.kit.extra.SCOPES", new String[]{"camera"});
            startActivityForResult(i, REQ_VISOR_SCOPES);
        } catch (Exception e) {
            Log.i("OlegVisor", "consent err " + e);
            photoError(pendingPhotoText == null ? "" : pendingPhotoText, "Не удалось открыть запрос доступа Visor");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VISOR_SCOPES) {
            String[] held = data != null ? data.getStringArrayExtra("com.macedonga.visor.kit.extra.SCOPES") : null;
            boolean ok = false;
            if (held != null) {
                for (String s : held) if ("camera".equals(s)) ok = true;
            }
            Log.i("OlegVisor", "scopes result code=" + resultCode + " held=" + (held == null ? "null" : java.util.Arrays.toString(held)));
            if (ok) askCameraWithConsent();
            else photoError(pendingPhotoText == null ? "" : pendingPhotoText, "Доступ к камере очков не выдан");
        } else if (requestCode == REQ_FILE_CHOOSER) {
            Uri[] res = null;
            if (data != null && data.getData() != null) res = new Uri[]{data.getData()};
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(res);
                filePathCallback = null;
            }
        }
    }

    // ---------- Meeting recording ----------

    private void startMeetingRecording() {
        if (meetingRecording) return;
        stopWakeIfActiveAndReport();
        stopBargeIn();
        stopTtsSpeech();
        cancelStopRestart();
        if (listenMode != MODE_IDLE) {
            listenMode = MODE_IDLE;
            try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
        }
        endVoiceAudio(); // release Bluetooth SCO so the phone's own microphone records the room
        meetingPcm = new ByteArrayOutputStream();
        meetingRecording = true;
        meetingThread = new Thread(this::meetingLoop, "oleg-meeting");
        meetingThread.start();
        Log.i("OlegTTS", "meeting start");
    }

    private void meetingLoop() {
        AudioRecord rec = null;
        try {
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) min = 3200;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 6400));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                meetingRecording = false;
                js("if(window.onMeetingError) window.onMeetingError('Микрофон недоступен')");
                return;
            }
            rec.startRecording();
            short[] buf = new short[4000]; // 250 ms
            long start = SystemClock.elapsedRealtime();
            while (meetingRecording && SystemClock.elapsedRealtime() - start < 5 * 60 * 1000L) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0 && meetingPcm != null) writePcm(meetingPcm, buf, n);
            }
        } catch (Exception e) {
            Log.i("OlegTTS", "meeting err " + e);
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Exception ignored) { }
                try { rec.release(); } catch (Exception ignored) { }
            }
        }
    }

    private void stopMeetingRecording(final boolean send) {
        if (!meetingRecording && meetingThread == null) return;
        meetingRecording = false;
        Thread t = meetingThread;
        meetingThread = null;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(800); } catch (Exception ignored) { }
        }
        byte[] pcm = meetingPcm != null ? meetingPcm.toByteArray() : new byte[0];
        meetingPcm = null;
        if (!send) return;
        int secs = Math.max(1, pcm.length / 32000);
        if (pcm.length < 8000) {
            js("if(window.onMeetingError) window.onMeetingError('Слишком короткая запись')");
            return;
        }
        byte[] wav = makeWav(pcm, 16000);
        String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
        Log.i("OlegTTS", "meeting done bytes=" + pcm.length + " sec=" + secs);
        js("if(window.onMeetingReady) window.onMeetingReady(" + JSONObject.quote(b64) + ",'audio/wav'," + secs + ")");
    }

    private String readableVisorError(String raw) {
        if (raw == null) return "Ошибка камеры очков";
        String low = raw.toLowerCase(Locale.ROOT);
        if (low.contains("not_connected")) return "Очки не подключены — проверь Visor";
        if (low.contains("busy")) return "Камера очков сейчас занята";
        if (low.contains("scope")) return "Нужно разрешить доступ к камере очков";
        if (low.contains("visor_missing")) return "Visor не установлен";
        if (low.contains("visor_too_old")) return "Обнови Visor";
        if (low.contains("not отвечает") || low.contains("visior") || low.contains("visор")) return raw;
        return raw.length() > 160 ? raw.substring(0, 160) : raw;
    }

    private void deliverPhoto(String text, String captureJson) {
        try {
            String uriStr = new JSONObject(captureJson).optString("uri", "");
            if (uriStr.isEmpty()) {
                photoError(text, "Visor не вернул ссылку на фото");
                return;
            }
            Uri uri = Uri.parse(uriStr);
            Bitmap bmp;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new Exception("не удалось открыть файл");
                bmp = BitmapFactory.decodeStream(in);
            }
            if (bmp == null) {
                photoError(text, "Не удалось прочитать фото");
                return;
            }
            int w = bmp.getWidth(), h = bmp.getHeight();
            float scale = Math.min(1f, 1024f / Math.max(w, h));
            if (scale < 1f) {
                bmp = Bitmap.createScaledBitmap(bmp, Math.round(w * scale), Math.round(h * scale), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out);
            final String b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            Log.i("OlegVisor", "photo ready " + bmp.getWidth() + "x" + bmp.getHeight() + " bytes=" + out.size() + " uri=" + uriStr);
            js("if(window.onPhotoReady) window.onPhotoReady(" + JSONObject.quote(text) + "," + JSONObject.quote(b64) + ",'image/jpeg')");
        } catch (Exception e) {
            Log.i("OlegVisor", "deliverPhoto err " + e);
            photoError(text, "Не удалось обработать фото: " + e.getMessage());
        }
    }

    private void photoError(String text, String message) {
        Log.i("OlegVisor", "photo error: " + message);
        js("if(window.onPhotoError) window.onPhotoError(" + JSONObject.quote(text == null ? "" : text) + "," + JSONObject.quote(message == null ? "" : message) + ")");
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
                        boolean wasWake = stopWakeIfActiveAndReport();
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
                        boolean bt = hasBluetoothAudio();
                        if (bt) beginVoiceAudio();
                        Runnable prep = () -> {
                            if (!id.equals(activeUtteranceId) || !ttsSpeaking) return;
                            if (speech == null || listenMode == MODE_MAIN || hasBluetoothAudio()) {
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
                        };
                        // Give Bluetooth SCO a moment to connect so TTS and the mic go through the glasses.
                        long prepDelay = bt ? 600 : (wasWake ? 180 : 0);
                        if (prepDelay > 0) handler.postDelayed(prep, prepDelay); else prep.run();
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void takePhotoAndAsk(final String text) {
            runOnUiThread(() -> {
                boolean wasWake = stopWakeIfActiveAndReport();
                try { stopTtsSpeech(); } catch (Exception ignored) { }
                cancelStopRestart();
                if (listenMode != MODE_IDLE || wasWake) {
                    listenMode = MODE_IDLE;
                    stopSilenceWatch();
                    try { if (speech != null) speech.cancel(); } catch (Exception ignored) { }
                }
                pendingPhotoText = text == null ? "" : text;
                requestMediaPermissionThenCamera();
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
                maybeEndVoiceAudio();
                scheduleWakeRestart(500);
            });
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(() -> {
                boolean wasWake = stopWakeIfActiveAndReport();
                boolean hadActive = (listenMode != MODE_IDLE) || ttsSpeaking || awaitingTtsStart || wasWake;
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
                maybeEndVoiceAudio();
                scheduleWakeRestart(800);
            });
        }

        @JavascriptInterface
        public void startMeeting() {
            runOnUiThread(() -> startMeetingRecording());
        }

        @JavascriptInterface
        public void stopMeeting() {
            runOnUiThread(() -> stopMeetingRecording(true));
        }

        @JavascriptInterface
        public void cancelMeeting() {
            runOnUiThread(() -> {
                stopMeetingRecording(false);
                scheduleWakeRestart(500);
            });
        }

        @JavascriptInterface
        public void syncNotifications(final String json) {
            try { NotificationHelper.syncSchedule(getApplicationContext(), json); }
            catch (Exception e) { Log.i("OlegTTS", "syncNotifications err " + e); }
        }

        @JavascriptInterface
        public void resumeWake() {
            runOnUiThread(() -> scheduleWakeRestart(700));
        }

        @JavascriptInterface
        public void setWakeEnabled(final boolean on) {
            runOnUiThread(() -> {
                wakeEnabled = on;
                Log.i("OlegTTS", "wakeEnabled=" + on);
                if (!on) {
                    stopWakeIfActive();
                    maybeEndVoiceAudio();
                } else {
                    scheduleWakeRestart(300);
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
        try { meetingRecording = false; stopBargeIn(); stopWakeVad(); cancelPendingTts(); cancelWakeRestart(); cancelStopRestart(); stopSilenceWatch(); endVoiceAudio(); } catch (Exception ignored) { }
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) { }
        try { if (speech != null) speech.destroy(); } catch (Exception ignored) { }
        try { if (web != null) web.destroy(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
