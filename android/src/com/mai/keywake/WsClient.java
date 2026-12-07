package com.mai.keywake;

import android.util.Base64;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.net.SocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极限低延迟纯原生 RFC 6455 WebSocket 客户端：
 * - TCP_NODELAY + 512KB 发送缓冲
 * - 单次整包 write() 系统调用直发，消除 Nagle/拆包抖动与频繁缓冲刷新延迟
 */
public final class WsClient {

    public interface Listener {
        void onTextMessage(String text);
        void onClosed(String reason);
    }

    private final String host;
    private final int port;
    private final String path;
    private final boolean useTls;
    private final SocketFactory socketFactory;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();

    private Socket socket;
    private OutputStream rawOut;
    private byte[] frameScratch = new byte[512 * 1024];
    private volatile boolean connected;
    private boolean maskOutgoing = true;

    public WsClient(String host, int port, String path, boolean useTls, Listener listener) {
        this(host, port, path, useTls, null, listener);
    }

    public WsClient(String host, int port, String path, boolean useTls, SocketFactory sf, Listener listener) {
        this.host = host;
        this.port = port;
        this.path = path;
        this.useTls = useTls;
        this.socketFactory = sf;
        this.listener = listener;
    }

    /**
     * 反向出站内网接入：在平板临时 ServerSocket 上等待 Windows 主动出站拨号连入，
     * 校验鉴权 Token 并完成 RFC 6455 101 握手，100% 穿透 Windows 公用网络入站防火墙！
     */
    public static WsClient acceptReverse(ServerSocket srv, String expectedToken, int timeoutMs, Listener listener) throws IOException {
        srv.setSoTimeout(timeoutMs);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            int rem = (int) Math.max(200L, deadline - System.currentTimeMillis());
            srv.setSoTimeout(rem);
            Socket sock = srv.accept();
            try {
                sock.setTcpNoDelay(true);
                sock.setSendBufferSize(512 * 1024);
                sock.setReceiveBufferSize(64 * 1024);
                sock.setSoTimeout(3000);
                DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 16384));
                OutputStream out = sock.getOutputStream();

                String reqLine = readHttpLine(in);
                if (reqLine == null || !reqLine.startsWith("GET ")) {
                    sock.close();
                    continue;
                }
                if (expectedToken != null && !expectedToken.isEmpty() && !reqLine.contains("token=" + expectedToken)) {
                    out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    sock.close();
                    continue;
                }
                String wsKey = "";
                String line;
                while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
                    if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                        wsKey = line.substring(line.indexOf(':') + 1).trim();
                    }
                }
                if (wsKey.isEmpty()) {
                    sock.close();
                    continue;
                }
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                byte[] digest = sha1.digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
                String accept = Base64.encodeToString(digest, Base64.NO_WRAP);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                sock.setSoTimeout(0);

                String peerIp = sock.getInetAddress() != null ? sock.getInetAddress().getHostAddress() : "reverse-pc";
                WsClient client = new WsClient(peerIp, sock.getPort(), "/ws/reverse", false, null, listener);
                client.socket = sock;
                client.rawOut = out;
                client.maskOutgoing = false; // 反向接入时平板扮演 WS 服务端，发送非掩码帧
                client.connected = true;
                Log.i("KeyWake", "Reverse WS accepted from PC: " + peerIp + ":" + sock.getPort());
                new Thread(() -> client.readLoop(in), "KeyWake-RevWsReader").start();
                return client;
            } catch (Exception e) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
        throw new IOException("reverse accept timeout");
    }

    public void connect(int timeoutMs) throws IOException {
        if (useTls) {
            Socket plain = new Socket();
            plain.setTcpNoDelay(true);
            // 跨网公网反代使用 64KB 小缓冲，防止数百 KB 视频积压把心跳堵死
            plain.setSendBufferSize(64 * 1024);
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) sf.createSocket(plain, host, port, true);
            ssl.setTcpNoDelay(true);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = (socketFactory != null) ? socketFactory.createSocket() : new Socket();
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(512 * 1024);
            socket.setReceiveBufferSize(64 * 1024);
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
        }
        rawOut = socket.getOutputStream();
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16384));

        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

        String hostHeader = (useTls && port == 443) ? host : (host + ":" + port);
        String scheme = useTls ? "https" : "http";
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "User-Agent: KeyWake/0.6\r\n"
                + "Origin: " + scheme + "://" + hostHeader + "\r\n"
                + "Pragma: no-cache\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        rawOut.write(req.getBytes(StandardCharsets.US_ASCII));
        rawOut.flush();

        String statusLine = readHttpLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            Log.e("KeyWake", "WS handshake rejected [" + host + ":" + port + "] -> " + statusLine);
            close("handshake failed: " + statusLine);
            throw new IOException("WebSocket handshake rejected (" + host + "): " + statusLine);
        }
        Log.i("KeyWake", "WS connected [" + (useTls ? "WSS" : "WS") + "://" + host + ":" + port + "]");
        String line;
        while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
            // 跳过响应头
        }
        connected = true;
        new Thread(() -> readLoop(in), "KeyWake-WsReader").start();
    }

    private void readLoop(DataInputStream in) {
        try {
            while (connected) {
                int b0 = in.read();
                int b1 = in.read();
                if (b0 < 0 || b1 < 0) break;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if (len > 4 * 1024 * 1024) break;
                byte[] maskKey = null;
                if (masked) {
                    maskKey = new byte[4];
                    in.readFully(maskKey);
                }
                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    in.readFully(payload);
                    if (masked && maskKey != null) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= maskKey[i & 3];
                        }
                    }
                }

                if (opcode == 0x8) {
                    break;
                } else if (opcode == 0x9) {
                    sendFrame(0xA, payload, 0, payload.length);
                } else if (opcode == 0x1 && listener != null) {
                    listener.onTextMessage(new String(payload, StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) {
        } finally {
            close("remote closed");
        }
    }

    public boolean isConnected() {
        return connected;
    }

    public void sendBinary(byte[] data, int off, int len) throws IOException {
        sendFrame(0x2, data, off, len);
    }

    public void sendText(String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        sendFrame(0x1, bytes, 0, bytes.length);
    }

    private void sendFrame(int opcode, byte[] data, int off, int len) throws IOException {
        if (!connected) throw new IOException("not connected");
        synchronized (writeLock) {
            if (!connected) throw new IOException("not connected");
            int maskBytes = maskOutgoing ? 4 : 0;
            int maskFlag = maskOutgoing ? 0x80 : 0x00;
            int hdrLen = (len < 126 ? 2 : (len <= 65535 ? 4 : 10)) + maskBytes;
            int total = hdrLen + len;
            if (frameScratch.length < total) {
                frameScratch = new byte[total + 131072];
            }
            int p = 0;
            frameScratch[p++] = (byte) (0x80 | (opcode & 0x0F));
            if (len < 126) {
                frameScratch[p++] = (byte) (maskFlag | len);
            } else if (len <= 65535) {
                frameScratch[p++] = (byte) (maskFlag | 126);
                frameScratch[p++] = (byte) ((len >>> 8) & 0xFF);
                frameScratch[p++] = (byte) (len & 0xFF);
            } else {
                frameScratch[p++] = (byte) (maskFlag | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) {
                    frameScratch[p++] = (byte) ((l >>> (8 * i)) & 0xFF);
                }
            }
            if (maskOutgoing) {
                // 零掩码快速路径
                frameScratch[p++] = 0;
                frameScratch[p++] = 0;
                frameScratch[p++] = 0;
                frameScratch[p++] = 0;
            }
            if (len > 0) {
                System.arraycopy(data, off, frameScratch, p, len);
            }
            // 单次系统调用直发整个帧，零拆包延迟
            rawOut.write(frameScratch, 0, total);
        }
    }

    public void close(String reason) {
        boolean was = connected;
        connected = false;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        if (was && listener != null) {
            listener.onClosed(reason);
        }
    }

    private static String readHttpLine(DataInputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return bos.size() == 0 ? null : bos.toString("ISO-8859-1");
            if (b == '\n') {
                byte[] arr = bos.toByteArray();
                int n = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, n, StandardCharsets.ISO_8859_1);
            }
            bos.write(b);
            prev = b;
        }
    }
}
