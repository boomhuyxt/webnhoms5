package com.cinevault.net;

import java.rmi.Remote;
import java.rmi.RemoteException;

/**
 * Module 6 - Remote Interface cho dich vu xac thuc ban quyen qua Java RMI.
 */
public interface CopyrightRemoteService extends Remote {

    String SERVICE_NAME = "CopyrightService";
    int DEFAULT_PORT = 1099;

    /**
     * Xac thuc ban quyen tu xa. Server in va tra ve thong bao "Server đã được gọi từ xa".
     */
    String sayHello() throws RemoteException;
}
