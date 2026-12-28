package com.macedonga.visor.kit.ipc;

oneway interface IKitClient {
    void result(long id, String result) = 1;
    void failure(long id, String failure) = 2;
    void event(long subscription, String event) = 3;
    void ended(long subscription, String failure) = 4;
}
