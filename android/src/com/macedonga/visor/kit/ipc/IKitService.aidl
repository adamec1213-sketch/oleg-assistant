package com.macedonga.visor.kit.ipc;

import com.macedonga.visor.kit.ipc.IKitClient;
import com.macedonga.visor.kit.ipc.IKitSession;

interface IKitService {
    IKitSession open(IKitClient client) = 1;
}
