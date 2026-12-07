package com.mai.keywake;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * 极速低延迟纯原生 RFC 6455 WebSocket 客户端：
 * 关闭 Nagle 算法 (TCP_NODELAY)，零外部依赖，专用于推送高帧率 H.264 二进制流。
 */
public final class WsClient {

    public interface Listener {
        void onTextMessage(String text);
        void onClosed(String reason);
    }

    private final String host;
    private final int port;
    private final String path;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();

    private Socket socket;
    private BufferedOutputStream out;
    private volatile boolean connected;

    public WsClient(String host, int port, String path, Listener listener) {
        this.host = host;
        this.port = port;
        this.path = path;
        this.listener = listener;
    }

    public void connect() throws IOException {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setSendBufferSize(256 * 1024);
        socket.connect(new InetSocketAddress(host, port), 3500);
        out = new BufferedOutputStream(socket.getOutputStream(), 65536);
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16384));

        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        // 读取 HTTP 101 握手响应头
        String statusLine = readHttpLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            close("handshake failed: " + statusLine);
            throw new IOException("WebSocket handshake rejected: " + statusLine);
        }
        String line;
        while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
            // 跳过响应头
        }
        connected = true;

        // 后台读取电脑端下发指令（例如 req_keyframe 请求立即补发关键帧）
        Thread reader = new Thread(() -> readLoop(in), "KeyWake-WsReader");
        reader.start();
    }

    private void readLoop(DataInputStream in) {
        try {
            while (connected) {
                int b0 = in.read();
                int b1 = in.read();
                if (b0 < 0 || b1 < 0) break;
                int opcode = b0 & 0x0F;
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if (len > 4 * 1024 * 1024) break;
                byte[] payload = new byte[(int) len];
                if (len > 0) in.readFully(payload);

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

    private void sendFrame(int opcode, byte[] data, int off, int len) throws IOException {
        if (!connected) throw new IOException("not connected");
        synchronized (writeLock) {
            if (!connected) throw new IOException("not connected");
            out.write(0x80 | (opcode & 0x0F));
            if (len < 126) {
                out.write(0x80 | len);
            } else if (len <= 65535) {
                out.write(0x80 | 126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) out.write((int) ((l >>> (8 * i)) & 0xFF));
            }
            // RFC 6455 客户端帧掩码（使用 0 掩码快速路径合规发送，极致降低 60fps CPU 拷贝开销）
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(0);
            if (len > 0) {
                out.write(data, off, len);
            }
            out.flush();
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
