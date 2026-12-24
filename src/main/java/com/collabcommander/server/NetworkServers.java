package com.collabcommander.server;

import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferHeader;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.CoreUtils.Protocol.TcpCommand;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.common.OtEngine.OtTransformer;
import com.collabcommander.common.OtEngine.TextDiff;
import com.collabcommander.common.OtEngine.TextOp;
import com.collabcommander.server.DataStore.EmbeddedDataStore;
import com.collabcommander.server.DataStore.JdbcDataStore;
import com.collabcommander.server.DataStore;
import com.collabcommander.server.NetworkServers.*;
import com.collabcommander.server.Services.*;
import java.io.*;
import java.io.IOException;
import java.io.OutputStream;
import java.net.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        public Rfc6455WebSocketServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                      WorkspaceService workspaceService, VersionService versionService,
                                      DocumentSessionManager docManager, PubSubBroker broker) {
            this.port = port;
            this.store = store;
            this.authService = authService;
            this.rbacService = rbacService;
            this.workspaceService = workspaceService;
            this.versionService = versionService;
            this.docManager = docManager;
            this.broker = broker;
        }

        public void start() throws IOException {
            serverSocket = new ServerSocket();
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
            System.out.println("[WS] RFC 6455 WebSocket Server listening on ws://0.0.0.0:" + getLocalPort());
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
                        sendOk(session, Protocol.MSG_DOC_STATE, reqId, JsonUtil.obj(
                                "topic", topic, "docId", docId, "docName", doc.docName(),
                                "docType", doc.docType().name(), "content", snap.content(),
                                "revision", snap.revision(), "permission", perm,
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
                    notifyDirChanged(store.findDocumentById(docId).map(DocumentRecord::workspaceId).orElse(1L),
                            store.findDocumentById(docId).map(DocumentRecord::parentDocId).orElse(null),
                            "VERSION", "v" + v.versionNumber(), user.username());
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
                    if (!rbacService.canRead(user, docId)) {
                        sendError(session, reqId, "Không có quyền xem phân quyền.");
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

        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        public FileTransferServer(int port, DataStore store, AuthService authService, RbacService rbacService,
                                  WorkspaceService workspaceService, DocumentSessionManager docManager,
                                  Rfc6455WebSocketServer wsServer) {
            this.port = port;
            this.store = store;
            this.authService = authService;
            this.rbacService = rbacService;
            this.workspaceService = workspaceService;
            this.docManager = docManager;
            this.wsServer = wsServer;
        }

        public void start() throws IOException {
            serverSocket = new ServerSocket();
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
            System.out.println("[TCP] Concurrent File Transfer Server listening on port " + getLocalPort());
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
                PermissionLevel ownerLvl = store.findPermissionLevelByCode("OWNER").orElseThrow();
                store.upsertPermission(doc.docId(), user.userId(), ownerLvl.permLevelId(), user.userId());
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
}
