package com.macedonga.visor.kit.ipc;

import android.os.ParcelFileDescriptor;

interface IKitSession {
    oneway void call(long id, String method, String params) = 1;
    oneway void cancel(long id) = 2;
    oneway void subscribe(long id, String topic, String params) = 3;
    oneway void unsubscribe(long id) = 4;
    oneway void close() = 5;
    oneway void openFeed(long id, String feed, String params, in ParcelFileDescriptor sink) = 6;
}
