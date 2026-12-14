package com.vrcam.osvplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scan LAN for TCP/445 SMB hosts.
 * Pico often has VPN (tun0) as default — bind to Wi‑Fi and scan Wi‑Fi /24.
 * Slow NAS devices need longer connect timeout and lower parallelism.
 */
public final class SmbDiscovery {
    private static final String TAG = "OsvSmbScan";
    private static final int SMB_PORT = 445;
    private static final int CONNECT_MS = 280;
    private static final int THREADS = 48;

    public interface Progress {
        void onProgress(int done, int total, String foundHost);
    }

    public static final class LanInfo {
        public final String selfIp;
        public final String prefix;
        public final Network bindNetwork;

        LanInfo(String selfIp, String prefix, Network bindNetwork) {
            this.selfIp = selfIp;
            this.prefix = prefix;
            this.bindNetwork = bindNetwork;
        }
    }

    private SmbDiscovery() {}

    public static List<LanInfo> resolveLanTargets(Context context) {
        List<LanInfo> out = new ArrayList<>();
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network wifiNet = findWifiOrEthernet(cm);

        if (cm != null && wifiNet != null) {
            LinkProperties lp = cm.getLinkProperties(wifiNet);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    String prefix = prefixForScan(ip, la.getPrefixLength());
                    if (prefix != null) {
                        out.add(new LanInfo(ip, prefix, wifiNet));
                        Log.i(TAG, "wifi target self=" + ip + "/" + la.getPrefixLength() + " scan=" + prefix + "*");
                    }
                }
            }
        }

        if (out.isEmpty()) {
            try {
                Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                while (en != null && en.hasMoreElements()) {
                    NetworkInterface nif = en.nextElement();
                    if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                    String ifName = nif.getName() != null ? nif.getName().toLowerCase(Locale.US) : "";
                    if (isVpnInterface(ifName)) continue;
                    for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        InetAddress a = ia.getAddress();
                        if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                        String ip = a.getHostAddress();
                        String prefix = prefixForScan(ip, ia.getNetworkPrefixLength());
                        if (prefix != null) {
                            out.add(new LanInfo(ip, prefix, wifiNet));
                            Log.i(TAG, "nic " + ifName + " self=" + ip + " scan=" + prefix + "*");
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "enumerate NICs: " + e.getMessage());
            }
        }

        Set<String> seen = new LinkedHashSet<>();
        List<LanInfo> unique = new ArrayList<>();
        for (LanInfo li : out) {
            if (seen.add(li.prefix)) unique.add(li);
        }
        return unique;
    }

    private static boolean isVpnInterface(String ifName) {
        return ifName.startsWith("tun")
                || ifName.startsWith("ppp")
                || ifName.startsWith("tap")
                || ifName.contains("vpn")
                || ifName.startsWith("rmnet");
    }

    private static Network findWifiOrEthernet(ConnectivityManager cm) {
        if (cm == null) return null;
        try {
            Network best = null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null) continue;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    continue;
                }
                best = n;
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return n;
                }
            }
            return best;
        } catch (Exception e) {
            Log.w(TAG, "findWifi: " + e.getMessage());
        }
        return null;
    }

    private static String prefixForScan(String ipv4, int prefixLen) {
        if (ipv4 == null) return null;
        String[] parts = ipv4.split("\\.");
        if (parts.length != 4) return null;
        if (prefixLen >= 16) {
            return parts[0] + "." + parts[1] + "." + parts[2] + ".";
        }
        return null;
    }

    /** Hosts remembered from saved credentials / last host. */
    public static List<String> rememberedHosts(SharedPreferences sp) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (sp == null) return new ArrayList<>();
        String last = sp.getString("smb_last_host", "");
        if (last != null && !last.isEmpty()) set.add(last.trim());
        Map<String, ?> all = sp.getAll();
        if (all != null) {
            for (String k : all.keySet()) {
                // smb_cred_192.168.3.46_user (sanitize keeps dots)
                if (k != null && k.startsWith("smb_cred_") && k.endsWith("_user")) {
                    String mid = k.substring("smb_cred_".length(), k.length() - "_user".length());
                    if (mid.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
                        set.add(mid);
                    } else if (mid.matches("\\d+\\.\\d+\\.\\d+\\.\\d+_\\d{1,5}")) {
                        // sanitize() turns the ":" of "ip:port" into "_".
                        set.add(mid.replaceFirst("_(\\d{1,5})$", ":$1"));
                    }
                }
            }
        }
        return new ArrayList<>(set);
    }

    /**
     * TCP port of {@code host} open with the same Wi‑Fi bind path as {@link #scan}.
     * {@code host} may be "ip:port" from a manual add; otherwise SMB_PORT (445).
     * Slightly longer timeout than a full LAN sweep so slow NAS still count.
     */
    public static boolean isSmbOpen(Context context, String host) {
        return isSmbOpen(context, host, 600);
    }

    public static boolean isSmbOpen(Context context, String host, int timeoutMs) {
        if (host == null || host.isEmpty()) return false;
        SmbNetwork.HostPort hp = SmbNetwork.parseHostPort(host);
        if (hp.address.isEmpty()) return false;
        SmbNetwork.bindProcessToWifi(context);
        Network net = SmbNetwork.wifiNetwork();
        InetAddress local = SmbNetwork.wifiIpv4();
        String localIp = local != null ? local.getHostAddress() : null;
        int ms = Math.max(200, timeoutMs);
        if (localIp != null && tryOpen(null, localIp, hp.address, hp.port, ms)) return true;
        if (net != null && tryOpen(net, null, hp.address, hp.port, ms)) return true;
        return false;
    }

    /**
     * Among {@code candidates}, keep only hosts with SMB port open.
     * Already-known online hosts in {@code alreadyOnline} are kept without a second probe.
     */
    public static List<String> filterOnline(Context context, List<String> candidates, Set<String> alreadyOnline) {
        List<String> out = new ArrayList<>();
        if (candidates == null) return out;
        Set<String> seen = new LinkedHashSet<>();
        List<String> needProbe = new ArrayList<>();
        for (String h : candidates) {
            if (h == null || h.isEmpty()) continue;
            String host = h.trim();
            if (!seen.add(host)) continue;
            if (alreadyOnline != null && alreadyOnline.contains(host)) {
                out.add(host);
            } else {
                needProbe.add(host);
            }
        }
        if (needProbe.isEmpty()) return out;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(8, needProbe.size()));
        List<Future<String>> futs = new ArrayList<>();
        for (String h : needProbe) {
            futs.add(pool.submit(() -> isSmbOpen(context, h) ? h : null));
        }
        for (Future<String> f : futs) {
            try {
                String h = f.get(8, TimeUnit.SECONDS);
                if (h != null) out.add(h);
            } catch (Exception e) {
                Log.w(TAG, "remembered host probe: " + e.getMessage());
            }
        }
        pool.shutdownNow();
        return out;
    }

    public static List<String> scan(Context context, Progress progress) {
        List<LanInfo> targets = resolveLanTargets(context);
        List<String> found = Collections.synchronizedList(new ArrayList<>());
        if (targets.isEmpty()) {
            Log.w(TAG, "no LAN targets (VPN-only?)");
            return found;
        }

        Set<String> selfIps = new LinkedHashSet<>();
        Set<String> hosts = new LinkedHashSet<>();
        Network bindNet = null;
        for (LanInfo li : targets) {
            selfIps.add(li.selfIp);
            if (li.bindNetwork != null) bindNet = li.bindNetwork;
            for (int i = 1; i <= 254; i++) {
                String h = li.prefix + i;
                if (!selfIps.contains(h)) hosts.add(h);
            }
        }

        // Ensure Wi‑Fi bind + local IPv4 are fresh (Clash TUN may be default route)
        SmbNetwork.bindProcessToWifi(context);
        if (bindNet == null) bindNet = SmbNetwork.wifiNetwork();
        String selfIp = targets.get(0).selfIp;
        InetAddress local = SmbNetwork.wifiIpv4();
        if (local != null) selfIp = local.getHostAddress();

        final Network network = bindNet;
        final String localIp = selfIp;

        // Pick ONE working bypass (both would 2× every closed IP and feel very slow)
        String gateway = targets.get(0).prefix + "1";
        boolean netOk = network != null && routeWorks(network, null, gateway);
        boolean localOk = localIp != null && routeWorks(null, localIp, gateway);
        final Network useNet;
        final String useLocal;
        if (localOk) {
            // Local-IP bind is the reliable Clash bypass; use it alone when available
            useNet = null;
            useLocal = localIp;
        } else if (netOk) {
            useNet = network;
            useLocal = null;
        } else {
            useNet = network;
            useLocal = localIp;
            Log.w(TAG, "LAN route unclear; fallback net+local");
        }
        Log.i(TAG, "lan route gateway=" + gateway + " mode="
                + (useLocal != null && useNet == null ? "localBind"
                : (useNet != null && useLocal == null ? "netBind" : "both"))
                + " localIp=" + localIp);

        final List<String> hostList = new ArrayList<>(hosts);
        final int total = hostList.size();
        Log.i(TAG, "scanning " + total + " hosts, threads=" + THREADS
                + " timeout=" + CONNECT_MS + "ms");

        probeAll(hostList, useNet, useLocal, CONNECT_MS, found, progress, total);

        List<String> out = new ArrayList<>(found);
        Collections.sort(out, (a, b) -> {
            try {
                return Integer.compare(lastOctet(a), lastOctet(b));
            } catch (Exception e) {
                return a.compareTo(b);
            }
        });
        Log.i(TAG, "scan done, found=" + out.size() + " " + out);
        return out;
    }

    private static void probeAll(List<String> hostList, Network network, String localIp, int timeoutMs,
                                 List<String> found, Progress progress, int totalProgress) {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        AtomicInteger done = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>(hostList.size());
        for (String host : hostList) {
            futures.add(pool.submit(() -> {
                if (tryOpen(network, localIp, host, SMB_PORT, timeoutMs) && !found.contains(host)) {
                    found.add(host);
                    Log.i(TAG, "smb host " + host);
                    if (progress != null) {
                        progress.onProgress(done.get(), totalProgress, host);
                    }
                }
                int d = done.incrementAndGet();
                if (progress != null && d % 32 == 0) {
                    progress.onProgress(d, totalProgress, null);
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get(60, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
    }

    private static int lastOctet(String host) {
        int i = host.lastIndexOf('.');
        return Integer.parseInt(host.substring(i + 1));
    }

    /** open or connection-refused => packets reach LAN; timeout => Clash blackhole. */
    private static boolean routeWorks(Network network, String localIp, String host) {
        Socket s = new Socket();
        try {
            if (network != null) {
                network.bindSocket(s);
            } else if (localIp != null) {
                s.bind(new InetSocketAddress(InetAddress.getByName(localIp), 0));
            } else {
                return false;
            }
            s.connect(new InetSocketAddress(host, 80), 250);
            return true;
        } catch (java.net.ConnectException e) {
            return true;
        } catch (Exception e) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            s = new Socket();
            try {
                if (network != null) {
                    network.bindSocket(s);
                } else if (localIp != null) {
                    s.bind(new InetSocketAddress(InetAddress.getByName(localIp), 0));
                }
                s.connect(new InetSocketAddress(host, SMB_PORT), 250);
                return true;
            } catch (java.net.ConnectException e2) {
                return true;
            } catch (Exception e2) {
                return false;
            } finally {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean tryOpen(Network network, String localIp, String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            if (network != null) {
                network.bindSocket(s);
            } else if (localIp != null) {
                s.bind(new InetSocketAddress(InetAddress.getByName(localIp), 0));
            } else {
                return false;
            }
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
