package com.collabcommander.client;

import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferHeader;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.CoreUtils.Protocol.TcpCommand;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import javax.net.ssl.SSLContext;

/** Tầng mạng Client: WsClient (RFC 6455), TcpFileClient (64KB + SHA-256), UdpPresenceClient, LanDiscoveryClient. */
public final class NetworkClients {
    private NetworkClients() {}

    // ===== WsClient.java =====
    /**
     * Pure Java RFC 6455 WebSocket Client (masked client frames, async request/response,
     * and Pub/Sub push event listeners).
     */
    public static class WsClient {
        private final String host;
        private final int port;
        private final SSLContext sslContext;
        private Socket socket;
        private BufferedInputStream in;
        private BufferedOutputStream out;
        private final Object sendLock = new Object();
        private final AtomicBoolean connected = new AtomicBoolean(false);
        private final AtomicLong reqSeq = new AtomicLong(1);
        private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        private final CopyOnWriteArrayList<Consumer<Map<String, Object>>> eventListeners = new CopyOnWriteArrayList<>();
        private Runnable onDisconnect;
        private Thread readerThread;

        public WsClient(String host, int port) {
            this(host, port, null);
        }

        public WsClient(String host, int port, SSLContext sslContext) {
            this.host = host;
            this.port = port;
            this.sslContext = sslContext;
        }

        public String getHost() { return host; }
        public int getPort() { return port; }
        public boolean isConnected() { return connected.get() && socket != null && !socket.isClosed(); }

        public void addEventListener(Consumer<Map<String, Object>> listener) {
            eventListeners.add(listener);
        }

        public void removeEventListener(Consumer<Map<String, Object>> listener) {
            eventListeners.remove(listener);
        }

        public void setOnDisconnect(Runnable onDisconnect) {
            this.onDisconnect = onDisconnect;
        }

        public void connect() throws IOException {
            socket = sslContext != null
                    ? sslContext.getSocketFactory().createSocket()
                    : new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), 5000);
            in = new BufferedInputStream(socket.getInputStream());
            out = new BufferedOutputStream(socket.getOutputStream());

            byte[] keyBytes = new byte[16];
            new SecureRandom().nextBytes(keyBytes);
            String wsKey = Base64.getEncoder().encodeToString(keyBytes);
            String expectedAccept = Protocol.computeWsAccept(wsKey);

            String req = "GET /ws HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            // Read HTTP 101 response headers
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int p3 = 0, p2 = 0, p1 = 0;
            while (true) {
                int b = in.read();
                if (b == -1) throw new EOFException("Server closed connection during WS handshake");
                buf.write(b);
                if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
                p3 = p2; p2 = p1; p1 = b;
            }
            String resp = buf.toString(StandardCharsets.ISO_8859_1);
            if (!resp.contains("101") || !resp.contains(expectedAccept)) {
                socket.close();
                throw new IOException("WebSocket handshake rejected: " + resp.split("\r\n")[0]);
            }

            connected.set(true);
            readerThread = new Thread(this::readLoop, "ws-client-reader");
            readerThread.setDaemon(true);
            readerThread.start();
        }

        private void readLoop() {
            try {
                while (connected.get()) {
                    Protocol.WsFrame frame = Protocol.readWsFrame(in);
                    if (frame == null || frame.opcode() == 0x8) break;
                    if (frame.opcode() == 0x9) {
                        synchronized (sendLock) {
                            Protocol.writeWsFrame(out, 0xA, frame.payload().getBytes(StandardCharsets.UTF_8), true);
                        }
                        continue;
                    }
                    if (frame.opcode() == 0x1) {
                        Map<String, Object> msg = JsonUtil.parseObject(frame.payload());
                        String reqId = JsonUtil.getString(msg, "reqId", "");
                        if (!reqId.isEmpty()) {
                            CompletableFuture<Map<String, Object>> f = pending.remove(reqId);
                            if (f != null) {
                                f.complete(msg);
                                continue;
                            }
                        }
                        for (Consumer<Map<String, Object>> listener : eventListeners) {
                            try {
                                listener.accept(msg);
                            } catch (Exception ex) {
                                ex.printStackTrace();
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                connected.set(false);
                for (CompletableFuture<Map<String, Object>> f : pending.values()) {
                    f.completeExceptionally(new IOException("Mất kết nối tới Server."));
                }
                pending.clear();
                if (onDisconnect != null) onDisconnect.run();
            }
        }

        public CompletableFuture<Map<String, Object>> requestAsync(Map<String, Object> payload) {
            if (!isConnected()) {
                return CompletableFuture.failedFuture(new IOException("Chưa kết nối WebSocket tới Server."));
            }
            String reqId = "r" + reqSeq.getAndIncrement();
            Map<String, Object> copy = new LinkedHashMap<>(payload);
            copy.put("reqId", reqId);
            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            pending.put(reqId, future);
            try {
                sendRaw(JsonUtil.stringify(copy));
            } catch (IOException e) {
                pending.remove(reqId);
                future.completeExceptionally(e);
            }
            return future;
        }

        public Map<String, Object> request(Map<String, Object> payload, long timeoutMs) throws Exception {
            Map<String, Object> resp = requestAsync(payload).get(timeoutMs, TimeUnit.MILLISECONDS);
            if (Protocol.MSG_ERROR.equals(JsonUtil.getString(resp, "type", ""))) {
                throw new IOException(JsonUtil.getString(resp, "message", "Lỗi từ Server"));
            }
            return resp;
        }

        public void sendFireAndForget(Map<String, Object> payload) throws IOException {
            sendRaw(JsonUtil.stringify(payload));
        }

        private void sendRaw(String json) throws IOException {
            if (!isConnected()) throw new IOException("WebSocket đã đóng.");
            synchronized (sendLock) {
                Protocol.writeWsText(out, json, true);
            }
        }

        public void close() {
            if (connected.compareAndSet(true, false)) {
                try {
                    if (out != null) {
                        synchronized (sendLock) {
                            Protocol.writeWsFrame(out, 0x8, new byte[0], true);
                        }
                    }
                } catch (IOException ignored) {}
                try {
                    if (socket != null) socket.close();
                } catch (IOException ignored) {}
            }
        }
    }

    // ===== TcpFileClient.java =====
    /**
     * TCP File Transfer Client (CMP180 Bài 2, 5, 6):
     * Uses ObjectOutputStream/ObjectInputStream for Serializable headers + 64KB Buffered stream chunks + SHA-256 verification.
     */
    public static class TcpFileClient {
        private final String host;
        private final int port;
        private final SSLContext sslContext;

        public TcpFileClient(String host, int port) {
            this(host, port, null);
        }

        public TcpFileClient(String host, int port, SSLContext sslContext) {
            this.host = host;
            this.port = port;
            this.sslContext = sslContext;
        }

        public FileTransferResponse upload(String token, long workspaceId, Long parentDocId,
                                           Path localFile, LongConsumer progress) throws IOException, ClassNotFoundException {
            long size = Files.size(localFile);
            String sha = SecurityUtils.sha256File(localFile);
            String fileName = localFile.getFileName().toString();

            try (Socket socket = openSocket()) {
                ObjectOutputStream oos = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                oos.flush();
                ObjectInputStream ois = new ObjectInputStream(new BufferedInputStream(socket.getInputStream()));

                FileTransferHeader header = new FileTransferHeader(
                        TcpCommand.UPLOAD, token, workspaceId, parentDocId, 0, fileName, size, sha);
                oos.writeObject(header);
                oos.flush();

                FileTransferResponse ready = (FileTransferResponse) ois.readObject();
                if (!ready.ok()) {
                    return ready;
                }

                byte[] buf = new byte[Protocol.CHUNK_SIZE];
                long sent = 0;
                try (BufferedInputStream fis = new BufferedInputStream(Files.newInputStream(localFile))) {
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        oos.write(buf, 0, n);
                        sent += n;
                        if (progress != null) progress.accept(size == 0 ? 100 : (sent * 100L / size));
                    }
                    oos.flush();
                }

                return (FileTransferResponse) ois.readObject();
            }
        }

        public FileTransferResponse download(String token, long docId, Path localTarget,
                                             LongConsumer progress) throws IOException, ClassNotFoundException {
            try (Socket socket = openSocket()) {
                ObjectOutputStream oos = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                oos.flush();
                ObjectInputStream ois = new ObjectInputStream(new BufferedInputStream(socket.getInputStream()));

                oos.writeObject(new FileTransferHeader(TcpCommand.DOWNLOAD, token, 0, null, docId, "", 0, ""));
                oos.flush();

                FileTransferResponse resp = (FileTransferResponse) ois.readObject();
                if (!resp.ok()) {
                    return resp;
                }

                Files.createDirectories(localTarget.getParent());
                Path tmp = localTarget.resolveSibling(localTarget.getFileName() + ".part");
                long remaining = resp.fileSize();
                long received = 0;
                byte[] buf = new byte[Protocol.CHUNK_SIZE];
                try (BufferedOutputStream fos = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int n = ois.read(buf, 0, toRead);
                        if (n == -1) throw new EOFException("Download truncated");
                        fos.write(buf, 0, n);
                        remaining -= n;
                        received += n;
                        if (progress != null) progress.accept(resp.fileSize() == 0 ? 100 : (received * 100L / resp.fileSize()));
                    }
                }

                String actualSha = SecurityUtils.sha256File(tmp);
                if (!resp.checksumSha256().isBlank() && !resp.checksumSha256().equalsIgnoreCase(actualSha)) {
                    Files.deleteIfExists(tmp);
                    return new FileTransferResponse(false, "Lỗi toàn vẹn SHA-256 khi tải xuống!", docId, received, actualSha);
                }
                Files.move(tmp, localTarget, StandardCopyOption.REPLACE_EXISTING);
                return resp;
            }
        }

        private Socket openSocket() throws IOException {
            Socket s = sslContext != null
                    ? sslContext.getSocketFactory().createSocket()
                    : new Socket();
            s.setSoTimeout(30_000);
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), 5000);
            return s;
        }
    }

    // ===== UdpPresenceClient.java =====
    /**
     * UDP Presence & Live Cursor Client (CMP180 Bài 7).
     */
    public static class UdpPresenceClient {
        private final InetAddress serverAddress;
        private final int serverPort;
        private DatagramSocket socket;
        private volatile boolean running;
        private Consumer<Map<String, Object>> onCursor;

        public UdpPresenceClient(String host, int serverPort) throws UnknownHostException {
            this.serverAddress = InetAddress.getByName(host);
            this.serverPort = serverPort;
        }

        public void start(Consumer<Map<String, Object>> onCursor) throws SocketException {
            this.onCursor = onCursor;
            socket = new DatagramSocket();
            socket.setSoTimeout(2000);
            running = true;
            Thread t = new Thread(this::listenLoop, "udp-presence-client");
            t.setDaemon(true);
            t.start();
        }

        public void sendCursor(String username, long docId, int caretPos) {
            if (!running || socket == null || socket.isClosed()) return;
            try {
                byte[] data = JsonUtil.stringify(JsonUtil.obj(
                        "username", username,
                        "docId", docId,
                        "caret", caretPos
                )).getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(data, data.length, serverAddress, serverPort));
            } catch (IOException ignored) {}
        }

        private void listenLoop() {
            byte[] buf = new byte[1024];
            while (running) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    Map<String, Object> m = JsonUtil.parseObject(text);
                    if (onCursor != null) onCursor.accept(m);
                } catch (SocketTimeoutException ignored) {
                    // Normal timeout allows checking running flag cleanly
                } catch (IOException ignored) {
                    if (!running) break;
                } catch (Exception ignored) {}
            }
        }

        public void close() {
            running = false;
            if (socket != null) socket.close();
        }
    }

    // ===== LanDiscoveryClient.java =====
    /**
     * Multicast LAN Auto-Discovery Client (CMP180 Bài 8).
     * Listens on Class D group 239.255.10.10:9888 for CollabCommander Server announcements.
     */
    public static final class LanDiscoveryClient {

        public record DiscoveredServer(String host, String hostName, int wsPort, int tcpPort, int udpPort) {}

        private LanDiscoveryClient() {}

        public static DiscoveredServer discover(int timeoutMs) throws IOException {
            InetAddress group = InetAddress.getByName(Protocol.DEFAULT_MULTICAST_GROUP);
            try (MulticastSocket ms = new MulticastSocket(Protocol.DEFAULT_MULTICAST_PORT)) {
                ms.setSoTimeout(timeoutMs);
                SocketAddress groupAddr = new InetSocketAddress(group, Protocol.DEFAULT_MULTICAST_PORT);
                NetworkInterface nif = null;
                try {
                    nif = NetworkInterface.getByInetAddress(InetAddress.getLocalHost());
                } catch (Exception ignored) {}
                if (nif != null) {
                    ms.joinGroup(groupAddr, nif);
                } else {
                    ms.joinGroup(groupAddr, null);
                }

                try {
                    byte[] buf = new byte[1024];
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    ms.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    Map<String, Object> m = JsonUtil.parseObject(text);
                    if ("CollabCommander".equals(JsonUtil.getString(m, "service", ""))) {
                        return new DiscoveredServer(
                                JsonUtil.getString(m, "host", pkt.getAddress().getHostAddress()),
                                JsonUtil.getString(m, "hostName", ""),
                                JsonUtil.getInt(m, "wsPort", Protocol.DEFAULT_WS_PORT),
                                JsonUtil.getInt(m, "tcpPort", Protocol.DEFAULT_TCP_PORT),
                                JsonUtil.getInt(m, "udpPort", Protocol.DEFAULT_UDP_PORT)
                        );
                    }
                    throw new IOException("Không nhận được gói tin hợp lệ từ CollabCommander Server.");
                } finally {
                    try { ms.leaveGroup(groupAddr, nif); } catch (Exception ignored) {}
                }
            }
        }
    }
}
