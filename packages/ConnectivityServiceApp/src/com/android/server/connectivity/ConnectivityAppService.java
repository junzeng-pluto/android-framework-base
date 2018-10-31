package com.android.server.connectivity;

import android.annotation.NonNull;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.IConnectivityAppConnector;
import android.net.IIpClientCallbacks;
import android.net.Network;
import android.net.NetworkRequest;
import android.net.dhcp.DhcpServer;
import android.net.dhcp.DhcpServingParams;
import android.net.dhcp.IDhcpServer;
import android.net.dhcp.IDhcpServerCallbacks;
import android.net.ip.IpClient;
import android.net.util.InterfaceParams;
import android.net.util.SharedLog;
import android.os.HandlerThread;
import android.os.IBinder;

import android.net.INetworkMonitor;
import android.net.INetworkMonitorCallback;
import android.net.PrivateDnsConfig;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

public class ConnectivityAppService extends Service {
    private static final String TAG = ConnectivityAppService.class.getName();

    public static IBinder getConnector(Context context) {
        return new ConnectivityAppConnector(context);
    }

    @NonNull
    @Override
    public IBinder onBind(Intent intent) {
        return new ConnectivityAppConnector(this);
    }

    private static class ConnectivityAppConnector extends IConnectivityAppConnector.Stub {
        private final Context mContext;

        ConnectivityAppConnector(Context context) {
            mContext = context;
        }

        @Override
        public void makeNetworkMonitor(Network network, NetworkRequest defaultRequest,
                INetworkMonitorCallback cb) throws RemoteException {
            final NetworkMonitor nm = new NetworkMonitor(mContext, cb, network, defaultRequest);
            cb.onNetworkMonitorCreated(new NetworkMonitorImpl(nm));
        }

        @Override
        public void makeIpClient(String ifName, IIpClientCallbacks callbacks)
                throws RemoteException {
            final IpClient ipClient = new IpClient(mContext, ifName, callbacks);
            callbacks.onIpClientCreated(ipClient.makeConnector());
        }

        @Override
        public void makeDhcpServer(String ifName, DhcpServingParams params, IDhcpServerCallbacks cb)
                throws RemoteException {
            final HandlerThread thread = new HandlerThread(
                    DhcpServer.class.getSimpleName() + "." + ifName);
            thread.start();
            // TODO: different log !
            final DhcpServer server = new DhcpServer(thread.getLooper(), ifName, params,
                    new SharedLog("DHCP"));
            cb.onDhcpServerCreated(new DhcpServerImpl(server));
        }
    }

    private static class NetworkMonitorImpl extends INetworkMonitor.Stub {
        private final NetworkMonitor mNm;

        NetworkMonitorImpl(NetworkMonitor nm) {
            mNm = nm;
        }

        @Override
        public void start() {
            mNm.start();
        }

        @Override
        public void launchCaptivePortalApp() {
            mNm.launchCaptivePortalApp();
        }

        @Override
        public void forceReevaluation(int uid) {
            mNm.forceReevaluation(uid);
        }

        @Override
        public void notifyPrivateDnsChanged(PrivateDnsConfig config) {
            mNm.notifyPrivateDnsSettingsChanged(config);
        }
    }

    private static class DhcpServerImpl extends IDhcpServer.Stub {
        private final DhcpServer mServer;

        private DhcpServerImpl(DhcpServer server) {
            mServer = server;
        }

        @Override
        public void start() throws RemoteException {
            mServer.start();
        }

        @Override
        public void updateParams(DhcpServingParams params) throws RemoteException {
            mServer.updateParams(params);
        }

        @Override
        public void stop() throws RemoteException {
            mServer.stop();
        }
    }
}
