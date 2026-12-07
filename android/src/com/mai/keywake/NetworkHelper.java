package com.mai.keywake;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import javax.net.SocketFactory;

/**
 * 物理 Wi-Fi 直连助手：
 * 当平板开启 VPN / 代理软件（如 Clash / V2Ray / ikuuu）时，系统默认会把 10.x.x.x 等校园网内网 IP
 * 误路由进 tun0 代理隧道导致直连失败。本类通过 ConnectivityManager 精准锁定物理 TRANSPORT_WIFI
 * 且非 TRANSPORT_VPN 的底层网卡，让局域网预检、WebSocket 投屏与文件上传 100% 绕开 VPN 直走 wlan0！
 */
public final class NetworkHelper {

    private NetworkHelper() {}

    public static Network findPhysicalWifiNetwork(Context ctx) {
        if (ctx == null) return null;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null) continue;
                boolean isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                boolean isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                if (isWifi && !isVpn) {
                    return net;
                }
            }
        } catch (Exception e) {
            Log.w("KeyWake", "findPhysicalWifiNetwork err: " + e.getMessage());
        }
        return null;
    }

    public static SocketFactory getLanSocketFactory(Context ctx) {
        Network wifi = findPhysicalWifiNetwork(ctx);
        return wifi != null ? wifi.getSocketFactory() : null;
    }

    public static Socket createLanSocket(Context ctx) throws IOException {
        Network wifi = findPhysicalWifiNetwork(ctx);
        if (wifi != null) {
            return wifi.getSocketFactory().createSocket();
        }
        return new Socket();
    }

    public static HttpURLConnection openLanHttp(Context ctx, String urlStr) throws IOException {
        URL url = new URL(urlStr);
        Network wifi = findPhysicalWifiNetwork(ctx);
        if (wifi != null) {
            return (HttpURLConnection) wifi.openConnection(url);
        }
        return (HttpURLConnection) url.openConnection();
    }

    /** 获取平板真实物理 Wi-Fi (wlan0) 的局域网 IPv4 列表，严格排除 VPN (tun0) 虚拟地址 */
    public static List<String> getLocalWifiIpv4List(Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            Network wifi = findPhysicalWifiNetwork(ctx);
            if (cm != null && wifi != null) {
                LinkProperties lp = cm.getLinkProperties(wifi);
                if (lp != null) {
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress addr = la.getAddress();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                            String ip = addr.getHostAddress();
                            if (ip != null && !out.contains(ip)) out.add(ip);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface ni = ifaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    String name = ni.getName().toLowerCase();
                    if (name.contains("tun") || name.contains("ppp") || name.contains("rmnet") || name.contains("dummy")) continue;
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                            String ip = addr.getHostAddress();
                            if (ip != null && !out.contains(ip)) out.add(ip);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
