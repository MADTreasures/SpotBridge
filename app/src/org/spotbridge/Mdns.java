package org.spotbridge;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;

/**
 * Announces the device as a Spotify Connect speaker in the local network, so the Spotify app
 * on a phone or computer in the same Wi-Fi can hand over the login. Local network only.
 */
final class Mdns {
    private final Context context;
    private final Core core;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private JmDNS jmdns;
    private WifiManager.MulticastLock lock;

    Mdns(Context context, Core core) {
        this.context = context;
        this.core = core;
    }

    void start(final String name, final int port, final String deviceId) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                close();
                try {
                    WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                    if (wifi != null) {
                        lock = wifi.createMulticastLock("spotbridge");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                    }
                    InetAddress address = localAddress(wifi);
                    if (address == null) {
                        core.addLog("W Kein WLAN: Anmeldung über die Spotify-App im gleichen Netz nicht möglich");
                        return;
                    }
                    String host = "spotbridge-" + deviceId.substring(0, 6);
                    jmdns = JmDNS.create(address, host);
                    HashMap<String, String> txt = new HashMap<String, String>();
                    txt.put("VERSION", "1.0");
                    txt.put("CPath", "/");
                    jmdns.registerService(ServiceInfo.create("_spotify-connect._tcp.local.", name,
                            port, 0, 0, txt));
                    core.addLog("I Im WLAN sichtbar als \"" + name + "\" (" + address.getHostAddress()
                            + ":" + port + ")");
                } catch (Throwable t) {
                    core.addLog("W WLAN-Erkennung: " + t);
                    close();
                }
            }
        });
    }

    void stop() {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                close();
            }
        });
    }

    private void close() {
        if (jmdns != null) {
            try {
                jmdns.unregisterAllServices();
                jmdns.close();
            } catch (Throwable ignored) {
            }
            jmdns = null;
        }
        if (lock != null) {
            try {
                lock.release();
            } catch (Throwable ignored) {
            }
            lock = null;
        }
    }

    private static InetAddress localAddress(WifiManager wifi) {
        try {
            if (wifi != null && wifi.getConnectionInfo() != null) {
                int ip = wifi.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return InetAddress.getByAddress(new byte[] {(byte) ip, (byte) (ip >> 8),
                            (byte) (ip >> 16), (byte) (ip >> 24)});
                }
            }
            // Ethernet adapters, tethering and the like.
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (nif.isLoopback() || !nif.isUp()) {
                    continue;
                }
                Enumeration<InetAddress> addresses = nif.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        return address;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
