package com.collabcommander.server;

import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferHeader;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.common.OtEngine.TextOp;
import com.collabcommander.server.Services.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLContext;
import java.util.concurrent.atomic.AtomicBoolean;

/** 4 dịch vụ mạng Server: WebSocket (8080), TCP File (9090), UDP Presence (9876), Multicast Discovery (239.255.10.10:9888). */
public final class NetworkServers {
    private NetworkServers() {}

    // ===== ClientSession.java =====
    public static class ClientSession {
        private final String sessionId;
        private final Socket socket;
        private final OutputStream out;
        private final String clientIp;
        private final Object sendLock = new Object();
        private final Set<String> topics = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private volatile User user;
        private volatile String token;

        public ClientSession(String sessionId, Socket socket, OutputStream out) {
            this.sessionId = sessionId;
            this.socket = socket;
            this.out = out;
            this.clientIp = socket.getInetAddress().getHostAddress();
        }

        public String getSessionId() { return sessionId; }
        public String getClientIp() { return clientIp; }
        public User getUser() { return user; }
        public void setUser(User user) { this.user = user; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        public boolean isAuthenticated() { return user != null && token != null; }
        public boolean isClosed() { return closed.get() || socket.isClosed(); }

        public void addTopic(String topic) { topics.add(topic); }
        public void removeTopic(String topic) { topics.remove(topic); }
        public Set<String> getTopics() { return Collections.unmodifiableSet(topics); }

        public void sendJson(String json) {
            if (isClosed()) return;
            synchronized (sendLock) {
                try {
                    Protocol.writeWsText(out, json, false);
                } catch (IOException e) {
                    close();
                }
            }
        }

        public void sendPong(String payload) {
            if (isClosed()) return;
            synchronized (sendLock) {
                try {
                    Protocol.writeWsFrame(out, 0xA, payload.getBytes(java.nio.charset.StandardCharsets.UTF_8), false);
                } catch (IOException e) {
                    close();
                }
            }
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close();
                } catch (IOException ignored) {}
            }
        }
    }

    // ===== Rfc6455WebSocketServer.java =====
    /**
     * Pure Java RFC 6455 WebSocket Server built directly on java.net.ServerSocket.
     * Handles HTTP Upgrade handshake, masked client frames, Ping/Pong, Pub/Sub subscriptions,
     * OT editing, Version History & Rollback, Whiteboard sync, RBAC sharing, and folder events.
     */
    public static class Rfc6455WebSocketServer {
        private final int port;
        private final DataStore store;
        private final AuthService authService;
        private final RbacService rbacService;
        private final WorkspaceService workspaceService;
        private final VersionService versionService;
        private final DocumentSessionManager docManager;
        private final PubSubBroker broker;
        private final SSLContext sslContext;

        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final ConcurrentHashMap<Long, List<Map<String, Object>>> chatHistory = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> lastEditNotifyMs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Set<String>> onlineSessionsByUser = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> sessionStartById = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> userLoginStartMs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> totalActiveMsByUser = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, String> lastIpByUser = new ConcurrentHashMap<>();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        private void markUserOnline(User u, String sessionId, String ip) {
            if (u == null) return;
            long now = System.currentTimeMillis();
            lastIpByUser.put(u.userId(), ip);
            Set<String> set = onlineSessionsByUser.computeIfAbsent(u.userId(), k -> ConcurrentHashMap.newKeySet());
            boolean wasOffline = set.isEmpty();
            set.add(sessionId);
            if (wasOffline) userLoginStartMs.put(u.userId(), now);
            sessionStartById.put(u.userId(), userLoginStartMs.getOrDefault(u.userId(), now));
            broker.publishAll("admin:alerts", JsonUtil.stringify(JsonUtil.obj("type", "MEMBER_STATUS")));
        }

        private void markUserOffline(User u, String sessionId) {
            if (u == null) return;
            Set<String> set = onlineSessionsByUser.get(u.userId());
            if (set == null) return;
            set.remove(sessionId);
            if (set.isEmpty()) {
                Long start = userLoginStartMs.remove(u.userId());
                if (start != null) {
                    long delta = Math.max(0, System.currentTimeMillis() - start);
                    totalActiveMsByUser.merge(u.userId(), delta, Long::sum);
                }
                broker.publishAll("admin:alerts", JsonUtil.stringify(JsonUtil.obj("type", "MEMBER_STATUS")));
            }
        }

        private List<Map<String, Object>> getOrLoadChatHistory(long docId) {
            return chatHistory.computeIfAbsent(docId, id -> {
                List<Map<String, Object>> list = Collections.synchronizedList(new ArrayList<>());
                List<AuditLog> recent = store.listRecentAuditLogs(400);
                // recent is newest-first; iterate backwards for chronological order
                for (int i = recent.size() - 1; i >= 0; i--) {
                    AuditLog a = recent.get(i);
                    if (Objects.equals(a.docId(), id) && "CHAT_MSG".equals(a.actionCode())) {
                        String uname = a.userId() == null ? "system"
                                : store.findUserById(a.userId()).map(User::username).orElse("?");
                        String t = a.createdAt() != null && a.createdAt().length() >= 16
                                ? a.createdAt().substring(11, 16) : "";
                        list.add(JsonUtil.obj(
                                "type", Protocol.MSG_CHAT_MSG,
                                "topic", "doc:" + id,
                                "docId", id,
                                "username", uname,
                                "color", Protocol.userColor(uname),
                                "text", a.detailMessage(),
                                "time", t
                        ));
                    }
                }
                return list;
            });
        }

        public Rfc6455WebSocketServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                      WorkspaceService workspaceService, VersionService versionService,
                                      DocumentSessionManager docManager, PubSubBroker broker) {
            this(port, store, authService, rbacService, workspaceService, versionService, docManager, broker, null);
        }

        public Rfc6455WebSocketServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                      WorkspaceService workspaceService, VersionService versionService,
                                      DocumentSessionManager docManager, PubSubBroker broker, SSLContext sslContext) {
            this.port = port;
            this.store = store;
            this.authService = authService;
            this.rbacService = rbacService;
            this.workspaceService = workspaceService;
            this.versionService = versionService;
            this.docManager = docManager;
            this.broker = broker;
            this.sslContext = sslContext;
        }

        public void start() throws IOException {
            serverSocket = sslContext != null
                    ? sslContext.getServerSocketFactory().createServerSocket()
                    : new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            running = true;
            pool.submit(() -> {
                while (running) {
                    try {
                        Socket socket = serverSocket.accept();
                        socket.setTcpNoDelay(true);
                        pool.submit(() -> handleConnection(socket));
                    } catch (IOException e) {
                        if (running) System.err.println("[WS] Accept error: " + e.getMessage());
                    }
                }
            });
            String scheme = sslContext != null ? "wss" : "ws";
            System.out.println("[WS] RFC 6455 WebSocket Server listening on " + scheme + "://0.0.0.0:" + getLocalPort());
        }

        public int getLocalPort() {
            return serverSocket == null ? port : serverSocket.getLocalPort();
        }

        public void stop() {
            running = false;
            try {
                if (serverSocket != null) serverSocket.close();
            } catch (IOException ignored) {}
            pool.shutdownNow();
        }

        private void handleConnection(Socket socket) {
            ClientSession session = null;
            try {
                BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());

                String wsKey = performHandshake(in, out);
                if (wsKey == null) {
                    socket.close();
                    return;
                }

                session = new ClientSession(UUID.randomUUID().toString(), socket, out);
                while (running && !session.isClosed()) {
                    Protocol.WsFrame frame = Protocol.readWsFrame(in);
                    if (frame == null) break;
                    if (frame.opcode() == 0x8) break; // Close
                    if (frame.opcode() == 0x9) {       // Ping -> Pong
                        session.sendPong(frame.payload());
                        continue;
                    }
                    if (frame.opcode() == 0x1) {       // Text JSON message
                        dispatchMessage(session, frame.payload());
                    }
                }
            } catch (IOException ignored) {
                // Client disconnected cleanly or reset socket
            } finally {
                if (session != null) {
                    Set<String> joinedTopics = new HashSet<>(session.getTopics());
                    broker.unsubscribeAll(session);
                    for (String t : joinedTopics) {
                        if (t.startsWith("doc:") || t.startsWith("wb:")) {
                            broker.publishAll(t, JsonUtil.stringify(JsonUtil.obj(
                                    "type", Protocol.MSG_PRESENCE_LIST,
                                    "topic", t,
                                    "users", broker.getActiveUsernames(t)
                            )));
                        }
                    }
                    if (session.getUser() != null) {
                        markUserOffline(session.getUser(), session.getSessionId());
                    }
                    session.close();
                }
            }
        }

        private String performHandshake(InputStream in, OutputStream out) throws IOException {
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0;
            while (true) {
                int b = in.read();
                if (b == -1) return null;
                headerBuf.write(b);
                if (headerBuf.size() > 16384) return null;
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
                prev3 = prev2;
                prev2 = prev1;
                prev1 = b;
            }
            String headers = headerBuf.toString(StandardCharsets.ISO_8859_1);
            String wsKey = null;
            for (String line : headers.split("\r\n")) {
                if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                    wsKey = line.substring(line.indexOf(':') + 1).trim();
                    break;
                }
            }
            if (wsKey == null || wsKey.isEmpty()) {
                String resp = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return null;
            }
            String accept = Protocol.computeWsAccept(wsKey);
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return wsKey;
        }

        private void dispatchMessage(ClientSession session, String jsonText) {
            String reqId = "";
            try {
                Map<String, Object> msg = JsonUtil.parseObject(jsonText);
                String type = JsonUtil.getString(msg, "type", "");
                reqId = JsonUtil.getString(msg, "reqId", "");

                switch (type) {
                    case Protocol.MSG_AUTH_LOGIN -> handleLogin(session, msg, reqId);
                    case Protocol.MSG_AUTH_REGISTER -> handleRegister(session, msg, reqId);
                    case Protocol.MSG_AUTH_LOGOUT -> {
                        if (session.getUser() != null) markUserOffline(session.getUser(), session.getSessionId());
                        authService.logout(session.getToken(), session.getClientIp());
                        broker.unsubscribeAll(session);
                        session.setUser(null);
                        session.setToken(null);
                        sendOk(session, Protocol.MSG_AUTH_LOGOUT, reqId, JsonUtil.obj("ok", true));
                    }
                    default -> {
                        if (!session.isAuthenticated()) {
                            sendError(session, reqId, "Chưa đăng nhập hoặc phiên đã hết hạn.");
                            return;
                        }
                        handleAuthenticated(session, type, msg, reqId);
                    }
                }
            } catch (Exception e) {
                sendError(session, reqId, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }

        private void handleLogin(ClientSession session, Map<String, Object> msg, String reqId) {
            String username = JsonUtil.getString(msg, "username", "");
            String password = JsonUtil.getString(msg, "password", "");
            AuthService.LoginResult res = authService.login(username, password, session.getClientIp());
            session.setUser(res.user());
            session.setToken(res.token());
            broker.subscribe("system", session);
            markUserOnline(res.user(), session.getSessionId(), session.getClientIp());
            if ("ADMIN".equalsIgnoreCase(res.roleCode())) {
                broker.subscribe("admin:alerts", session);
            }
            sendOk(session, Protocol.MSG_AUTH_OK, reqId, JsonUtil.obj(
                    "token", res.token(),
                    "user", res.user().toPublicMap(res.roleCode()),
                    "workspaces", workspaceService.listWorkspaces().stream().map(Workspace::toMap).toList()
            ));
        }

        private void handleRegister(ClientSession session, Map<String, Object> msg, String reqId) {
            String username = JsonUtil.getString(msg, "username", "");
            String email = JsonUtil.getString(msg, "email", "");
            String fullName = JsonUtil.getString(msg, "fullName", "");
            String password = JsonUtil.getString(msg, "password", "");
            AuthService.LoginResult res = authService.register(username, email, fullName, password, session.getClientIp());
            session.setUser(res.user());
            session.setToken(res.token());
            broker.subscribe("system", session);
            markUserOnline(res.user(), session.getSessionId(), session.getClientIp());
            if ("ADMIN".equalsIgnoreCase(res.roleCode())) {
                broker.subscribe("admin:alerts", session);
            }
            sendOk(session, Protocol.MSG_AUTH_OK, reqId, JsonUtil.obj(
                    "token", res.token(),
                    "user", res.user().toPublicMap(res.roleCode()),
                    "workspaces", workspaceService.listWorkspaces().stream().map(Workspace::toMap).toList()
            ));
        }

        @SuppressWarnings("unchecked")
        private void handleAuthenticated(ClientSession session, String type, Map<String, Object> msg, String reqId) throws IOException {
            User user = session.getUser();
            switch (type) {
                case Protocol.MSG_WS_LIST -> sendOk(session, Protocol.MSG_WS_LIST, reqId, JsonUtil.obj(
                        "workspaces", workspaceService.listWorkspaces().stream().map(Workspace::toMap).toList()
                ));
                case Protocol.MSG_DOC_LIST -> {
                    long wsId = JsonUtil.getLong(msg, "workspaceId", 1);
                    Long parentId = msg.get("parentDocId") == null ? null : JsonUtil.getLong(msg, "parentDocId", 0);
                    List<DocumentRecord> docs = store.listDocuments(wsId, parentId);
                    List<Map<String, Object>> outDocs = new ArrayList<>();
                    for (DocumentRecord d : docs) {
                        String owner = store.findUserById(d.ownerId()).map(User::username).orElse("");
                        String perm = rbacService.effectivePermCode(user, d.docId());
                        if (!"NONE".equals(perm)) {
                            outDocs.add(d.toMap(owner, perm));
                        }
                    }
                    sendOk(session, Protocol.MSG_DOC_LIST, reqId, JsonUtil.obj(
                            "workspaceId", wsId, "parentDocId", parentId, "documents", outDocs
                    ));
                }
                case Protocol.MSG_DOC_CREATE -> {
                    long wsId = JsonUtil.getLong(msg, "workspaceId", 1);
                    Long parentId = msg.get("parentDocId") == null ? null : JsonUtil.getLong(msg, "parentDocId", 0);
                    String name = JsonUtil.getString(msg, "docName", "");
                    DocType docType = DocType.valueOf(JsonUtil.getString(msg, "docType", "TEXT"));
                    String content = JsonUtil.getString(msg, "content", "");
                    DocumentRecord created = workspaceService.createFolderOrDoc(user, wsId, parentId, name, docType, content, session.getClientIp());
                    String owner = user.username();
                    sendOk(session, Protocol.MSG_DOC_CREATE, reqId, JsonUtil.obj("document", created.toMap(owner, "OWNER")));
                    notifyDirChanged(wsId, parentId, "CREATE", created.docName(), user.username());
                }
                case Protocol.MSG_DOC_RENAME -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    String newName = JsonUtil.getString(msg, "newName", "");
                    DocumentRecord renamed = workspaceService.renameDocument(user, docId, newName, session.getClientIp());
                    sendOk(session, Protocol.MSG_DOC_RENAME, reqId, JsonUtil.obj("document",
                            renamed.toMap(store.findUserById(renamed.ownerId()).map(User::username).orElse(""),
                                    rbacService.effectivePermCode(user, docId))));
                    notifyDirChanged(renamed.workspaceId(), renamed.parentDocId(), "RENAME", newName, user.username());
                }
                case Protocol.MSG_DOC_DELETE -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    DocumentRecord doc = store.findDocumentById(docId)
                            .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài liệu."));
                    workspaceService.deleteDocument(user, docId, session.getClientIp());
                    sendOk(session, Protocol.MSG_DOC_DELETE, reqId, JsonUtil.obj("docId", docId));
                    notifyDirChanged(doc.workspaceId(), doc.parentDocId(), "DELETE", doc.docName(), user.username());
                }
                case Protocol.MSG_SUBSCRIBE -> {
                    String topic = JsonUtil.getString(msg, "topic", "");
                    if (topic.startsWith("dir:")) {
                        broker.subscribe(topic, session);
                        sendOk(session, Protocol.MSG_SUBSCRIBE, reqId, JsonUtil.obj("topic", topic));
                    } else if (topic.startsWith("doc:")) {
                        long docId = Long.parseLong(topic.substring(4));
                        if (!rbacService.canRead(user, docId)) {
                            sendError(session, reqId, "Bạn không có quyền xem tài liệu này.");
                            return;
                        }
                        broker.subscribe(topic, session);
                        DocumentSessionManager.DocSnapshot snap = docManager.openDocument(docId);
                        DocumentRecord doc = store.findDocumentById(docId).orElseThrow();
                        String perm = rbacService.effectivePermCode(user, docId);
                        boolean readOnlyPreview = false;
                        List<Map<String, Object>> historySnap;
                        List<Map<String, Object>> hList = getOrLoadChatHistory(docId);
                        synchronized (hList) { historySnap = new ArrayList<>(hList); }
                        sendOk(session, Protocol.MSG_DOC_STATE, reqId, JsonUtil.obj(
                                "topic", topic, "docId", docId, "docName", doc.docName(),
                                "docType", doc.docType().name(), "content", snap.content(),
                                "revision", snap.revision(), "permission", perm,
                                "readOnlyPreview", readOnlyPreview,
                                "chatHistory", historySnap,
                                "users", broker.getActiveUsernames(topic)
                        ));
                        broadcastPresence(topic);
                    } else if (topic.startsWith("wb:")) {
                        long docId = Long.parseLong(topic.substring(3));
                        if (!rbacService.canRead(user, docId)) {
                            sendError(session, reqId, "Bạn không có quyền xem bảng trắng này.");
                            return;
                        }
                        broker.subscribe(topic, session);
                        DocumentRecord doc = store.findDocumentById(docId).orElseThrow();
                        List<Map<String, Object>> els = store.listWhiteboardElements(docId).stream()
                                .map(WhiteboardElement::toMap).toList();
                        sendOk(session, Protocol.MSG_WB_STATE, reqId, JsonUtil.obj(
                                "topic", topic, "docId", docId, "docName", doc.docName(),
                                "permission", rbacService.effectivePermCode(user, docId),
                                "elements", els, "users", broker.getActiveUsernames(topic)
                        ));
                        broadcastPresence(topic);
                    } else {
                        sendError(session, reqId, "Topic không hợp lệ: " + topic);
                    }
                }
                case Protocol.MSG_UNSUBSCRIBE -> {
                    String topic = JsonUtil.getString(msg, "topic", "");
                    broker.unsubscribe(topic, session);
                    if (topic.startsWith("doc:") || topic.startsWith("wb:")) {
                        broadcastPresence(topic);
                    }
                    sendOk(session, Protocol.MSG_UNSUBSCRIBE, reqId, JsonUtil.obj("topic", topic));
                }
                case Protocol.MSG_OT_OP -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.canWrite(user, docId)) {
                        sendError(session, reqId, "Từ chối sửa: bạn chỉ có quyền VIEWER trên tài liệu này.");
                        return;
                    }
                    long baseRev = JsonUtil.getLong(msg, "baseRevision", 0);
                    Map<String, Object> opMap = (Map<String, Object>) msg.get("op");
                    TextOp incoming = TextOp.fromMap(opMap);
                    DocumentSessionManager.AppliedResult res = docManager.applyIncomingOp(docId, baseRev, incoming, user, session.getClientIp());

                    sendOk(session, Protocol.MSG_OT_ACK, reqId, JsonUtil.obj(
                            "docId", docId,
                            "revision", res.newRevision(),
                            "appliedOps", res.transformedOps().stream().map(TextOp::toMap).toList(),
                            "snapshotSaved", res.snapshotSaved()
                    ));
                    if (!res.transformedOps().isEmpty()) {
                        String bcast = JsonUtil.stringify(JsonUtil.obj(
                                "type", Protocol.MSG_OT_BROADCAST,
                                "topic", "doc:" + docId,
                                "docId", docId,
                                "revision", res.newRevision(),
                                "author", user.username(),
                                "ops", res.transformedOps().stream().map(TextOp::toMap).toList()
                        ));
                        broker.publish("doc:" + docId, bcast, session);

                        // Throttled edit notification (max 1 per 12s per user+doc) so collaborators see who edited
                        long nowMs = System.currentTimeMillis();
                        String editKey = docId + ":" + user.userId();
                        Long prevMs = lastEditNotifyMs.get(editKey);
                        if (prevMs == null || nowMs - prevMs >= 12_000) {
                            lastEditNotifyMs.put(editKey, nowMs);
                            String docName = store.findDocumentById(docId).map(DocumentRecord::docName).orElse("#" + docId);
                            String time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
                            broker.publish("system", JsonUtil.stringify(JsonUtil.obj(
                                    "type", "NOTIFY",
                                    "action", "EDIT",
                                    "actor", user.username(),
                                    "docId", docId,
                                    "name", docName,
                                    "time", time,
                                    "message", user.username() + " vừa chỉnh sửa trong \"" + docName + "\""
                            )), session);
                        }
                    }
                }
                case Protocol.MSG_VER_SAVE -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.canWrite(user, docId)) {
                        sendError(session, reqId, "Không có quyền lưu phiên bản.");
                        return;
                    }
                    String commitMsg = JsonUtil.getString(msg, "message", "Lưu phiên bản");
                    DocumentVersion v = docManager.saveManualSnapshot(docId, commitMsg, user, session.getClientIp());
                    sendOk(session, Protocol.MSG_VER_SAVE, reqId, JsonUtil.obj(
                            "version", v.toSummaryMap(user.username())
                    ));
                    DocumentRecord savedDoc = store.findDocumentById(docId).orElse(null);
                    String savedName = savedDoc != null ? savedDoc.docName() : ("#" + docId);
                    notifyDirChanged(savedDoc != null ? savedDoc.workspaceId() : 1L,
                            savedDoc != null ? savedDoc.parentDocId() : null,
                            "VERSION", "v" + v.versionNumber(), user.username());
                    String saveTime = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
                    String notePart = (commitMsg != null && !commitMsg.isBlank()) ? (" — Ghi chú: \"" + commitMsg.trim() + "\"") : "";
                    broker.publish("system", JsonUtil.stringify(JsonUtil.obj(
                            "type", "NOTIFY",
                            "action", "VER_SAVE",
                            "actor", user.username(),
                            "docId", docId,
                            "name", savedName,
                            "note", commitMsg == null ? "" : commitMsg.trim(),
                            "time", saveTime,
                            "message", user.username() + " đã lưu v" + v.versionNumber() + " của \"" + savedName + "\"" + notePart
                    )), session);
                }
                case Protocol.MSG_VER_LIST -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.canRead(user, docId)) {
                        sendError(session, reqId, "Không có quyền xem lịch sử phiên bản.");
                        return;
                    }
                    List<Map<String, Object>> vers = versionService.listVersions(docId).stream()
                            .map(v -> v.toSummaryMap(store.findUserById(v.createdBy()).map(User::username).orElse("?")))
                            .toList();
                    sendOk(session, Protocol.MSG_VER_LIST, reqId, JsonUtil.obj("docId", docId, "versions", vers));
                }
                case Protocol.MSG_VER_GET -> {
                    long verId = JsonUtil.getLong(msg, "versionId", 0);
                    DocumentVersion v = versionService.getVersion(verId);
                    if (!rbacService.canRead(user, v.docId())) {
                        sendError(session, reqId, "Không có quyền đọc phiên bản này.");
                        return;
                    }
                    sendOk(session, Protocol.MSG_VER_GET, reqId, JsonUtil.obj(
                            "version", v.toSummaryMap(store.findUserById(v.createdBy()).map(User::username).orElse("?")),
                            "content", v.snapshotContent()
                    ));
                }
                case Protocol.MSG_VER_ROLLBACK -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    long verId = JsonUtil.getLong(msg, "versionId", 0);
                    if (!rbacService.canWrite(user, docId)) {
                        sendError(session, reqId, "Không có quyền khôi phục phiên bản.");
                        return;
                    }
                    DocumentSessionManager.DocSnapshot snap = docManager.rollbackToVersion(docId, verId, user, session.getClientIp());
                    DocumentRecord doc = store.findDocumentById(docId).orElseThrow();
                    sendOk(session, Protocol.MSG_VER_ROLLBACK, reqId, JsonUtil.obj(
                            "docId", docId, "revision", snap.revision(), "content", snap.content()
                    ));
                    // Push fresh DOC_STATE to ALL subscribers (preserving each client's own permission)
                    broker.publishAll("doc:" + docId, JsonUtil.stringify(JsonUtil.obj(
                            "type", Protocol.MSG_DOC_STATE,
                            "topic", "doc:" + docId,
                            "docId", docId,
                            "docName", doc.docName(),
                            "docType", doc.docType().name(),
                            "content", snap.content(),
                            "revision", snap.revision(),
                            "rolledBackBy", user.username(),
                            "users", broker.getActiveUsernames("doc:" + docId)
                    )));
                    broker.publish("system", JsonUtil.stringify(JsonUtil.obj(
                            "type", "NOTIFY",
                            "action", "VER_ROLLBACK",
                            "actor", user.username(),
                            "docId", docId,
                            "name", doc.docName(),
                            "time", LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
                            "message", user.username() + " đã khôi phục \"" + doc.docName() + "\" về rev " + snap.revision()
                    )), session);
                }
                case Protocol.MSG_WB_OP -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.canWrite(user, docId)) {
                        sendError(session, reqId, "Từ chối vẽ: bạn chỉ có quyền VIEWER trên bảng trắng này.");
                        return;
                    }
                    Map<String, Object> elMap = (Map<String, Object>) msg.get("element");
                    WhiteboardElement el = WhiteboardElement.fromMap(elMap, docId, user.userId(), "");
                    store.upsertWhiteboardElement(el);
                    sendOk(session, Protocol.MSG_WB_OP, reqId, JsonUtil.obj("ok", true, "elementUuid", el.elementUuid()));
                    broker.publish("wb:" + docId, JsonUtil.stringify(JsonUtil.obj(
                            "type", Protocol.MSG_WB_OP,
                            "topic", "wb:" + docId,
                            "docId", docId,
                            "author", user.username(),
                            "element", el.toMap()
                    )), session);
                }
                case Protocol.MSG_WB_CLEAR -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.canWrite(user, docId)) {
                        sendError(session, reqId, "Không có quyền xóa bảng trắng.");
                        return;
                    }
                    store.clearWhiteboardElements(docId);
                    store.appendAuditLog(user.userId(), docId, "WB_CLEAR", session.getClientIp(), "Xóa toàn bộ bảng trắng");
                    sendOk(session, Protocol.MSG_WB_CLEAR, reqId, JsonUtil.obj("docId", docId));
                    broker.publishAll("wb:" + docId, JsonUtil.stringify(JsonUtil.obj(
                            "type", Protocol.MSG_WB_CLEAR, "topic", "wb:" + docId, "docId", docId, "author", user.username()
                    )));
                }
                case Protocol.MSG_PERM_LIST -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (!rbacService.isSystemAdmin(user)) {
                        sendError(session, reqId, "Chỉ tài khoản ADMIN mới được xem và chỉnh phân quyền.");
                        return;
                    }
                    List<Map<String, Object>> perms = new ArrayList<>();
                    for (DocumentPermission dp : store.listPermissionsForDocument(docId)) {
                        User u = store.findUserById(dp.userId()).orElse(null);
                        PermissionLevel lvl = store.findPermissionLevelById(dp.permLevelId()).orElse(null);
                        if (u != null && lvl != null) {
                            perms.add(JsonUtil.obj("userId", u.userId(), "username", u.username(),
                                    "fullName", u.fullName(), "permCode", lvl.permCode()));
                        }
                    }
                    sendOk(session, Protocol.MSG_PERM_LIST, reqId, JsonUtil.obj(
                            "docId", docId,
                            "canShare", rbacService.canShare(user, docId),
                            "permissions", perms,
                            "users", store.listAllUsers().stream()
                                    .map(u -> u.toPublicMap(store.findRoleById(u.roleId()).map(Role::roleCode).orElse("MEMBER")))
                                    .toList()
                    ));
                }
                case Protocol.MSG_PERM_SET -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    long targetUserId = JsonUtil.getLong(msg, "userId", 0);
                    String permCode = JsonUtil.getString(msg, "permCode", "VIEWER");
                    rbacService.setPermission(user, docId, targetUserId, permCode, session.getClientIp());
                    sendOk(session, Protocol.MSG_PERM_SET, reqId, JsonUtil.obj("ok", true, "docId", docId, "userId", targetUserId, "permCode", permCode));
                    store.findDocumentById(docId).ifPresent(d ->
                            notifyDirChanged(d.workspaceId(), d.parentDocId(), "PERM_SET", d.docName(), user.username()));
                    broker.publishAll("system", JsonUtil.stringify(JsonUtil.obj(
                            "type", Protocol.MSG_SYSTEM_NOTICE,
                            "message", user.username() + " đã cập nhật quyền tài liệu #" + docId + " → " + permCode
                    )));
                }
                case Protocol.MSG_AUDIT_LIST -> {
                    List<Map<String, Object>> logs = store.listRecentAuditLogs(60).stream().map(a -> JsonUtil.obj(
                            "logId", a.logId(),
                            "username", a.userId() == null ? "system" : store.findUserById(a.userId()).map(User::username).orElse("?"),
                            "docId", a.docId(),
                            "action", a.actionCode(),
                            "ip", a.sourceIp(),
                            "detail", a.detailMessage(),
                            "createdAt", a.createdAt()
                    )).toList();
                    sendOk(session, Protocol.MSG_AUDIT_LIST, reqId, JsonUtil.obj("logs", logs));
                }
                case Protocol.MSG_CURSOR_MOVE -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    int caret = JsonUtil.getInt(msg, "caret", 0);
                    int line = JsonUtil.getInt(msg, "line", 1);
                    int col = JsonUtil.getInt(msg, "col", 1);
                    if (docId > 0) {
                        broker.publish("doc:" + docId, JsonUtil.stringify(JsonUtil.obj(
                                "type", Protocol.MSG_CURSOR_MOVE,
                                "docId", docId,
                                "username", user.username(),
                                "color", Protocol.userColor(user.username()),
                                "caret", caret,
                                "line", line,
                                "col", col
                        )), session);
                    }
                }
                case Protocol.MSG_CHAT_SEND -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    String text = JsonUtil.getString(msg, "text", "").trim();
                    if (text.isEmpty() || text.length() > 500) return;
                    String topic = docId > 0 ? ("doc:" + docId) : "system";
                    String time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
                    Map<String, Object> chatObj = JsonUtil.obj(
                            "type", Protocol.MSG_CHAT_MSG,
                            "topic", topic,
                            "docId", docId,
                            "username", user.username(),
                            "color", Protocol.userColor(user.username()),
                            "text", text,
                            "time", time
                    );
                    if (docId > 0) {
                        List<Map<String, Object>> hList = getOrLoadChatHistory(docId);
                        synchronized (hList) {
                            hList.add(chatObj);
                            if (hList.size() > 100) hList.remove(0);
                        }
                        store.appendAuditLog(user.userId(), docId, "CHAT_MSG", session.getClientIp(), text);
                    }
                    broker.publishAll(topic, JsonUtil.stringify(chatObj));
                    sendOk(session, Protocol.MSG_CHAT_SEND, reqId, JsonUtil.obj("ok", true));
                }
                case "CHAT_HISTORY" -> {
                    long docId = JsonUtil.getLong(msg, "docId", 0);
                    if (docId > 0 && !rbacService.canRead(user, docId)) {
                        sendError(session, reqId, "Không có quyền xem lịch sử chat tài liệu này.");
                        return;
                    }
                    List<Map<String, Object>> historySnap;
                    List<Map<String, Object>> hList = getOrLoadChatHistory(docId);
                    synchronized (hList) { historySnap = new ArrayList<>(hList); }
                    sendOk(session, "CHAT_HISTORY", reqId, JsonUtil.obj("docId", docId, "messages", historySnap));
                }
                case "ADMIN_CREATE_USER" -> {
                    if (!rbacService.isSystemAdmin(user)) {
                        sendError(session, reqId, "Chỉ tài khoản ADMIN mới được thêm thành viên.");
                        return;
                    }
                    String uname = JsonUtil.getString(msg, "username", "").trim();
                    String pass = JsonUtil.getString(msg, "password", "");
                    String fullName = JsonUtil.getString(msg, "fullName", "").trim();
                    String email = JsonUtil.getString(msg, "email", "").trim();
                    String roleCode = JsonUtil.getString(msg, "roleCode", "MEMBER").toUpperCase(Locale.ROOT);
                    String defaultPerm = JsonUtil.getString(msg, "defaultPerm", "VIEWER").toUpperCase(Locale.ROOT);
                    if (uname.length() < 3) {
                        sendError(session, reqId, "Tên đăng nhập phải có ít nhất 3 ký tự.");
                        return;
                    }
                    if (pass.length() < 6) {
                        sendError(session, reqId, "Mật khẩu phải có ít nhất 6 ký tự.");
                        return;
                    }
                    if (email.isEmpty()) email = uname + "@collab.local";
                    if (fullName.isEmpty()) fullName = uname;
                    Role role = store.findRoleByCode("ADMIN".equals(roleCode) ? "ADMIN" : "MEMBER").orElseThrow();
                    String hash = SecurityUtils.hashPassword(pass);
                    User created = store.createUser(uname, email, hash, fullName, role.roleId());
                    String safePerm = "EDITOR".equals(defaultPerm) ? "EDITOR" : "VIEWER";
                    PermissionLevel pl = store.findPermissionLevelByCode(safePerm).orElseThrow();
                    for (Workspace ws : store.listWorkspaces()) {
                        for (DocumentRecord d : store.listAllActiveDocuments(ws.workspaceId())) {
                            store.upsertPermission(d.docId(), created.userId(), pl.permLevelId(), user.userId());
                        }
                    }
                    store.appendAuditLog(user.userId(), null, "ADMIN_CREATE_USER", session.getClientIp(),
                            "Cấp tài khoản mới: " + uname + " (" + role.roleCode() + ", mặc định " + safePerm + ")");
                    sendOk(session, "ADMIN_CREATE_USER", reqId, JsonUtil.obj(
                            "user", created.toPublicMap(role.roleCode())
                    ));
                    broker.publishAll("admin:alerts", JsonUtil.stringify(JsonUtil.obj("type", "MEMBER_STATUS")));
                }
                case "MEMBER_STATS" -> {
                    if (!rbacService.isSystemAdmin(user)) {
                        sendError(session, reqId, "Chỉ ADMIN mới xem được thời gian hoạt động thành viên.");
                        return;
                    }
                    long now = System.currentTimeMillis();
                    List<Map<String, Object>> members = new ArrayList<>();
                    for (User u : store.listAllUsers()) {
                        Set<String> sset = onlineSessionsByUser.get(u.userId());
                        boolean online = sset != null && !sset.isEmpty();
                        long totalMs = totalActiveMsByUser.getOrDefault(u.userId(), 0L);
                        if (online) {
                            Long st = userLoginStartMs.get(u.userId());
                            if (st != null) totalMs += Math.max(0, now - st);
                        }
                        String roleCode = store.findRoleById(u.roleId()).map(Role::roleCode).orElse("MEMBER");
                        members.add(JsonUtil.obj(
                                "userId", u.userId(),
                                "username", u.username(),
                                "fullName", u.fullName(),
                                "roleCode", roleCode,
                                "color", Protocol.userColor(u.username()),
                                "online", online,
                                "activeSeconds", totalMs / 1000L,
                                "lastIp", lastIpByUser.getOrDefault(u.userId(), "-")
                        ));
                    }
                    sendOk(session, "MEMBER_STATS", reqId, JsonUtil.obj("members", members));
                }
                case "ALERTS_LIST", "ADMIN_ALERTS_LIST" -> {
                    List<Map<String, Object>> alerts = new ArrayList<>();
                    for (AuditLog a : store.listRecentAuditLogs(100)) {
                        String ac = a.actionCode();
                        if ("DOC_CREATE".equals(ac) || "TCP_UPLOAD".equals(ac) || "WEB_UPLOAD".equals(ac)
                                || "VER_SAVE".equals(ac) || "VER_ROLLBACK".equals(ac) || "PERM_SET".equals(ac)) {
                            String actor = a.userId() == null ? "system"
                                    : store.findUserById(a.userId()).map(User::username).orElse("?");
                            String t = a.createdAt() != null && a.createdAt().length() >= 16
                                    ? a.createdAt().substring(0, 10) + " " + a.createdAt().substring(11, 16) : "";
                            alerts.add(JsonUtil.obj(
                                    "action", ac,
                                    "actor", actor,
                                    "docId", a.docId(),
                                    "message", actor + ": " + a.detailMessage(),
                                    "time", t
                            ));
                            if (alerts.size() >= 30) break;
                        }
                    }
                    sendOk(session, "ALERTS_LIST", reqId, JsonUtil.obj("alerts", alerts));
                }
                default -> sendError(session, reqId, "Loại bản tin không được hỗ trợ: " + type);
            }
        }

        public void notifyDirChanged(long workspaceId, Long parentDocId, String action, String name, String actor) {
            broker.publishAll("dir:" + workspaceId, JsonUtil.stringify(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CHANGED,
                    "topic", "dir:" + workspaceId,
                    "workspaceId", workspaceId,
                    "parentDocId", parentDocId,
                    "action", action,
                    "name", name,
                    "actor", actor
            )));
            if ("CREATE".equals(action) || "UPLOAD".equals(action)) {
                String time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
                String verb = "UPLOAD".equals(action) ? "vừa tải lên file" : "vừa tạo mới";
                broker.publishAll("system", JsonUtil.stringify(JsonUtil.obj(
                        "type", "NOTIFY",
                        "action", action,
                        "actor", actor,
                        "name", name,
                        "time", time,
                        "message", actor + " " + verb + " \"" + name + "\""
                )));
            }
        }

        private void broadcastPresence(String topic) {
            broker.publishAll(topic, JsonUtil.stringify(JsonUtil.obj(
                    "type", Protocol.MSG_PRESENCE_LIST,
                    "topic", topic,
                    "users", broker.getActiveUsernames(topic)
            )));
        }

        private void sendOk(ClientSession session, String type, String reqId, Map<String, Object> extra) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("type", type);
            if (!reqId.isEmpty()) body.put("reqId", reqId);
            body.putAll(extra);
            session.sendJson(JsonUtil.stringify(body));
        }

        private void sendError(ClientSession session, String reqId, String message) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("type", Protocol.MSG_ERROR);
            if (!reqId.isEmpty()) body.put("reqId", reqId);
            body.put("message", message);
            session.sendJson(JsonUtil.stringify(body));
        }
    }

    // ===== FileTransferServer.java =====
    /**
     * Concurrent TCP File Transfer Server (CMP180 Bài 2, 3, 5, 6).
     * Uses ObjectOutputStream (flushed first to avoid header deadlock) + ObjectInputStream
     * for FileTransferHeader / FileTransferResponse DTOs, followed by chunked 64KB Buffered streams
     * verified with SHA-256 checksums.
     */
    public static class FileTransferServer {
        private final int port;
        private final DataStore store;
        private final AuthService authService;
        private final RbacService rbacService;
        private final WorkspaceService workspaceService;
        private final DocumentSessionManager docManager;
        private final Rfc6455WebSocketServer wsServer;
        private final SSLContext sslContext;

        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        public FileTransferServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                  WorkspaceService workspaceService, DocumentSessionManager docManager,
                                  Rfc6455WebSocketServer wsServer) {
            this(port, store, authService, rbacService, workspaceService, docManager, wsServer, null);
        }

        public FileTransferServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                  WorkspaceService workspaceService, DocumentSessionManager docManager,
                                  Rfc6455WebSocketServer wsServer, SSLContext sslContext) {
            this.port = port;
            this.store = store;
            this.authService = authService;
            this.rbacService = rbacService;
            this.workspaceService = workspaceService;
            this.docManager = docManager;
            this.wsServer = wsServer;
            this.sslContext = sslContext;
        }

        public void start() throws IOException {
            serverSocket = sslContext != null
                    ? sslContext.getServerSocketFactory().createServerSocket()
                    : new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            running = true;
            pool.submit(() -> {
                while (running) {
                    try {
                        Socket s = serverSocket.accept();
                        s.setSoTimeout(30_000);
                        s.setTcpNoDelay(true);
                        s.setSoLinger(true, 5);
                        pool.submit(() -> handleClient(s));
                    } catch (IOException e) {
                        if (running) System.err.println("[TCP] Accept error: " + e.getMessage());
                    }
                }
            });
            System.out.println("[TCP] Concurrent File Transfer Server listening on port " + getLocalPort()
                    + (sslContext != null ? " (TLS/SSLSocket)" : ""));
        }

        public int getLocalPort() {
            return serverSocket == null ? port : serverSocket.getLocalPort();
        }

        public void stop() {
            running = false;
            try {
                if (serverSocket != null) serverSocket.close();
            } catch (IOException ignored) {}
            pool.shutdownNow();
        }

        private void handleClient(Socket socket) {
            String ip = socket.getInetAddress().getHostAddress();
            try (socket) {
                // IMPORTANT: Always create & flush ObjectOutputStream BEFORE ObjectInputStream
                ObjectOutputStream oos = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                oos.flush();
                ObjectInputStream ois = new ObjectInputStream(new BufferedInputStream(socket.getInputStream()));

                FileTransferHeader header = (FileTransferHeader) ois.readObject();
                Optional<User> userOpt = authService.verifyToken(header.token());
                if (userOpt.isEmpty()) {
                    oos.writeObject(new FileTransferResponse(false, "Token không hợp lệ hoặc đã hết hạn.", 0, 0, ""));
                    oos.flush();
                    return;
                }
                User user = userOpt.get();

                switch (header.command()) {
                    case UPLOAD -> handleUpload(header, user, ip, ois, oos);
                    case DOWNLOAD -> handleDownload(header, user, ip, oos);
                    case STAT -> handleStat(header, user, oos);
                }
            } catch (Exception e) {
                System.err.println("[TCP] Client error (" + ip + "): " + e.getMessage());
            }
        }

        private void handleUpload(FileTransferHeader h, User user, String ip,
                                  ObjectInputStream ois, ObjectOutputStream oos) throws IOException {
            if (h.parentDocId() != null && !rbacService.canWrite(user, h.parentDocId())) {
                oos.writeObject(new FileTransferResponse(false, "Bạn không có quyền upload vào thư mục này.", 0, 0, ""));
                oos.flush();
                return;
            }
            String safeName = WorkspaceService.sanitizeFileName(h.fileName());
            Optional<DocumentRecord> existing = store.findDocumentByName(h.workspaceId(), h.parentDocId(), safeName);
            if (existing.isPresent() && !rbacService.canWrite(user, existing.get().docId())) {
                oos.writeObject(new FileTransferResponse(false, "Không có quyền ghi đè file: " + safeName, 0, 0, ""));
                oos.flush();
                return;
            }

            // Send ready ack
            oos.writeObject(new FileTransferResponse(true, "READY", 0, 0, ""));
            oos.flush();

            String relPath = workspaceService.buildRelativePath(h.workspaceId(), h.parentDocId(), safeName);
            Path target = workspaceService.resolveStoragePath(relPath);
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(safeName + ".uploading.tmp");

            long remaining = h.fileSize();
            byte[] buf = new byte[Protocol.CHUNK_SIZE];
            try (BufferedOutputStream fos = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = ois.read(buf, 0, toRead);
                    if (n == -1) throw new EOFException("Upload stream truncated");
                    fos.write(buf, 0, n);
                    remaining -= n;
                }
            }

            String actualSha = SecurityUtils.sha256File(tmp);
            if (h.checksumSha256() != null && !h.checksumSha256().isBlank()
                    && !h.checksumSha256().equalsIgnoreCase(actualSha)) {
                Files.deleteIfExists(tmp);
                oos.writeObject(new FileTransferResponse(false, "Lỗi toàn vẹn SHA-256 khi upload!", 0, 0, actualSha));
                oos.flush();
                return;
            }

            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            DocType docType = WorkspaceService.detectDocType(safeName);
            long size = Files.size(target);

            DocumentRecord doc;
            if (existing.isPresent()) {
                DocumentRecord old = existing.get();
                doc = store.updateDocument(new DocumentRecord(old.docId(), old.workspaceId(), old.parentDocId(),
                        safeName, docType, WorkspaceService.detectMimeType(docType, safeName),
                        relPath, size, actualSha, old.currentRevision() + 1, old.ownerId(), false, old.updatedAt()));
            } else {
                doc = store.createDocument(h.workspaceId(), h.parentDocId(), safeName, docType,
                        WorkspaceService.detectMimeType(docType, safeName), relPath, size, actualSha, user.userId());
                PermissionLevel initLvl = store.findPermissionLevelByCode(rbacService.isSystemAdmin(user) ? "OWNER" : "EDITOR").orElseThrow();
                store.upsertPermission(doc.docId(), user.userId(), initLvl.permLevelId(), user.userId());
                PermissionLevel editorLvl = store.findPermissionLevelByCode("EDITOR").orElseThrow();
                for (User u : store.listAllUsers()) {
                    if (u.userId() != user.userId()) {
                        store.upsertPermission(doc.docId(), u.userId(), editorLvl.permLevelId(), user.userId());
                    }
                }
            }

            if (docType == DocType.TEXT || docType == DocType.CODE) {
                String txt = Files.readString(target, StandardCharsets.UTF_8);
                store.createVersion(doc.docId(), doc.currentRevision(), txt, actualSha,
                        "Upload qua Total Commander bởi " + user.username(), user.userId());
                docManager.reloadFromDisk(doc.docId());
            }

            store.appendAuditLog(user.userId(), doc.docId(), "TCP_UPLOAD", ip,
                    "Upload " + safeName + " (" + size + " bytes, SHA-256=" + actualSha.substring(0, 12) + "...)");
            oos.writeObject(new FileTransferResponse(true, "Upload thành công", doc.docId(), size, actualSha));
            oos.flush();
            if (wsServer != null) {
                wsServer.notifyDirChanged(h.workspaceId(), h.parentDocId(), "UPLOAD", safeName, user.username());
            }
        }

        private void handleDownload(FileTransferHeader h, User user, String ip, ObjectOutputStream oos) throws IOException {
            Optional<DocumentRecord> docOpt = store.findDocumentById(h.docId());
            if (docOpt.isEmpty()) {
                oos.writeObject(new FileTransferResponse(false, "File không tồn tại trên Server.", 0, 0, ""));
                oos.flush();
                return;
            }
            DocumentRecord doc = docOpt.get();
            if (!rbacService.canRead(user, doc.docId())) {
                oos.writeObject(new FileTransferResponse(false, "Bạn không có quyền tải file này.", 0, 0, ""));
                oos.flush();
                return;
            }
            Path path = workspaceService.resolveStoragePath(doc.storagePath());
            if (!Files.exists(path) || !Files.isRegularFile(path)) {
                oos.writeObject(new FileTransferResponse(false, "File vật lý không tồn tại.", 0, 0, ""));
                oos.flush();
                return;
            }
            long size = Files.size(path);
            String sha = SecurityUtils.sha256File(path);
            oos.writeObject(new FileTransferResponse(true, doc.docName(), doc.docId(), size, sha));
            oos.flush();

            byte[] buf = new byte[Protocol.CHUNK_SIZE];
            try (BufferedInputStream fis = new BufferedInputStream(Files.newInputStream(path))) {
                int n;
                while ((n = fis.read(buf)) != -1) {
                    oos.write(buf, 0, n);
                }
                oos.flush();
            }
            store.appendAuditLog(user.userId(), doc.docId(), "TCP_DOWNLOAD", ip,
                    "Download " + doc.docName() + " (" + size + " bytes)");
        }

        private void handleStat(FileTransferHeader h, User user, ObjectOutputStream oos) throws IOException {
            Optional<DocumentRecord> docOpt = store.findDocumentById(h.docId());
            if (docOpt.isEmpty() || !rbacService.canRead(user, h.docId())) {
                oos.writeObject(new FileTransferResponse(false, "Không tìm thấy hoặc không có quyền.", 0, 0, ""));
                oos.flush();
                return;
            }
            DocumentRecord d = docOpt.get();
            oos.writeObject(new FileTransferResponse(true, d.docName(), d.docId(), d.fileSize(),
                    d.checksumSha256() == null ? "" : d.checksumSha256()));
            oos.flush();
        }
    }

    // ===== UdpPresenceServer.java =====
    /**
     * UDP Presence & Live Cursor Server (CMP180 Bài 7).
     * Receives lightweight connectionless datagrams for heartbeats and cursor positions,
     * and relays them to active peers viewing the same document without blocking TCP/WS.
     */
    public static class UdpPresenceServer {
        private final int port;
        private DatagramSocket socket;
        private volatile boolean running;
        private Thread worker;

        private record PeerInfo(String username, long docId, int caretPos, SocketAddress addr, long lastSeenMs) {}

        private final ConcurrentHashMap<String, PeerInfo> peers = new ConcurrentHashMap<>();

        public UdpPresenceServer(int port) {
            this.port = port;
        }

        public void start() throws SocketException {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            running = true;
            worker = new Thread(this::loop, "udp-presence-server");
            worker.setDaemon(true);
            worker.start();
            System.out.println("[UDP] Presence & Cursor Server listening on port " + getLocalPort());
        }

        public int getLocalPort() {
            return socket == null ? port : socket.getLocalPort();
        }

        public void stop() {
            running = false;
            if (socket != null) socket.close();
        }

        private void loop() {
            byte[] buf = new byte[2048];
            while (running) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    Map<String, Object> m = JsonUtil.parseObject(text);
                    String username = JsonUtil.getString(m, "username", "");
                    long docId = JsonUtil.getLong(m, "docId", 0);
                    int caret = JsonUtil.getInt(m, "caret", 0);
                    if (username.isEmpty()) continue;

                    String key = username + ":" + docId;
                    long now = System.currentTimeMillis();
                    peers.put(key, new PeerInfo(username, docId, caret, pkt.getSocketAddress(), now));

                    // Prune stale peers (> 12 seconds)
                    peers.entrySet().removeIf(e -> now - e.getValue().lastSeenMs() > 12_000);

                    // Relay cursor packet to other peers on the same docId
                    byte[] outBytes = JsonUtil.stringify(JsonUtil.obj(
                            "type", "CURSOR",
                            "username", username,
                            "docId", docId,
                            "caret", caret
                    )).getBytes(StandardCharsets.UTF_8);

                    for (PeerInfo p : peers.values()) {
                        if (p.docId() == docId && !p.username().equals(username)) {
                            try {
                                socket.send(new DatagramPacket(outBytes, outBytes.length, p.addr()));
                            } catch (IOException ignored) {}
                        }
                    }
                } catch (IOException e) {
                    if (running) System.err.println("[UDP] Receive error: " + e.getMessage());
                } catch (Exception ignored) {
                    // Ignore malformed datagram
                }
            }
        }
    }

    // ===== MulticastAnnouncer.java =====
    /**
     * Multicast LAN Auto-Discovery Beacon (CMP180 Bài 8).
     * Periodically broadcasts server discovery packet to IPv4 Class D group 239.255.10.10:9888 (TTL=1)
     * so clients on the same LAN can locate CollabCommander Server with 1 click.
     */
    public static class MulticastAnnouncer {
        private final String groupIp;
        private final int multicastPort;
        private final int ttl;
        private final int wsPort;
        private final int tcpPort;
        private final int udpPort;

        private volatile boolean running;
        private Thread thread;
        private MulticastSocket socket;

        public MulticastAnnouncer(String groupIp, int multicastPort, int ttl, int wsPort, int tcpPort, int udpPort) {
            this.groupIp = groupIp;
            this.multicastPort = multicastPort;
            this.ttl = ttl;
            this.wsPort = wsPort;
            this.tcpPort = tcpPort;
            this.udpPort = udpPort;
        }

        public void start() {
            running = true;
            thread = new Thread(this::runLoop, "multicast-announcer");
            thread.setDaemon(true);
            thread.start();
        }

        public void stop() {
            running = false;
            if (socket != null) socket.close();
        }

        private void runLoop() {
            try {
                socket = new MulticastSocket();
                socket.setTimeToLive(ttl);
                InetAddress group = InetAddress.getByName(groupIp);
                String hostIp = InetAddress.getLocalHost().getHostAddress();
                String hostName = InetAddress.getLocalHost().getHostName();
                System.out.println("[MULTICAST] Announcing " + hostIp + " on " + groupIp + ":" + multicastPort + " (TTL=" + ttl + ")");

                while (running) {
                    String payload = JsonUtil.stringify(JsonUtil.obj(
                            "service", "CollabCommander",
                            "host", hostIp,
                            "hostName", hostName,
                            "wsPort", wsPort,
                            "tcpPort", tcpPort,
                            "udpPort", udpPort
                    ));
                    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                    DatagramPacket pkt = new DatagramPacket(bytes, bytes.length, group, multicastPort);
                    socket.send(pkt);
                    Thread.sleep(2500);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                if (running) System.err.println("[MULTICAST] Beacon error (non-fatal): " + e.getMessage());
            } finally {
                if (socket != null) socket.close();
            }
        }
    }

    // ===== WebHttpServer.java (Built-in JDK HttpServer for Web Client) =====
    /**
     * Lightweight HTTP Server (built into JDK 22, zero external dependencies).
     * Serves the modern HTML/CSS/JS Web Client from web/ on port 8081,
     * plus /api/config, /api/download, and /api/upload bridging browsers seamlessly
     * into the exact same 3NF DataStore, RBAC, and Pub/Sub ecosystem as Swing Desktop.
     */
    public static class WebHttpServer {
        private final int port;
        private final Path webRoot;
        private final DataStore store;
        private final AuthService authService;
        private final RbacService rbacService;
        private final WorkspaceService workspaceService;
        private final DocumentSessionManager docManager;
        private final Rfc6455WebSocketServer wsServer;
        private final int tcpPort;
        private final int udpPort;
        private final String multicastGroup;
        private final int multicastPort;
        private final SSLContext sslContext;
        private final boolean aesEnabled;
        private final boolean sameOriginWs;

        private HttpServer server;

        public WebHttpServer(int port, String webRootPath, DataStore store, AuthService authService,
                             RbacService rbacService, WorkspaceService workspaceService,
                             DocumentSessionManager docManager, Rfc6455WebSocketServer wsServer,
                             int tcpPort, int udpPort, String multicastGroup, int multicastPort) {
            this(port, webRootPath, store, authService, rbacService, workspaceService,
                    docManager, wsServer, tcpPort, udpPort, multicastGroup, multicastPort, null, true, false);
        }

        public WebHttpServer(int port, String webRootPath, DataStore store, AuthService authService,
                             RbacService rbacService, WorkspaceService workspaceService,
                             DocumentSessionManager docManager, Rfc6455WebSocketServer wsServer,
                             int tcpPort, int udpPort, String multicastGroup, int multicastPort,
                             SSLContext sslContext, boolean aesEnabled) {
            this(port, webRootPath, store, authService, rbacService, workspaceService,
                    docManager, wsServer, tcpPort, udpPort, multicastGroup, multicastPort, sslContext, aesEnabled, false);
        }

        public WebHttpServer(int port, String webRootPath, DataStore store, AuthService authService,
                             RbacService rbacService, WorkspaceService workspaceService,
                             DocumentSessionManager docManager, Rfc6455WebSocketServer wsServer,
                             int tcpPort, int udpPort, String multicastGroup, int multicastPort,
                             SSLContext sslContext, boolean aesEnabled, boolean sameOriginWs) {
            this.port = port;
            this.webRoot = Paths.get(webRootPath).toAbsolutePath().normalize();
            this.store = store;
            this.authService = authService;
            this.rbacService = rbacService;
            this.workspaceService = workspaceService;
            this.docManager = docManager;
            this.wsServer = wsServer;
            this.tcpPort = tcpPort;
            this.udpPort = udpPort;
            this.multicastGroup = multicastGroup;
            this.multicastPort = multicastPort;
            this.sslContext = sslContext;
            this.aesEnabled = aesEnabled;
            this.sameOriginWs = sameOriginWs;
        }

        public void start() throws IOException {
            if (sslContext != null) {
                HttpsServer https = HttpsServer.create(new InetSocketAddress(port), 0);
                https.setHttpsConfigurator(new HttpsConfigurator(sslContext));
                server = https;
            } else {
                server = HttpServer.create(new InetSocketAddress(port), 0);
            }
            server.createContext("/api/config", this::handleConfig);
            server.createContext("/api/download", this::handleDownload);
            server.createContext("/api/upload", this::handleUpload);
            server.createContext("/", this::handleStatic);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            String scheme = sslContext != null ? "https" : "http";
            System.out.println("[WEB] Web Client Server listening on " + scheme + "://0.0.0.0:" + getLocalPort());
            try {
                String lanIp = InetAddress.getLocalHost().getHostAddress();
                System.out.println("[WEB] Open in browser: " + scheme + "://localhost:" + getLocalPort()
                        + "  |  LAN: " + scheme + "://" + lanIp + ":" + getLocalPort());
            } catch (Exception ignored) {}
        }

        public int getLocalPort() {
            return server == null ? port : server.getAddress().getPort();
        }

        public void stop() {
            if (server != null) server.stop(0);
        }

        private void handleConfig(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, JsonUtil.obj("error", "Method not allowed"));
                return;
            }
            String localIp = "127.0.0.1";
            try { localIp = InetAddress.getLocalHost().getHostAddress(); } catch (Exception ignored) {}
            sendJson(ex, 200, JsonUtil.obj(
                    "wsPort", wsServer.getLocalPort(),
                    "webPort", getLocalPort(),
                    "tcpPort", tcpPort,
                    "udpPort", udpPort,
                    "localIp", localIp,
                    "multicastGroup", multicastGroup,
                    "multicastPort", multicastPort,
                    "tlsEnabled", sslContext != null,
                    "aesEnabled", aesEnabled,
                    "sameOriginWs", sameOriginWs
            ));
        }

        private void handleDownload(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, JsonUtil.obj("error", "Method not allowed"));
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            Optional<User> userOpt = authService.verifyToken(q.get("token"));
            if (userOpt.isEmpty()) {
                sendJson(ex, 401, JsonUtil.obj("error", "Token không hợp lệ hoặc đã hết hạn."));
                return;
            }
            long docId;
            try { docId = Long.parseLong(q.getOrDefault("docId", "0")); }
            catch (NumberFormatException e) { sendJson(ex, 400, JsonUtil.obj("error", "docId không hợp lệ.")); return; }

            Optional<DocumentRecord> docOpt = store.findDocumentById(docId);
            if (docOpt.isEmpty()) {
                sendJson(ex, 404, JsonUtil.obj("error", "Không tìm thấy tài liệu."));
                return;
            }
            DocumentRecord doc = docOpt.get();
            if (!rbacService.canRead(userOpt.get(), docId)) {
                sendJson(ex, 403, JsonUtil.obj("error", "Bạn không có quyền tải file này."));
                return;
            }
            Path p = workspaceService.resolveStoragePath(doc.storagePath());
            if (!Files.exists(p) || !Files.isRegularFile(p)) {
                sendJson(ex, 404, JsonUtil.obj("error", "File vật lý không tồn tại."));
                return;
            }
            String sha = SecurityUtils.sha256File(p);
            String encodedName = URLEncoder.encode(doc.docName(), StandardCharsets.UTF_8).replace("+", "%20");
            boolean inline = "1".equals(q.get("inline")) || doc.docType() == DocType.PDF;
            ex.getResponseHeaders().set("Content-Type", doc.mimeType());
            ex.getResponseHeaders().set("Content-Disposition",
                    (inline ? "inline" : "attachment") + "; filename*=UTF-8''" + encodedName);
            ex.getResponseHeaders().set("X-Checksum-SHA256", sha);
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            long size = Files.size(p);
            ex.sendResponseHeaders(200, size);
            try (OutputStream out = ex.getResponseBody(); InputStream in = new BufferedInputStream(Files.newInputStream(p))) {
                byte[] buf = new byte[Protocol.CHUNK_SIZE];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            store.appendAuditLog(userOpt.get().userId(), docId, "WEB_DOWNLOAD",
                    ex.getRemoteAddress().getAddress().getHostAddress(), "Tải qua Web: " + doc.docName());
        }

        private void handleUpload(HttpExchange ex) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, OPTIONS");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, JsonUtil.obj("error", "Method not allowed"));
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            Optional<User> userOpt = authService.verifyToken(q.get("token"));
            if (userOpt.isEmpty()) {
                sendJson(ex, 401, JsonUtil.obj("error", "Token không hợp lệ hoặc đã hết hạn."));
                return;
            }
            User user = userOpt.get();
            long wsId = Long.parseLong(q.getOrDefault("workspaceId", "1"));
            String parentStr = q.get("parentDocId");
            Long parentId = (parentStr == null || parentStr.isBlank() || "null".equals(parentStr)) ? null : Long.parseLong(parentStr);
            if (parentId != null && !rbacService.canWrite(user, parentId)) {
                sendJson(ex, 403, JsonUtil.obj("error", "Bạn không có quyền upload vào thư mục này."));
                return;
            }
            String safeName = WorkspaceService.sanitizeFileName(q.getOrDefault("fileName", "upload.bin"));
            Optional<DocumentRecord> existing = store.findDocumentByName(wsId, parentId, safeName);
            if (existing.isPresent() && !rbacService.canWrite(user, existing.get().docId())) {
                sendJson(ex, 403, JsonUtil.obj("error", "Không có quyền ghi đè file: " + safeName));
                return;
            }

            String relPath = workspaceService.buildRelativePath(wsId, parentId, safeName);
            Path target = workspaceService.resolveStoragePath(relPath);
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(safeName + ".webtmp");
            long total = 0;
            try (InputStream in = new BufferedInputStream(ex.getRequestBody());
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                byte[] buf = new byte[Protocol.CHUNK_SIZE];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    total += n;
                    if (total > 50L * 1024L * 1024L) {
                        Files.deleteIfExists(tmp);
                        sendJson(ex, 413, JsonUtil.obj("error", "File vượt quá giới hạn 50MB."));
                        return;
                    }
                }
            }
            String sha = SecurityUtils.sha256File(tmp);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            DocType docType = WorkspaceService.detectDocType(safeName);
            DocumentRecord doc;
            if (existing.isPresent()) {
                DocumentRecord old = existing.get();
                doc = store.updateDocument(new DocumentRecord(old.docId(), old.workspaceId(), old.parentDocId(),
                        safeName, docType, WorkspaceService.detectMimeType(docType, safeName),
                        relPath, total, sha, old.currentRevision() + 1, old.ownerId(), false, old.updatedAt()));
            } else {
                doc = store.createDocument(wsId, parentId, safeName, docType,
                        WorkspaceService.detectMimeType(docType, safeName), relPath, total, sha, user.userId());
                PermissionLevel initLvl = store.findPermissionLevelByCode(rbacService.isSystemAdmin(user) ? "OWNER" : "EDITOR").orElseThrow();
                store.upsertPermission(doc.docId(), user.userId(), initLvl.permLevelId(), user.userId());
                PermissionLevel editorLvl = store.findPermissionLevelByCode("EDITOR").orElseThrow();
                for (User u : store.listAllUsers()) {
                    if (u.userId() != user.userId()) {
                        store.upsertPermission(doc.docId(), u.userId(), editorLvl.permLevelId(), user.userId());
                    }
                }
            }
            if (docType == DocType.TEXT || docType == DocType.CODE) {
                String txt = Files.readString(target, StandardCharsets.UTF_8);
                store.createVersion(doc.docId(), doc.currentRevision(), txt, sha,
                        "Upload qua Web bởi " + user.username(), user.userId());
                docManager.reloadFromDisk(doc.docId());
            }
            String ip = ex.getRemoteAddress().getAddress().getHostAddress();
            store.appendAuditLog(user.userId(), doc.docId(), "WEB_UPLOAD", ip,
                    "Upload " + safeName + " (" + total + " bytes, SHA-256=" + sha.substring(0, 12) + "...)");
            wsServer.notifyDirChanged(wsId, parentId, "UPLOAD", safeName, user.username());
            sendJson(ex, 200, JsonUtil.obj("ok", true, "docId", doc.docId(), "fileName", safeName,
                    "fileSize", total, "checksumSha256", sha));
        }

        private void handleStatic(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
            if (path.startsWith("/")) path = path.substring(1);
            Path resolved = webRoot.resolve(path).normalize();
            if (!resolved.startsWith(webRoot) || !Files.exists(resolved) || Files.isDirectory(resolved)) {
                byte[] msg = "404 Not Found".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                ex.sendResponseHeaders(404, msg.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(msg); }
                return;
            }
            String mime = contentTypeFor(resolved.getFileName().toString());
            byte[] bytes = Files.readAllBytes(resolved);
            ex.getResponseHeaders().set("Content-Type", mime);
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
        }

        private String contentTypeFor(String name) {
            String l = name.toLowerCase(Locale.ROOT);
            if (l.endsWith(".html")) return "text/html; charset=utf-8";
            if (l.endsWith(".css")) return "text/css; charset=utf-8";
            if (l.endsWith(".js")) return "application/javascript; charset=utf-8";
            if (l.endsWith(".json")) return "application/json; charset=utf-8";
            if (l.endsWith(".svg")) return "image/svg+xml";
            if (l.endsWith(".png")) return "image/png";
            return "application/octet-stream";
        }

        private void sendJson(HttpExchange ex, int status, Map<String, Object> body) throws IOException {
            byte[] bytes = JsonUtil.stringify(body).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
        }

        private Map<String, String> parseQuery(String raw) {
            Map<String, String> map = new HashMap<>();
            if (raw == null || raw.isBlank()) return map;
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                    String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                    map.put(k, v);
                }
            }
            return map;
        }
    }

    // ===== SinglePortProxy.java (Cloud/Render Single-Port HTTP + WebSocket Multiplexer) =====
    /**
     * Multiplexes both HTTP (Web UI + /api/*) and RFC 6455 WebSocket upgrades onto one public port
     * (e.g., Render's $PORT). Routes Upgrade: websocket (or /ws) to internal WsServer and all other
     * HTTP traffic to internal WebHttpServer transparently.
     */
    public static class SinglePortProxy {
        private final int listenPort;
        private final int webPort;
        private final int wsPort;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        public SinglePortProxy(int listenPort, int webPort, int wsPort) {
            this.listenPort = listenPort;
            this.webPort = webPort;
            this.wsPort = wsPort;
        }

        public void start() throws IOException {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(listenPort));
            running = true;
            pool.submit(() -> {
                while (running) {
                    try {
                        Socket client = serverSocket.accept();
                        client.setTcpNoDelay(true);
                        pool.submit(() -> handle(client));
                    } catch (IOException e) {
                        if (running) System.err.println("[CLOUD] Proxy accept error: " + e.getMessage());
                    }
                }
            });
            System.out.println("[CLOUD] Single-port HTTP+WebSocket Proxy listening on 0.0.0.0:" + getLocalPort()
                    + " (HTTP->" + webPort + ", WS->" + wsPort + ")");
        }

        public int getLocalPort() {
            return serverSocket == null ? listenPort : serverSocket.getLocalPort();
        }

        public void stop() {
            running = false;
            try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
            pool.shutdownNow();
        }

        private void handle(Socket client) {
            Socket backend = null;
            try {
                InputStream cIn = client.getInputStream();
                OutputStream cOut = client.getOutputStream();
                ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
                int p3 = 0, p2 = 0, p1 = 0;
                while (true) {
                    int b = cIn.read();
                    if (b == -1) return;
                    headerBuf.write(b);
                    if (headerBuf.size() > 32768) return;
                    if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
                    p3 = p2; p2 = p1; p1 = b;
                }
                byte[] headerBytes = headerBuf.toByteArray();
                String rawHeaders = new String(headerBytes, StandardCharsets.ISO_8859_1);
                String headersLower = rawHeaders.toLowerCase(Locale.ROOT);
                boolean isWs = headersLower.contains("sec-websocket-key:")
                        || headersLower.matches("(?s).*upgrade:\\s*websocket.*")
                        || headersLower.startsWith("get /ws ")
                        || headersLower.startsWith("get /ws?");

                int targetPort = isWs ? wsPort : webPort;
                byte[] outHeaders = headerBytes;
                if (!isWs) {
                    // Force one HTTP request per proxy socket so keep-alive proxies (Render/Cloudflare/HttpClient)
                    // never send a subsequent Upgrade: websocket request down a socket already bound to HttpServer.
                    StringBuilder sb = new StringBuilder();
                    String[] lines = rawHeaders.split("\r\n");
                    for (String line : lines) {
                        if (line.isEmpty()) continue;
                        if (line.toLowerCase(Locale.ROOT).startsWith("connection:")) continue;
                        sb.append(line).append("\r\n");
                    }
                    sb.append("Connection: close\r\n\r\n");
                    outHeaders = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
                }

                backend = new Socket();
                backend.setTcpNoDelay(true);
                backend.connect(new InetSocketAddress("127.0.0.1", targetPort), 5000);
                OutputStream bOut = backend.getOutputStream();
                InputStream bIn = backend.getInputStream();
                bOut.write(outHeaders);
                bOut.flush();

                final Socket bSock = backend;
                Future<?> c2b = pool.submit(() -> pipe(cIn, bOut, bSock));
                pipe(bIn, cOut, client);
                try { c2b.get(2, TimeUnit.SECONDS); } catch (Exception ignored) {}
            } catch (IOException ignored) {
                // client or backend closed
            } finally {
                try { if (backend != null) backend.close(); } catch (IOException ignored) {}
                try { client.close(); } catch (IOException ignored) {}
            }
        }

        private void pipe(InputStream in, OutputStream out, Socket target) {
            byte[] buf = new byte[16384];
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                }
                try { target.shutdownOutput(); } catch (IOException ignored) {}
            } catch (IOException ignored) {
                // stream ended
            }
        }
    }
}
