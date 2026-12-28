package com.oleg.assistant;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.macedonga.visor.kit.ipc.IKitClient;
import com.macedonga.visor.kit.ipc.IKitService;
import com.macedonga.visor.kit.ipc.IKitSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Minimal pure-Java client for Visor's VDK service (com.macedonga.visor:kit).
 * Implements the frozen binder protocol directly so the app stays Gradle-free.
 */
public class VisorKit {
    private static final String TAG = "OlegVisor";
    private static final String VISOR_PACKAGE = "com.macedonga.visor";
    private static final String ACTION_BIND = "com.macedonga.visor.kit.action.BIND";

    public interface PhotoCallback {
        void onPhoto(String captureJson);
        void onScopeNeeded();
        void onError(String message);
    }

    private static class KitFailure extends Exception {
        KitFailure(String json) { super(json); }
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicLong ids = new AtomicLong();
    private final ConcurrentHashMap<Long, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    private final CountDownLatch bindLatch = new CountDownLatch(1);

    private IKitService service;
    private volatile IKitSession session;
    private boolean bindStarted = false;
    private boolean bindResult = false;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            Log.i(TAG, "Visor service connected");
            service = IKitService.Stub.asInterface(binder);
            bindLatch.countDown();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            Log.i(TAG, "Visor service disconnected");
            service = null;
            session = null;
        }
        @Override public void onBindingDied(ComponentName name) {
            Log.i(TAG, "Visor binding died");
            service = null;
            session = null;
        }
        @Override public void onNullBinding(ComponentName name) {
            Log.i(TAG, "Visor null binding");
            bindLatch.countDown();
        }
    };

    private final IKitClient.Stub client = new IKitClient.Stub() {
        @Override public void result(long id, String result) {
            CompletableFuture<String> f = pending.get(id);
            if (f != null) f.complete(result);
        }
        @Override public void failure(long id, String failure) {
            CompletableFuture<String> f = pending.get(id);
            if (f != null) f.completeExceptionally(new KitFailure(failure));
        }
        @Override public void event(long subscription, String event) { }
        @Override public void ended(long subscription, String failure) { }
    };

    public VisorKit(Context context) {
        this.ctx = context.getApplicationContext();
    }

    private void ensureService() throws Exception {
        if (session != null) return;
        synchronized (lock) {
            if (session != null) return;
            if (!bindStarted) {
                bindStarted = true;
                main.post(() -> {
                    try {
                        Intent intent = new Intent(ACTION_BIND).setPackage(VISOR_PACKAGE);
                        int flags = Context.BIND_AUTO_CREATE
                                | (Build.VERSION.SDK_INT >= 29 ? Context.BIND_INCLUDE_CAPABILITIES : 0);
                        bindResult = ctx.bindService(intent, conn, flags);
                        Log.i(TAG, "bindService -> " + bindResult);
                    } catch (Exception e) {
                        Log.i(TAG, "bindService err " + e);
                        bindResult = false;
                    }
                    if (!bindResult && bindLatch.getCount() > 0) bindLatch.countDown();
                });
            }
            if (!bindLatch.await(6, TimeUnit.SECONDS) || service == null) {
                throw new Exception("Visor не отвечает (служба VDK недоступна)");
            }
            IKitSession s = service.open(client);
            if (s == null) throw new Exception("Visor не дал сессию");
            session = s;
        }
    }

    private String call(String method, String params, long timeoutMs) throws Exception {
        IKitSession s = session;
        if (s == null) throw new Exception("Нет соединения с Visor");
        long id = ids.incrementAndGet();
        CompletableFuture<String> f = new CompletableFuture<>();
        pending.put(id, f);
        try {
            s.call(id, method, params);
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException ee) {
            Throwable c = ee.getCause();
            throw new KitFailure(c != null ? c.getMessage() : "failure");
        } finally {
            pending.remove(id);
        }
    }

    private String hello() throws Exception {
        ensureService();
        String params = new JSONObject()
                .put("protocol", 1)
                .put("kit", "oleg-assistant 0.1")
                .toString();
        String res = call("kit.hello", params, 8000);
        Log.i(TAG, "hello: " + res);
        return res;
    }

    public void takePhoto(final PhotoCallback cb) {
        io.execute(() -> {
            try {
                String welcome = hello();
                boolean cameraGranted = false;
                try {
                    JSONObject w = new JSONObject(welcome);
                    JSONArray granted = w.optJSONArray("granted");
                    if (granted != null) {
                        for (int i = 0; i < granted.length(); i++) {
                            if ("camera".equals(granted.optString(i))) cameraGranted = true;
                        }
                    }
                } catch (Exception ignored) { }
                if (!cameraGranted) {
                    main.post(cb::onScopeNeeded);
                    return;
                }
                String capture = call("camera.photo", "{\"import\":true}", 60000);
                Log.i(TAG, "photo capture: " + capture);
                main.post(() -> cb.onPhoto(capture));
            } catch (KitFailure kf) {
                String msg = kf.getMessage();
                Log.i(TAG, "failure: " + msg);
                main.post(() -> {
                    if (msg != null && msg.contains("scope")) cb.onScopeNeeded();
                    else cb.onError(msg);
                });
            } catch (Exception e) {
                Log.i(TAG, "takePhoto err " + e);
                main.post(() -> cb.onError(String.valueOf(e.getMessage())));
            }
        });
    }
}
