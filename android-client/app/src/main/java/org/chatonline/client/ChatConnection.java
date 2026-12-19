package org.chatonline.client;

import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** One TLS session. A single writer preserves frame ordering; events arrive on the reader thread. */
final class ChatConnection implements AutoCloseable {
    interface Listener {
        void connected();
        void frame(JSONObject message);
        void disconnected(String reason);
    }

    private final Listener listener;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32));
    private final Socket raw = new Socket();
    private volatile SSLSocket socket;
    private boolean closed;

    ChatConnection(Listener listener) { this.listener = listener; }

    void connect(String host, int port) {
        writer.execute(() -> {
            try {
                raw.connect(new InetSocketAddress(host, port), 8000);
                raw.setSoTimeout(10000);
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket secure = (SSLSocket) factory.createSocket(raw, host, port, true);
                SSLParameters params = secure.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                secure.setSSLParameters(params);
                secure.startHandshake();
                secure.setSoTimeout(0);
                socket = secure;
                listener.connected();
                new Thread(() -> read(secure), "chat-reader").start();
            } catch (Exception e) {
                finish(connectionError(e));
            }
        });
    }

    private static String connectionError(Exception error) {
        if (error instanceof SocketTimeoutException) return "连接超时，请检查公网 IP、端口和防火墙";
        if (error instanceof ConnectException) return "端口不可达，请检查公网 IP、端口和云防火墙";
        if (error instanceof SSLHandshakeException) return "TLS 握手失败，请检查证书是否信任且 IP 在 SAN 中";
        if (error instanceof java.net.UnknownHostException) return "服务器地址无法解析";
        return "连接失败：" + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    void send(JSONObject frame) {
        byte[] line = (frame.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        if (line.length > 8192) throw new IllegalArgumentException("请求超过 8 KiB");
        try {
            writer.execute(() -> {
                try {
                    socket.getOutputStream().write(line);
                } catch (IOException e) {
                    finish("连接已中断");
                }
            });
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("发送队列已满或连接已关闭");
        }
    }

    private void read(SSLSocket secure) {
        try (BufferedInputStream input = new BufferedInputStream(secure.getInputStream())) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int ch; (ch = input.read()) != -1;) {
                if (ch == '\n') {
                    listener.frame(new JSONObject(line.toString("UTF-8")));
                    line.reset();
                } else {
                    if (line.size() >= 16384) throw new IOException("frame too large");
                    line.write(ch);
                }
            }
            throw new EOFException();
        } catch (Exception e) {
            finish("连接已断开");
        }
    }

    private synchronized void finish(String reason) {
        if (closed) return;
        closed = true;
        try { raw.close(); } catch (IOException ignored) { }
        writer.shutdownNow();
        listener.disconnected(reason);
    }

    void abort(String reason) { finish(reason); }

    @Override public void close() { finish("已断开"); }
}
