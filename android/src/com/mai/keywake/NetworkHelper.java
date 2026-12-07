package com.mai.keywake;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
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
}
