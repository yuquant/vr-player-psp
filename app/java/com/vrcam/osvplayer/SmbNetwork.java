package com.vrcam.osvplayer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.SocketFactory;

/**
 * Bypass Clash/VPN TUN so LAN SMB stays on Wi‑Fi.
 * Prefer Network.bindSocket (NOT_VPN Wi‑Fi); fall back to binding the local
 * wlan IPv4 so the kernel uses the 192.168.x/24 on-link route.
 */
public final class SmbNetwork {
    private static final String TAG = "OsvSmbNet";

    private static final AtomicReference<Network> WIFI = new AtomicReference<>();
    private static final AtomicReference<InetAddress> WIFI_IPV4 = new AtomicReference<>();
    private static ConnectivityManager.NetworkCallback sKeepWifiCb;
    private static volatile boolean sBindOk;
    private static volatile String sLastError;

    private SmbNetwork() {}

    public static boolean isBindOk() {
        return sBindOk;
    }

    public static String lastError() {
        return sLastError;
    }

    public static InetAddress wifiIpv4() {
        return WIFI_IPV4.get();
    }

    public static Network wifiNetwork() {
        return WIFI.get();
    }

    /** Refresh Wi‑Fi Network + IPv4, bind process, keep a strong NetworkRequest. */
    public static void bindProcessToWifi(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            sBindOk = false;
            sLastError = "no ConnectivityManager";
            return;
        }
        refreshWifi(cm);
        keepWifiRequest(cm);
        Network wifi = WIFI.get();
        try {
            boolean ok = cm.bindProcessToNetwork(wifi);
            sBindOk = ok && wifi != null;
            sLastError = sBindOk ? null : "bindProcessToNetwork failed (Clash 可能开启了「禁止绕过 VPN」)";
            Log.i(TAG, "bindProcessToNetwork wifi=" + (wifi != null)
                    + " ipv4=" + WIFI_IPV4.get() + " ok=" + ok);
        } catch (Exception e) {
            sBindOk = false;
            sLastError = e.getMessage();
            Log.w(TAG, "bind failed: " + e.getMessage());
        }
    }

    public static void clearProcessBind(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        try {
            cm.bindProcessToNetwork(null);
            Log.i(TAG, "cleared process network bind");
        } catch (Exception e) {
            Log.w(TAG, "clear bind: " + e.getMessage());
        }
    }

    private static void refreshWifi(ConnectivityManager cm) {
        Network best = null;
        InetAddress bestIp = null;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null) continue;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    continue;
                }
                InetAddress ip = firstIpv4(cm, n);
                best = n;
                bestIp = ip;
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "refreshWifi: " + e.getMessage());
        }
        WIFI.set(best);
        WIFI_IPV4.set(bestIp);
    }

    private static InetAddress firstIpv4(ConnectivityManager cm, Network n) {
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) return null;
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                return a;
            }
        }
        return null;
    }

    private static synchronized void keepWifiRequest(ConnectivityManager cm) {
        if (sKeepWifiCb != null) return;
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            sKeepWifiCb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    WIFI.set(network);
                    ConnectivityManager c = cm;
                    InetAddress ip = firstIpv4(c, network);
                    if (ip != null) WIFI_IPV4.set(ip);
                    Log.i(TAG, "wifi available " + network + " ip=" + ip);
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(WIFI.get())) {
                        WIFI.compareAndSet(network, null);
                        Log.w(TAG, "wifi lost");
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 26) {
                cm.requestNetwork(req, sKeepWifiCb, 5000);
            } else {
                cm.requestNetwork(req, sKeepWifiCb);
            }
        } catch (Exception e) {
            Log.w(TAG, "keepWifiRequest: " + e.getMessage());
        }
    }

    /**
     * Prepare socket to leave via Wi‑Fi, not Clash TUN.
     * @return true if a bypass method was applied
     */
    public static boolean prepareLanSocket(Socket socket) throws IOException {
        Network wifi = WIFI.get();
        if (wifi != null) {
            try {
                wifi.bindSocket(socket);
                return true;
            } catch (IOException e) {
                Log.w(TAG, "bindSocket: " + e.getMessage());
                sLastError = "bindSocket: " + e.getMessage();
            }
        }
        InetAddress local = WIFI_IPV4.get();
        if (local != null) {
            socket.bind(new InetSocketAddress(local, 0));
            return true;
        }
        return false;
    }

    /** True if host is reachable (open or RST). False on timeout / blackhole (typical Clash miss). */
    public static boolean probeReachable(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            prepareLanSocket(s);
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (ConnectException e) {
            return true; // active reject => routed correctly
        } catch (SocketTimeoutException e) {
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** SocketFactory for smbj so sessions also bypass Clash. */
    public static SocketFactory lanSocketFactory(int connectTimeoutMs) {
        return new SocketFactory() {
            @Override
            public Socket createSocket() throws IOException {
                Socket s = new Socket();
                tuneSocket(s);
                prepareLanSocket(s);
                return s;
            }

            @Override
            public Socket createSocket(String host, int port) throws IOException {
                Socket s = createSocket();
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return s;
            }

            @Override
            public Socket createSocket(InetAddress host, int port) throws IOException {
                Socket s = createSocket();
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return s;
            }

            @Override
            public Socket createSocket(String host, int port, InetAddress localAddr, int localPort)
                    throws IOException {
                Socket s = new Socket();
                tuneSocket(s);
                Network wifi = WIFI.get();
                if (wifi != null) {
                    try {
                        wifi.bindSocket(s);
                    } catch (IOException ignored) {
                    }
                }
                InetAddress bindIp = localAddr != null ? localAddr : WIFI_IPV4.get();
                if (bindIp != null) {
                    s.bind(new InetSocketAddress(bindIp, localPort));
                }
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return s;
            }

            @Override
            public Socket createSocket(InetAddress host, int port, InetAddress localAddr, int localPort)
                    throws IOException {
                return createSocket(host.getHostAddress(), port, localAddr, localPort);
            }

            private void tuneSocket(Socket s) {
                try {
                    s.setTcpNoDelay(true);
                    // Large windows help multi-credit SMB reads on Wi‑Fi
                    s.setReceiveBufferSize(4 * 1024 * 1024);
                    s.setSendBufferSize(1024 * 1024);
                    s.setKeepAlive(true);
                } catch (Exception e) {
                    Log.w(TAG, "tuneSocket: " + e.getMessage());
                }
            }
        };
    }
}
