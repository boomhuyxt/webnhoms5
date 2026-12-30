package com.cinevault.cau6;

import java.io.IOException;

/** Câu 6. Client dùng chung cho web, ứng dụng xem phim và bản chạy trên console. */
public final class RmiCopyrightClient {
    private RmiCopyrightClient() {}

    public static String sayHello() throws Exception {
        boolean auto = Boolean.parseBoolean(System.getenv().getOrDefault("RMI_AUTO_START", "true"));
        String reply = callRemoteSayHello(auto);
        if (!reply.startsWith(RmiCopyrightServer.REMOTE_CALLED_MESSAGE)) throw new IOException("Phản hồi RMI không khớp.");
        return reply;
    }

    public static String callRemoteSayHello(boolean autoStartEmbedded) throws Exception {
        CopyrightRemoteService stub = RmiCopyrightServer.lookupStub(
                RmiCopyrightServer.resolveEnvRmiHost(), RmiCopyrightServer.resolveEnvRmiPort(), autoStartEmbedded);
        String reply = stub.sayHello();
        if (!RmiCopyrightServer.isEmbeddedRunning()) RmiCopyrightServer.recordExternalLog(reply);
        return reply;
    }

    /** Khi thực hành riêng, chạy RmiCopyrightServer trước rồi chạy file này. */
    public static void main(String[] args) throws Exception {
        System.out.println(callRemoteSayHello(false));
    }
}
