package com.collabcommander.server;

import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified 3NF relational repository interface supporting both zero-config EmbeddedDataStore
 * and real MySQL 8.0 JdbcDataStore.
 */
public interface DataStore {
    void init();

    // Roles
    Optional<Role> findRoleByCode(String roleCode);
    Optional<Role> findRoleById(int roleId);

    // Users
    Optional<User> findUserByUsername(String username);
    Optional<User> findUserById(long userId);
    List<User> listAllUsers();
    User createUser(String username, String email, String passwordHash, String fullName, int roleId);

    // Auth Sessions
    void createSession(AuthSession session);
    Optional<AuthSession> findSession(String tokenHash);
    void revokeSession(String tokenHash);

    // Workspaces
    List<Workspace> listWorkspaces();
    Optional<Workspace> findWorkspaceById(long workspaceId);
    Workspace createWorkspace(String name, long ownerId, String storageFolder);

    // Documents
    List<DocumentRecord> listDocuments(long workspaceId, Long parentDocId);
    List<DocumentRecord> listAllActiveDocuments(long workspaceId);
    Optional<DocumentRecord> findDocumentById(long docId);
    Optional<DocumentRecord> findDocumentByName(long workspaceId, Long parentDocId, String name);
    DocumentRecord createDocument(long workspaceId, Long parentDocId, String docName, DocType docType,
                                  String mimeType, String storagePath, long fileSize, String checksumSha256,
                                  long ownerId);
    DocumentRecord updateDocument(DocumentRecord updated);
    void softDeleteDocumentRecursive(long docId);

    // Permission levels & Document permissions
    Optional<PermissionLevel> findPermissionLevelByCode(String permCode);
    Optional<PermissionLevel> findPermissionLevelById(int permLevelId);
    Optional<DocumentPermission> findPermission(long docId, long userId);
    List<DocumentPermission> listPermissionsForDocument(long docId);
    void upsertPermission(long docId, long userId, int permLevelId, long grantedBy);

    // Versions
    List<DocumentVersion> listVersions(long docId);
    Optional<DocumentVersion> findVersionById(long versionId);
    Optional<DocumentVersion> findLatestVersion(long docId);
    DocumentVersion createVersion(long docId, long revisionNumber, String snapshotContent,
                                  String checksumSha256, String commitMessage, long createdBy);

    // Operations (OT log)
    DocumentOperation appendOperation(long docId, Long baseVersionId, long serverRevision,
                                      String opType, int positionIndex, String payloadText,
                                      int deleteLength, long userId);
    List<DocumentOperation> listOperationsSince(long docId, long exclusiveRevision);

    // Whiteboard elements
    List<WhiteboardElement> listWhiteboardElements(long docId);
    void upsertWhiteboardElement(WhiteboardElement element);
    void clearWhiteboardElements(long docId);

    // Audit logs
    void appendAuditLog(Long userId, Long docId, String actionCode, String sourceIp, String detailMessage);
    List<AuditLog> listRecentAuditLogs(int limit);

    String getStorageRoot();
    String getModeName();


    // ===== EmbeddedDataStore.java =====
    /**
     * Zero-config persistent 3NF relational store backed by JSON tables in data/db/.
     * Enforces Foreign Keys, Unique Keys, composite PK (doc_id, user_id), atomic disk writes,
     * and seeds demo data automatically on first launch.
     */
    public static class EmbeddedDataStore implements DataStore {
        private final Path dbDir;
        private final Path storageRoot;
        private final Object lock = new Object();

        private final Map<Integer, Role> roles = new LinkedHashMap<>();
        private final Map<Long, User> users = new LinkedHashMap<>();
        private final Map<String, AuthSession> sessions = new LinkedHashMap<>();
        private final Map<Long, Workspace> workspaces = new LinkedHashMap<>();
        private final Map<Long, DocumentRecord> documents = new LinkedHashMap<>();
        private final Map<Integer, PermissionLevel> permLevels = new LinkedHashMap<>();
        private final Map<String, DocumentPermission> docPerms = new LinkedHashMap<>();
        private final Map<Long, DocumentVersion> versions = new LinkedHashMap<>();
        private final Map<Long, DocumentOperation> operations = new LinkedHashMap<>();
        private final Map<String, WhiteboardElement> wbElements = new LinkedHashMap<>();
        private final List<AuditLog> auditLogs = new ArrayList<>();

        private final AtomicLong userSeq = new AtomicLong(1);
        private final AtomicLong wsSeq = new AtomicLong(1);
        private final AtomicLong docSeq = new AtomicLong(1);
        private final AtomicLong verSeq = new AtomicLong(1);
        private final AtomicLong opSeq = new AtomicLong(1);
        private final AtomicLong wbSeq = new AtomicLong(1);
        private final AtomicLong auditSeq = new AtomicLong(1);

        public EmbeddedDataStore(String dbDirPath, String storageRootPath) {
            this.dbDir = Paths.get(dbDirPath);
            this.storageRoot = Paths.get(storageRootPath);
        }

        @Override
        public String getStorageRoot() {
            return storageRoot.toString();
        }

        @Override
        public String getModeName() {
            return "embedded-3nf (" + dbDir + ")";
        }

        @Override
        public void init() {
            synchronized (lock) {
                try {
                    Files.createDirectories(dbDir);
                    Files.createDirectories(storageRoot);
                    Path stateFile = dbDir.resolve("collab_3nf.json");
                    if (Files.exists(stateFile)) {
                        loadFromDisk(stateFile);
                    } else {
                        seedInitialData();
                        persistToDisk();
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Failed to initialize EmbeddedDataStore", e);
                }
            }
        }

        private void seedInitialData() throws IOException {
            roles.put(1, new Role(1, "ADMIN", "Quản trị hệ thống"));
            roles.put(2, new Role(2, "MEMBER", "Thành viên cộng tác"));

            permLevels.put(1, new PermissionLevel(1, "OWNER", true, true, true, true));
            permLevels.put(2, new PermissionLevel(2, "EDITOR", true, true, false, false));
            permLevels.put(3, new PermissionLevel(3, "VIEWER", true, false, false, false));

            User admin = createUserInternal("admin", "admin@collab.local", SecurityUtils.hashPassword("admin123"), "Quản trị viên", 1);
            User hieu = createUserInternal("hieu", "hieu@collab.local", SecurityUtils.hashPassword("hieu123"), "Hiệu", 2);
            User cuong = createUserInternal("cuong", "cuong@collab.local", SecurityUtils.hashPassword("cuong123"), "Cường", 2);
            User hau = createUserInternal("hau", "hau@collab.local", SecurityUtils.hashPassword("hau123"), "Hậu", 2);

            Workspace ws = new Workspace(wsSeq.getAndIncrement(), "Shared Lab CMP180", admin.userId(), "ws_shared_cmp180", now());
            workspaces.put(ws.workspaceId(), ws);
            Path wsPath = storageRoot.resolve(ws.storageFolder());
            Files.createDirectories(wsPath);
            Files.createDirectories(wsPath.resolve("tai-lieu-nhom"));

            DocumentRecord folder = createDocInternal(ws.workspaceId(), null, "tai-lieu-nhom", DocType.FOLDER,
                    "inode/directory", "ws_shared_cmp180/tai-lieu-nhom", 0, "", admin.userId(), 0);

            String sampleJava = """
                    package demo;

                    import java.net.*;
                    import java.io.*;

                    // File mẫu cộng tác thời gian thực - CMP180 Lập trình mạng
                    public class EchoServerDemo {
                        public static void main(String[] args) throws IOException {
                            int port = 2007;
                            try (ServerSocket server = new ServerSocket(port)) {
                                System.out.println("Server đang lắng nghe cổng " + port);
                                while (true) {
                                    Socket client = server.accept();
                                    new Thread(() -> handleClient(client)).start();
                                }
                            }
                        }

                        private static void handleClient(Socket s) {
                            System.out.println("Kết nối từ: " + s.getInetAddress());
                        }
                    }
                    """;
            Path javaFile = wsPath.resolve("MainDemo.java");
            Files.writeString(javaFile, sampleJava, StandardCharsets.UTF_8);
            DocumentRecord javaDoc = createDocInternal(ws.workspaceId(), null, "MainDemo.java", DocType.CODE,
                    "text/x-java-source", "ws_shared_cmp180/MainDemo.java",
                    sampleJava.getBytes(StandardCharsets.UTF_8).length, SecurityUtils.sha256String(sampleJava), admin.userId(), 1);
            createVersionInternal(javaDoc.docId(), 1, sampleJava, SecurityUtils.sha256String(sampleJava), "Phiên bản khởi tạo mẫu", admin.userId());

            String samplePlan = """
                    KẾ HOẠCH ĐỒ ÁN: COLLABCOMMANDER (CMP180)
                    ==========================================
                    1. Quản lý & đồng bộ file 2 khung kiểu Total Commander (Local <-> Server).
                    2. Truyền file qua TCP Socket (chunk 64KB, kiểm tra SHA-256).
                    3. Tự động tìm Server trong LAN bằng Multicast (239.255.10.10:9888).
                    4. Trạng thái online & con trỏ trực tuyến qua UDP Socket (9876).
                    5. Cộng tác văn bản/code thời gian thực qua WebSocket (RFC 6455) + OT + Pub/Sub.
                    6. Quản lý xung đột, lịch sử phiên bản, Diff và Rollback.
                    7. Bảo mật PBKDF2 + Token + phân quyền RBAC (OWNER / EDITOR / VIEWER).
                    8. Cơ sở dữ liệu 11 bảng đạt chuẩn 3NF.
                    """;
            Path planFile = wsPath.resolve("KeHoachDoAn.txt");
            Files.writeString(planFile, samplePlan, StandardCharsets.UTF_8);
            DocumentRecord planDoc = createDocInternal(ws.workspaceId(), null, "KeHoachDoAn.txt", DocType.TEXT,
                    "text/plain", "ws_shared_cmp180/KeHoachDoAn.txt",
                    samplePlan.getBytes(StandardCharsets.UTF_8).length, SecurityUtils.sha256String(samplePlan), admin.userId(), 1);
            createVersionInternal(planDoc.docId(), 1, samplePlan, SecurityUtils.sha256String(samplePlan), "Khởi tạo kế hoạch nhóm", admin.userId());

            DocumentRecord wbDoc = createDocInternal(ws.workspaceId(), null, "SoDoKienTruc.wb", DocType.WHITEBOARD,
                    "application/x-whiteboard", "ws_shared_cmp180/SoDoKienTruc.wb", 0, "", admin.userId(), 0);

            String sampleNote = "Thư mục này chứa tài liệu chung của nhóm.\nBạn có thể kéo/copy file từ khung Local sang bằng phím F5!\n";
            Path noteFile = wsPath.resolve("tai-lieu-nhom").resolve("HuongDan.txt");
            Files.writeString(noteFile, sampleNote, StandardCharsets.UTF_8);
            DocumentRecord noteDoc = createDocInternal(ws.workspaceId(), folder.docId(), "HuongDan.txt", DocType.TEXT,
                    "text/plain", "ws_shared_cmp180/tai-lieu-nhom/HuongDan.txt",
                    sampleNote.getBytes(StandardCharsets.UTF_8).length, SecurityUtils.sha256String(sampleNote), admin.userId(), 1);
            createVersionInternal(noteDoc.docId(), 1, sampleNote, SecurityUtils.sha256String(sampleNote), "Hướng dẫn sử dụng", admin.userId());

            // Seed whiteboard initial diagram boxes
            WhiteboardElement r1 = new WhiteboardElement(wbSeq.getAndIncrement(), wbDoc.docId(), "seed-rect-client",
                    ShapeType.RECT, JsonUtil.stringify(JsonUtil.obj("x1", 60, "y1", 120, "x2", 270, "y2", 220)),
                    "#1D4ED8", 3, false, admin.userId(), now());
            WhiteboardElement t1 = new WhiteboardElement(wbSeq.getAndIncrement(), wbDoc.docId(), "seed-text-client",
                    ShapeType.TEXT, JsonUtil.stringify(JsonUtil.obj("x1", 84, "y1", 175, "text", "Total Commander Client")),
                    "#0F172A", 2, false, admin.userId(), now());
            WhiteboardElement r2 = new WhiteboardElement(wbSeq.getAndIncrement(), wbDoc.docId(), "seed-rect-server",
                    ShapeType.RECT, JsonUtil.stringify(JsonUtil.obj("x1", 400, "y1", 120, "x2", 610, "y2", 220)),
                    "#047857", 3, false, admin.userId(), now());
            WhiteboardElement t2 = new WhiteboardElement(wbSeq.getAndIncrement(), wbDoc.docId(), "seed-text-server",
                    ShapeType.TEXT, JsonUtil.stringify(JsonUtil.obj("x1", 428, "y1", 175, "text", "WS + OT + TCP Server")),
                    "#0F172A", 2, false, admin.userId(), now());
            WhiteboardElement l1 = new WhiteboardElement(wbSeq.getAndIncrement(), wbDoc.docId(), "seed-line-link",
                    ShapeType.LINE, JsonUtil.stringify(JsonUtil.obj("x1", 270, "y1", 170, "x2", 400, "y2", 170)),
                    "#D97706", 3, false, admin.userId(), now());
            for (WhiteboardElement el : List.of(r1, t1, r2, t2, l1)) {
                wbElements.put(el.elementUuid(), el);
            }

            // Seed RBAC permissions
            for (DocumentRecord d : List.of(folder, javaDoc, planDoc, wbDoc, noteDoc)) {
                docPerms.put(permKey(d.docId(), admin.userId()), new DocumentPermission(d.docId(), admin.userId(), 1, admin.userId(), now()));
                docPerms.put(permKey(d.docId(), hieu.userId()), new DocumentPermission(d.docId(), hieu.userId(), 2, admin.userId(), now()));
                docPerms.put(permKey(d.docId(), cuong.userId()), new DocumentPermission(d.docId(), cuong.userId(), 2, admin.userId(), now()));
                docPerms.put(permKey(d.docId(), hau.userId()), new DocumentPermission(d.docId(), hau.userId(), 3, admin.userId(), now()));
            }

            auditLogs.add(new AuditLog(auditSeq.getAndIncrement(), admin.userId(), null, "SYSTEM_INIT",
                    "127.0.0.1", "Khởi tạo dữ liệu mẫu chuẩn 3NF thành công", now()));
        }

        private User createUserInternal(String username, String email, String hash, String fullName, int roleId) {
            User u = new User(userSeq.getAndIncrement(), username, email, hash, fullName, roleId, true, now());
            users.put(u.userId(), u);
            return u;
        }

        private DocumentRecord createDocInternal(long wsId, Long parentId, String name, DocType type,
                                                 String mime, String path, long size, String sha, long ownerId, long rev) {
            DocumentRecord d = new DocumentRecord(docSeq.getAndIncrement(), wsId, parentId, name, type,
                    mime, path, size, sha, rev, ownerId, false, now());
            documents.put(d.docId(), d);
            return d;
        }

        private DocumentVersion createVersionInternal(long docId, long rev, String content, String sha, String msg, long by) {
            int nextNum = (int) versions.values().stream().filter(v -> v.docId() == docId).count() + 1;
            DocumentVersion v = new DocumentVersion(verSeq.getAndIncrement(), docId, nextNum, rev, content, sha, msg, by, now());
            versions.put(v.versionId(), v);
            return v;
        }

        private void persistToDisk() {
            try {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("seq", JsonUtil.obj(
                        "user", userSeq.get(), "ws", wsSeq.get(), "doc", docSeq.get(),
                        "ver", verSeq.get(), "op", opSeq.get(), "wb", wbSeq.get(), "audit", auditSeq.get()
                ));
                root.put("roles", roles.values().stream().map(r -> JsonUtil.obj("id", r.roleId(), "code", r.roleCode(), "name", r.roleName())).toList());
                root.put("permLevels", permLevels.values().stream().map(p -> JsonUtil.obj(
                        "id", p.permLevelId(), "code", p.permCode(),
                        "r", p.canRead(), "w", p.canWrite(), "s", p.canShare(), "d", p.canDelete())).toList());
                root.put("users", users.values().stream().map(u -> JsonUtil.obj(
                        "id", u.userId(), "username", u.username(), "email", u.email(),
                        "hash", u.passwordHash(), "fullName", u.fullName(), "roleId", u.roleId(),
                        "active", u.active(), "createdAt", u.createdAt())).toList());
                root.put("sessions", sessions.values().stream().map(s -> JsonUtil.obj(
                        "hash", s.tokenHash(), "userId", s.userId(), "ip", s.clientIp(),
                        "exp", s.expiresAtEpochMs(), "revoked", s.revoked())).toList());
                root.put("workspaces", workspaces.values().stream().map(w -> JsonUtil.obj(
                        "id", w.workspaceId(), "name", w.name(), "ownerId", w.ownerId(),
                        "folder", w.storageFolder(), "createdAt", w.createdAt())).toList());
                root.put("documents", documents.values().stream().map(d -> JsonUtil.obj(
                        "id", d.docId(), "wsId", d.workspaceId(), "parentId", d.parentDocId(),
                        "name", d.docName(), "type", d.docType().name(), "mime", d.mimeType(),
                        "path", d.storagePath(), "size", d.fileSize(), "sha", d.checksumSha256(),
                        "rev", d.currentRevision(), "ownerId", d.ownerId(), "deleted", d.deleted(),
                        "updatedAt", d.updatedAt())).toList());
                root.put("docPerms", docPerms.values().stream().map(p -> JsonUtil.obj(
                        "docId", p.docId(), "userId", p.userId(), "levelId", p.permLevelId(),
                        "grantedBy", p.grantedBy(), "grantedAt", p.grantedAt())).toList());
                root.put("versions", versions.values().stream().map(v -> JsonUtil.obj(
                        "id", v.versionId(), "docId", v.docId(), "num", v.versionNumber(),
                        "rev", v.revisionNumber(), "content", v.snapshotContent(),
                        "sha", v.checksumSha256(), "msg", v.commitMessage(),
                        "by", v.createdBy(), "at", v.createdAt())).toList());
                root.put("operations", operations.values().stream().map(o -> JsonUtil.obj(
                        "id", o.opId(), "docId", o.docId(), "baseVerId", o.baseVersionId(),
                        "rev", o.serverRevision(), "type", o.opType(), "pos", o.positionIndex(),
                        "text", o.payloadText(), "delLen", o.deleteLength(),
                        "userId", o.userId(), "at", o.createdAt())).toList());
                root.put("whiteboard", wbElements.values().stream().map(e -> JsonUtil.obj(
                        "id", e.elementId(), "docId", e.docId(), "uuid", e.elementUuid(),
                        "type", e.shapeType().name(), "geo", e.geometryJson(), "color", e.strokeColor(),
                        "width", e.strokeWidth(), "deleted", e.deleted(),
                        "by", e.createdBy(), "at", e.updatedAt())).toList());
                root.put("auditLogs", auditLogs.stream().map(a -> JsonUtil.obj(
                        "id", a.logId(), "userId", a.userId(), "docId", a.docId(),
                        "action", a.actionCode(), "ip", a.sourceIp(), "detail", a.detailMessage(),
                        "at", a.createdAt())).toList());

                Path tmp = dbDir.resolve("collab_3nf.json.tmp");
                Path target = dbDir.resolve("collab_3nf.json");
                Files.writeString(tmp, JsonUtil.stringify(root), StandardCharsets.UTF_8);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                try {
                    Path tmp = dbDir.resolve("collab_3nf.json.tmp");
                    Path target = dbDir.resolve("collab_3nf.json");
                    if (Files.exists(tmp)) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException ex) {
                    throw new IllegalStateException("Failed to persist EmbeddedDataStore", ex);
                }
            }
        }

        @SuppressWarnings("unchecked")
        private void loadFromDisk(Path stateFile) throws IOException {
            Map<String, Object> root = JsonUtil.parseObject(Files.readString(stateFile, StandardCharsets.UTF_8));
            Map<String, Object> seq = (Map<String, Object>) root.get("seq");
            if (seq != null) {
                userSeq.set(JsonUtil.getLong(seq, "user", 1));
                wsSeq.set(JsonUtil.getLong(seq, "ws", 1));
                docSeq.set(JsonUtil.getLong(seq, "doc", 1));
                verSeq.set(JsonUtil.getLong(seq, "ver", 1));
                opSeq.set(JsonUtil.getLong(seq, "op", 1));
                wbSeq.set(JsonUtil.getLong(seq, "wb", 1));
                auditSeq.set(JsonUtil.getLong(seq, "audit", 1));
            }
            for (Object o : (List<Object>) root.getOrDefault("roles", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                int id = JsonUtil.getInt(m, "id", 0);
                roles.put(id, new Role(id, JsonUtil.getString(m, "code", ""), JsonUtil.getString(m, "name", "")));
            }
            for (Object o : (List<Object>) root.getOrDefault("permLevels", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                int id = JsonUtil.getInt(m, "id", 0);
                permLevels.put(id, new PermissionLevel(id, JsonUtil.getString(m, "code", ""),
                        JsonUtil.getBoolean(m, "r", false), JsonUtil.getBoolean(m, "w", false),
                        JsonUtil.getBoolean(m, "s", false), JsonUtil.getBoolean(m, "d", false)));
            }
            for (Object o : (List<Object>) root.getOrDefault("users", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                long id = JsonUtil.getLong(m, "id", 0);
                users.put(id, new User(id, JsonUtil.getString(m, "username", ""), JsonUtil.getString(m, "email", ""),
                        JsonUtil.getString(m, "hash", ""), JsonUtil.getString(m, "fullName", ""),
                        JsonUtil.getInt(m, "roleId", 2), JsonUtil.getBoolean(m, "active", true),
                        JsonUtil.getString(m, "createdAt", now())));
            }
            for (Object o : (List<Object>) root.getOrDefault("sessions", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                String h = JsonUtil.getString(m, "hash", "");
                sessions.put(h, new AuthSession(h, JsonUtil.getLong(m, "userId", 0),
                        JsonUtil.getString(m, "ip", ""), JsonUtil.getLong(m, "exp", 0),
                        JsonUtil.getBoolean(m, "revoked", false)));
            }
            for (Object o : (List<Object>) root.getOrDefault("workspaces", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                long id = JsonUtil.getLong(m, "id", 0);
                workspaces.put(id, new Workspace(id, JsonUtil.getString(m, "name", ""),
                        JsonUtil.getLong(m, "ownerId", 0), JsonUtil.getString(m, "folder", ""),
                        JsonUtil.getString(m, "createdAt", now())));
            }
            for (Object o : (List<Object>) root.getOrDefault("documents", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                long id = JsonUtil.getLong(m, "id", 0);
                Long parentId = m.get("parentId") == null ? null : JsonUtil.getLong(m, "parentId", 0);
                documents.put(id, new DocumentRecord(id, JsonUtil.getLong(m, "wsId", 0), parentId,
                        JsonUtil.getString(m, "name", ""), DocType.valueOf(JsonUtil.getString(m, "type", "BINARY")),
                        JsonUtil.getString(m, "mime", "application/octet-stream"),
                        m.get("path") == null ? null : JsonUtil.getString(m, "path", ""),
                        JsonUtil.getLong(m, "size", 0), JsonUtil.getString(m, "sha", ""),
                        JsonUtil.getLong(m, "rev", 0), JsonUtil.getLong(m, "ownerId", 0),
                        JsonUtil.getBoolean(m, "deleted", false), JsonUtil.getString(m, "updatedAt", now())));
            }
            for (Object o : (List<Object>) root.getOrDefault("docPerms", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                DocumentPermission p = new DocumentPermission(JsonUtil.getLong(m, "docId", 0),
                        JsonUtil.getLong(m, "userId", 0), JsonUtil.getInt(m, "levelId", 3),
                        JsonUtil.getLong(m, "grantedBy", 0), JsonUtil.getString(m, "grantedAt", now()));
                docPerms.put(permKey(p.docId(), p.userId()), p);
            }
            for (Object o : (List<Object>) root.getOrDefault("versions", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                long id = JsonUtil.getLong(m, "id", 0);
                versions.put(id, new DocumentVersion(id, JsonUtil.getLong(m, "docId", 0),
                        JsonUtil.getInt(m, "num", 1), JsonUtil.getLong(m, "rev", 0),
                        JsonUtil.getString(m, "content", ""), JsonUtil.getString(m, "sha", ""),
                        JsonUtil.getString(m, "msg", ""), JsonUtil.getLong(m, "by", 0),
                        JsonUtil.getString(m, "at", now())));
            }
            for (Object o : (List<Object>) root.getOrDefault("operations", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                long id = JsonUtil.getLong(m, "id", 0);
                Long baseVerId = m.get("baseVerId") == null ? null : JsonUtil.getLong(m, "baseVerId", 0);
                operations.put(id, new DocumentOperation(id, JsonUtil.getLong(m, "docId", 0), baseVerId,
                        JsonUtil.getLong(m, "rev", 0), JsonUtil.getString(m, "type", "INSERT"),
                        JsonUtil.getInt(m, "pos", 0), JsonUtil.getString(m, "text", ""),
                        JsonUtil.getInt(m, "delLen", 0), JsonUtil.getLong(m, "userId", 0),
                        JsonUtil.getString(m, "at", now())));
            }
            for (Object o : (List<Object>) root.getOrDefault("whiteboard", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                WhiteboardElement el = new WhiteboardElement(JsonUtil.getLong(m, "id", 0),
                        JsonUtil.getLong(m, "docId", 0), JsonUtil.getString(m, "uuid", ""),
                        ShapeType.valueOf(JsonUtil.getString(m, "type", "PEN")),
                        JsonUtil.getString(m, "geo", "{}"), JsonUtil.getString(m, "color", "#1D4ED8"),
                        JsonUtil.getInt(m, "width", 2), JsonUtil.getBoolean(m, "deleted", false),
                        JsonUtil.getLong(m, "by", 0), JsonUtil.getString(m, "at", now()));
                wbElements.put(el.elementUuid(), el);
            }
            for (Object o : (List<Object>) root.getOrDefault("auditLogs", List.of())) {
                Map<String, Object> m = (Map<String, Object>) o;
                Long uid = m.get("userId") == null ? null : JsonUtil.getLong(m, "userId", 0);
                Long did = m.get("docId") == null ? null : JsonUtil.getLong(m, "docId", 0);
                auditLogs.add(new AuditLog(JsonUtil.getLong(m, "id", 0), uid, did,
                        JsonUtil.getString(m, "action", ""), JsonUtil.getString(m, "ip", ""),
                        JsonUtil.getString(m, "detail", ""), JsonUtil.getString(m, "at", now())));
            }
        }

        private static String permKey(long docId, long userId) {
            return docId + ":" + userId;
        }

        private static String now() {
            return Instant.now().toString();
        }

        @Override
        public Optional<Role> findRoleByCode(String roleCode) {
            synchronized (lock) {
                return roles.values().stream().filter(r -> r.roleCode().equalsIgnoreCase(roleCode)).findFirst();
            }
        }

        @Override
        public Optional<Role> findRoleById(int roleId) {
            synchronized (lock) {
                return Optional.ofNullable(roles.get(roleId));
            }
        }

        @Override
        public Optional<User> findUserByUsername(String username) {
            synchronized (lock) {
                return users.values().stream().filter(u -> u.username().equalsIgnoreCase(username)).findFirst();
            }
        }

        @Override
        public Optional<User> findUserById(long userId) {
            synchronized (lock) {
                return Optional.ofNullable(users.get(userId));
            }
        }

        @Override
        public List<User> listAllUsers() {
            synchronized (lock) {
                return new ArrayList<>(users.values());
            }
        }

        @Override
        public User createUser(String username, String email, String passwordHash, String fullName, int roleId) {
            synchronized (lock) {
                if (!roles.containsKey(roleId)) throw new IllegalArgumentException("FK violation: role_id=" + roleId);
                if (users.values().stream().anyMatch(u -> u.username().equalsIgnoreCase(username))) {
                    throw new IllegalArgumentException("Tên đăng nhập đã tồn tại: " + username);
                }
                if (users.values().stream().anyMatch(u -> u.email().equalsIgnoreCase(email))) {
                    throw new IllegalArgumentException("Email đã tồn tại: " + email);
                }
                User u = createUserInternal(username, email, passwordHash, fullName, roleId);
                persistToDisk();
                return u;
            }
        }

        @Override
        public void createSession(AuthSession session) {
            synchronized (lock) {
                if (!users.containsKey(session.userId())) throw new IllegalArgumentException("FK violation: user_id");
                sessions.put(session.tokenHash(), session);
                persistToDisk();
            }
        }

        @Override
        public Optional<AuthSession> findSession(String tokenHash) {
            synchronized (lock) {
                return Optional.ofNullable(sessions.get(tokenHash));
            }
        }

        @Override
        public void revokeSession(String tokenHash) {
            synchronized (lock) {
                AuthSession s = sessions.get(tokenHash);
                if (s != null) {
                    sessions.put(tokenHash, new AuthSession(s.tokenHash(), s.userId(), s.clientIp(), s.expiresAtEpochMs(), true));
                    persistToDisk();
                }
            }
        }

        @Override
        public List<Workspace> listWorkspaces() {
            synchronized (lock) {
                return new ArrayList<>(workspaces.values());
            }
        }

        @Override
        public Optional<Workspace> findWorkspaceById(long workspaceId) {
            synchronized (lock) {
                return Optional.ofNullable(workspaces.get(workspaceId));
            }
        }

        @Override
        public Workspace createWorkspace(String name, long ownerId, String storageFolder) {
            synchronized (lock) {
                if (!users.containsKey(ownerId)) throw new IllegalArgumentException("FK violation: owner_id");
                Workspace ws = new Workspace(wsSeq.getAndIncrement(), name, ownerId, storageFolder, now());
                workspaces.put(ws.workspaceId(), ws);
                persistToDisk();
                return ws;
            }
        }

        @Override
        public List<DocumentRecord> listDocuments(long workspaceId, Long parentDocId) {
            synchronized (lock) {
                return documents.values().stream()
                        .filter(d -> !d.deleted() && d.workspaceId() == workspaceId && Objects.equals(d.parentDocId(), parentDocId))
                        .sorted(Comparator
                                .comparing((DocumentRecord d) -> d.docType() != DocType.FOLDER)
                                .thenComparing(d -> d.docName().toLowerCase()))
                        .toList();
            }
        }

        @Override
        public List<DocumentRecord> listAllActiveDocuments(long workspaceId) {
            synchronized (lock) {
                return documents.values().stream()
                        .filter(d -> !d.deleted() && d.workspaceId() == workspaceId)
                        .toList();
            }
        }

        @Override
        public Optional<DocumentRecord> findDocumentById(long docId) {
            synchronized (lock) {
                DocumentRecord d = documents.get(docId);
                return (d == null || d.deleted()) ? Optional.empty() : Optional.of(d);
            }
        }

        @Override
        public Optional<DocumentRecord> findDocumentByName(long workspaceId, Long parentDocId, String name) {
            synchronized (lock) {
                return documents.values().stream()
                        .filter(d -> !d.deleted() && d.workspaceId() == workspaceId
                                && Objects.equals(d.parentDocId(), parentDocId)
                                && d.docName().equalsIgnoreCase(name))
                        .findFirst();
            }
        }

        @Override
        public DocumentRecord createDocument(long workspaceId, Long parentDocId, String docName, DocType docType,
                                             String mimeType, String storagePath, long fileSize, String checksumSha256,
                                             long ownerId) {
            synchronized (lock) {
                if (!workspaces.containsKey(workspaceId)) throw new IllegalArgumentException("FK violation: workspace_id");
                if (parentDocId != null && !documents.containsKey(parentDocId)) {
                    throw new IllegalArgumentException("FK violation: parent_doc_id");
                }
                if (!users.containsKey(ownerId)) throw new IllegalArgumentException("FK violation: owner_id");
                DocumentRecord d = createDocInternal(workspaceId, parentDocId, docName, docType, mimeType, storagePath,
                        fileSize, checksumSha256, ownerId, 0);
                persistToDisk();
                return d;
            }
        }

        @Override
        public DocumentRecord updateDocument(DocumentRecord updated) {
            synchronized (lock) {
                DocumentRecord saved = new DocumentRecord(
                        updated.docId(), updated.workspaceId(), updated.parentDocId(), updated.docName(),
                        updated.docType(), updated.mimeType(), updated.storagePath(), updated.fileSize(),
                        updated.checksumSha256(), updated.currentRevision(), updated.ownerId(),
                        updated.deleted(), now()
                );
                documents.put(saved.docId(), saved);
                persistToDisk();
                return saved;
            }
        }

        @Override
        public void softDeleteDocumentRecursive(long docId) {
            synchronized (lock) {
                markDeleted(docId);
                persistToDisk();
            }
        }

        private void markDeleted(long docId) {
            DocumentRecord d = documents.get(docId);
            if (d == null || d.deleted()) return;
            documents.put(docId, new DocumentRecord(d.docId(), d.workspaceId(), d.parentDocId(), d.docName(),
                    d.docType(), d.mimeType(), d.storagePath(), d.fileSize(), d.checksumSha256(),
                    d.currentRevision(), d.ownerId(), true, now()));
            List<Long> children = documents.values().stream()
                    .filter(c -> !c.deleted() && Objects.equals(c.parentDocId(), docId))
                    .map(DocumentRecord::docId)
                    .toList();
            for (Long childId : children) {
                markDeleted(childId);
            }
        }

        @Override
        public Optional<PermissionLevel> findPermissionLevelByCode(String permCode) {
            synchronized (lock) {
                return permLevels.values().stream().filter(p -> p.permCode().equalsIgnoreCase(permCode)).findFirst();
            }
        }

        @Override
        public Optional<PermissionLevel> findPermissionLevelById(int permLevelId) {
            synchronized (lock) {
                return Optional.ofNullable(permLevels.get(permLevelId));
            }
        }

        @Override
        public Optional<DocumentPermission> findPermission(long docId, long userId) {
            synchronized (lock) {
                return Optional.ofNullable(docPerms.get(permKey(docId, userId)));
            }
        }

        @Override
        public List<DocumentPermission> listPermissionsForDocument(long docId) {
            synchronized (lock) {
                return docPerms.values().stream().filter(p -> p.docId() == docId).toList();
            }
        }

        @Override
        public void upsertPermission(long docId, long userId, int permLevelId, long grantedBy) {
            synchronized (lock) {
                if (!documents.containsKey(docId)) throw new IllegalArgumentException("FK violation: doc_id");
                if (!users.containsKey(userId)) throw new IllegalArgumentException("FK violation: user_id");
                if (!permLevels.containsKey(permLevelId)) throw new IllegalArgumentException("FK violation: perm_level_id");
                docPerms.put(permKey(docId, userId), new DocumentPermission(docId, userId, permLevelId, grantedBy, now()));
                persistToDisk();
            }
        }

        @Override
        public List<DocumentVersion> listVersions(long docId) {
            synchronized (lock) {
                return versions.values().stream()
                        .filter(v -> v.docId() == docId)
                        .sorted(Comparator.comparingInt(DocumentVersion::versionNumber).reversed())
                        .toList();
            }
        }

        @Override
        public Optional<DocumentVersion> findVersionById(long versionId) {
            synchronized (lock) {
                return Optional.ofNullable(versions.get(versionId));
            }
        }

        @Override
        public Optional<DocumentVersion> findLatestVersion(long docId) {
            synchronized (lock) {
                return versions.values().stream()
                        .filter(v -> v.docId() == docId)
                        .max(Comparator.comparingInt(DocumentVersion::versionNumber));
            }
        }

        @Override
        public DocumentVersion createVersion(long docId, long revisionNumber, String snapshotContent,
                                             String checksumSha256, String commitMessage, long createdBy) {
            synchronized (lock) {
                if (!documents.containsKey(docId)) throw new IllegalArgumentException("FK violation: doc_id");
                DocumentVersion v = createVersionInternal(docId, revisionNumber, snapshotContent, checksumSha256, commitMessage, createdBy);
                persistToDisk();
                return v;
            }
        }

        @Override
        public DocumentOperation appendOperation(long docId, Long baseVersionId, long serverRevision,
                                                 String opType, int positionIndex, String payloadText,
                                                 int deleteLength, long userId) {
            synchronized (lock) {
                boolean dup = operations.values().stream()
                        .anyMatch(o -> o.docId() == docId && o.serverRevision() == serverRevision);
                if (dup) {
                    throw new IllegalArgumentException("UK violation: (doc_id, server_revision)=" + docId + "," + serverRevision);
                }
                DocumentOperation op = new DocumentOperation(opSeq.getAndIncrement(), docId, baseVersionId,
                        serverRevision, opType, positionIndex, payloadText, deleteLength, userId, now());
                operations.put(op.opId(), op);
                persistToDisk();
                return op;
            }
        }

        @Override
        public List<DocumentOperation> listOperationsSince(long docId, long exclusiveRevision) {
            synchronized (lock) {
                return operations.values().stream()
                        .filter(o -> o.docId() == docId && o.serverRevision() > exclusiveRevision)
                        .sorted(Comparator.comparingLong(DocumentOperation::serverRevision))
                        .toList();
            }
        }

        @Override
        public List<WhiteboardElement> listWhiteboardElements(long docId) {
            synchronized (lock) {
                return wbElements.values().stream()
                        .filter(e -> e.docId() == docId && !e.deleted())
                        .sorted(Comparator.comparingLong(WhiteboardElement::elementId))
                        .toList();
            }
        }

        @Override
        public void upsertWhiteboardElement(WhiteboardElement el) {
            synchronized (lock) {
                WhiteboardElement existing = wbElements.get(el.elementUuid());
                long id = existing != null ? existing.elementId() : wbSeq.getAndIncrement();
                wbElements.put(el.elementUuid(), new WhiteboardElement(id, el.docId(), el.elementUuid(),
                        el.shapeType(), el.geometryJson(), el.strokeColor(), el.strokeWidth(),
                        el.deleted(), el.createdBy(), now()));
                persistToDisk();
            }
        }

        @Override
        public void clearWhiteboardElements(long docId) {
            synchronized (lock) {
                for (Map.Entry<String, WhiteboardElement> e : wbElements.entrySet()) {
                    WhiteboardElement w = e.getValue();
                    if (w.docId() == docId && !w.deleted()) {
                        e.setValue(new WhiteboardElement(w.elementId(), w.docId(), w.elementUuid(), w.shapeType(),
                                w.geometryJson(), w.strokeColor(), w.strokeWidth(), true, w.createdBy(), now()));
                    }
                }
                persistToDisk();
            }
        }

        @Override
        public void appendAuditLog(Long userId, Long docId, String actionCode, String sourceIp, String detailMessage) {
            synchronized (lock) {
                auditLogs.add(new AuditLog(auditSeq.getAndIncrement(), userId, docId, actionCode, sourceIp, detailMessage, now()));
                if (auditLogs.size() > 1000) {
                    auditLogs.remove(0);
                }
                persistToDisk();
            }
        }

        @Override
        public List<AuditLog> listRecentAuditLogs(int limit) {
            synchronized (lock) {
                List<AuditLog> copy = new ArrayList<>();
                for (int i = auditLogs.size() - 1; i >= 0 && copy.size() < limit; i--) {
                    copy.add(auditLogs.get(i));
                }
                return copy;
            }
        }
    }

    // ===== JdbcDataStore.java =====
    /**
     * Real JDBC SQL implementation of DataStore for MySQL 8.0+ and Microsoft SQL Server.
     * Activated by setting db.mode=jdbc in config/db.properties and adding the JDBC driver JAR.
     */
    public static class JdbcDataStore implements DataStore {
        private final String driver;
        private final String url;
        private final String user;
        private final String password;
        private final String storageRoot;

        public JdbcDataStore(String driver, String url, String user, String password, String storageRoot) {
            this.driver = driver;
            this.url = url;
            this.user = user;
            this.password = password;
            this.storageRoot = storageRoot;
        }

        private Connection getConnection() throws SQLException {
            if (user == null || user.isBlank()) {
                return DriverManager.getConnection(url);
            }
            return DriverManager.getConnection(url, user, password == null ? "" : password);
        }

        @Override
        public void init() {
            try {
                Class.forName(driver);
                Files.createDirectories(Paths.get(storageRoot));
                try (Connection conn = getConnection()) {
                    if (conn.isClosed()) throw new SQLException("Connection is closed");
                }
                for (Workspace ws : listWorkspaces()) {
                    Files.createDirectories(Paths.get(storageRoot).resolve(ws.storageFolder()));
                }
            } catch (Exception e) {
                throw new IllegalStateException("Cannot connect JDBC MySQL DataStore (" + url + "): " + e.getMessage(), e);
            }
        }

        @Override
        public String getStorageRoot() {
            return storageRoot;
        }

        @Override
        public String getModeName() {
            return "jdbc (" + url + ")";
        }

        @Override
        public Optional<Role> findRoleByCode(String roleCode) {
            String sql = "SELECT role_id, role_code, role_name FROM roles WHERE role_code = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, roleCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(new Role(rs.getInt(1), rs.getString(2), rs.getString(3)));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<Role> findRoleById(int roleId) {
            String sql = "SELECT role_id, role_code, role_name FROM roles WHERE role_id = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, roleId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(new Role(rs.getInt(1), rs.getString(2), rs.getString(3)));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<User> findUserByUsername(String username) {
            String sql = "SELECT user_id, username, email, password_hash, full_name, role_id, is_active, created_at FROM users WHERE username = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(mapUser(rs));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<User> findUserById(long userId) {
            String sql = "SELECT user_id, username, email, password_hash, full_name, role_id, is_active, created_at FROM users WHERE user_id = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(mapUser(rs));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<User> listAllUsers() {
            List<User> list = new ArrayList<>();
            String sql = "SELECT user_id, username, email, password_hash, full_name, role_id, is_active, created_at FROM users ORDER BY username";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(mapUser(rs));
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public User createUser(String username, String email, String passwordHash, String fullName, int roleId) {
            String sql = "INSERT INTO users (username, email, password_hash, full_name, role_id, is_active) VALUES (?, ?, ?, ?, ?, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, username);
                ps.setString(2, email);
                ps.setString(3, passwordHash);
                ps.setString(4, fullName);
                ps.setInt(5, roleId);
                ps.setBoolean(6, true);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return findUserById(keys.getLong(1)).orElseThrow();
                }
            } catch (SQLException e) {
                throw new IllegalArgumentException("Không thể tạo tài khoản: " + e.getMessage(), e);
            }
        }

        @Override
        public void createSession(AuthSession session) {
            String sql = "INSERT INTO auth_sessions (token_hash, user_id, client_ip, expires_at, revoked) VALUES (?, ?, ?, ?, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, session.tokenHash());
                ps.setLong(2, session.userId());
                ps.setString(3, session.clientIp());
                ps.setTimestamp(4, new Timestamp(session.expiresAtEpochMs()));
                ps.setBoolean(5, session.revoked());
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<AuthSession> findSession(String tokenHash) {
            String sql = "SELECT token_hash, user_id, client_ip, expires_at, revoked FROM auth_sessions WHERE token_hash = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, tokenHash);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new AuthSession(rs.getString(1), rs.getLong(2), rs.getString(3),
                                rs.getTimestamp(4).getTime(), rs.getBoolean(5)));
                    }
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void revokeSession(String tokenHash) {
            String sql = "UPDATE auth_sessions SET revoked = 1 WHERE token_hash = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, tokenHash);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<Workspace> listWorkspaces() {
            List<Workspace> list = new ArrayList<>();
            String sql = "SELECT workspace_id, name, owner_id, storage_folder, created_at FROM workspaces ORDER BY workspace_id";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new Workspace(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), String.valueOf(rs.getTimestamp(5))));
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<Workspace> findWorkspaceById(long workspaceId) {
            String sql = "SELECT workspace_id, name, owner_id, storage_folder, created_at FROM workspaces WHERE workspace_id = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, workspaceId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new Workspace(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), String.valueOf(rs.getTimestamp(5))));
                    }
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Workspace createWorkspace(String name, long ownerId, String storageFolder) {
            String sql = "INSERT INTO workspaces (name, owner_id, storage_folder) VALUES (?, ?, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name);
                ps.setLong(2, ownerId);
                ps.setString(3, storageFolder);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return findWorkspaceById(keys.getLong(1)).orElseThrow();
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<DocumentRecord> listDocuments(long workspaceId, Long parentDocId) {
            List<DocumentRecord> list = new ArrayList<>();
            String sql = parentDocId == null
                    ? "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE workspace_id = ? AND parent_doc_id IS NULL AND is_deleted = 0 ORDER BY CASE WHEN doc_type = 'FOLDER' THEN 0 ELSE 1 END, doc_name"
                    : "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE workspace_id = ? AND parent_doc_id = ? AND is_deleted = 0 ORDER BY CASE WHEN doc_type = 'FOLDER' THEN 0 ELSE 1 END, doc_name";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, workspaceId);
                if (parentDocId != null) ps.setLong(2, parentDocId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) list.add(mapDoc(rs));
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<DocumentRecord> listAllActiveDocuments(long workspaceId) {
            List<DocumentRecord> list = new ArrayList<>();
            String sql = "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE workspace_id = ? AND is_deleted = 0";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, workspaceId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) list.add(mapDoc(rs));
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<DocumentRecord> findDocumentById(long docId) {
            String sql = "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE doc_id = ? AND is_deleted = 0";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(mapDoc(rs));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<DocumentRecord> findDocumentByName(long workspaceId, Long parentDocId, String name) {
            String sql = parentDocId == null
                    ? "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE workspace_id = ? AND parent_doc_id IS NULL AND doc_name = ? AND is_deleted = 0"
                    : "SELECT doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id, is_deleted, updated_at FROM documents WHERE workspace_id = ? AND parent_doc_id = ? AND doc_name = ? AND is_deleted = 0";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, workspaceId);
                if (parentDocId != null) {
                    ps.setLong(2, parentDocId);
                    ps.setString(3, name);
                } else {
                    ps.setString(2, name);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(mapDoc(rs));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public DocumentRecord createDocument(long workspaceId, Long parentDocId, String docName, DocType docType,
                                             String mimeType, String storagePath, long fileSize, String checksumSha256,
                                             long ownerId) {
            String sql = "INSERT INTO documents (workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, file_size, checksum_sha256, current_revision, owner_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, workspaceId);
                if (parentDocId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, parentDocId);
                ps.setString(3, docName);
                ps.setString(4, docType.name());
                ps.setString(5, mimeType);
                ps.setString(6, storagePath);
                ps.setLong(7, fileSize);
                ps.setString(8, checksumSha256);
                ps.setLong(9, ownerId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return findDocumentById(keys.getLong(1)).orElseThrow();
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public DocumentRecord updateDocument(DocumentRecord d) {
            String sql = "UPDATE documents SET doc_name=?, file_size=?, checksum_sha256=?, current_revision=?, storage_path=?, is_deleted=?, updated_at=CURRENT_TIMESTAMP WHERE doc_id=?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, d.docName());
                ps.setLong(2, d.fileSize());
                ps.setString(3, d.checksumSha256());
                ps.setLong(4, d.currentRevision());
                ps.setString(5, d.storagePath());
                ps.setBoolean(6, d.deleted());
                ps.setLong(7, d.docId());
                ps.executeUpdate();
                return findDocumentById(d.docId()).orElse(d);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void softDeleteDocumentRecursive(long docId) {
            List<Long> children = new ArrayList<>();
            String q = "SELECT doc_id FROM documents WHERE parent_doc_id = ? AND is_deleted = 0";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(q)) {
                ps.setLong(1, docId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) children.add(rs.getLong(1));
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            for (Long cid : children) softDeleteDocumentRecursive(cid);
            String upd = "UPDATE documents SET is_deleted = 1 WHERE doc_id = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(upd)) {
                ps.setLong(1, docId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<PermissionLevel> findPermissionLevelByCode(String permCode) {
            String sql = "SELECT perm_level_id, perm_code, can_read, can_write, can_share, can_delete FROM permission_levels WHERE perm_code = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, permCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new PermissionLevel(rs.getInt(1), rs.getString(2),
                                rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBoolean(6)));
                    }
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<PermissionLevel> findPermissionLevelById(int permLevelId) {
            String sql = "SELECT perm_level_id, perm_code, can_read, can_write, can_share, can_delete FROM permission_levels WHERE perm_level_id = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, permLevelId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new PermissionLevel(rs.getInt(1), rs.getString(2),
                                rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBoolean(6)));
                    }
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<DocumentPermission> findPermission(long docId, long userId) {
            String sql = "SELECT doc_id, user_id, perm_level_id, granted_by, granted_at FROM document_permissions WHERE doc_id=? AND user_id=?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                ps.setLong(2, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new DocumentPermission(rs.getLong(1), rs.getLong(2),
                                rs.getInt(3), rs.getLong(4), String.valueOf(rs.getTimestamp(5))));
                    }
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<DocumentPermission> listPermissionsForDocument(long docId) {
            List<DocumentPermission> list = new ArrayList<>();
            String sql = "SELECT doc_id, user_id, perm_level_id, granted_by, granted_at FROM document_permissions WHERE doc_id=?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new DocumentPermission(rs.getLong(1), rs.getLong(2),
                                rs.getInt(3), rs.getLong(4), String.valueOf(rs.getTimestamp(5))));
                    }
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void upsertPermission(long docId, long userId, int permLevelId, long grantedBy) {
            if (findPermission(docId, userId).isPresent()) {
                String upd = "UPDATE document_permissions SET perm_level_id=?, granted_by=?, granted_at=CURRENT_TIMESTAMP WHERE doc_id=? AND user_id=?";
                try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(upd)) {
                    ps.setInt(1, permLevelId);
                    ps.setLong(2, grantedBy);
                    ps.setLong(3, docId);
                    ps.setLong(4, userId);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            } else {
                String ins = "INSERT INTO document_permissions (doc_id, user_id, perm_level_id, granted_by) VALUES (?, ?, ?, ?)";
                try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(ins)) {
                    ps.setLong(1, docId);
                    ps.setLong(2, userId);
                    ps.setInt(3, permLevelId);
                    ps.setLong(4, grantedBy);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            }
        }

        @Override
        public List<DocumentVersion> listVersions(long docId) {
            List<DocumentVersion> list = new ArrayList<>();
            String sql = "SELECT version_id, doc_id, version_number, revision_number, snapshot_content, checksum_sha256, commit_message, created_by, created_at FROM document_versions WHERE doc_id=? ORDER BY version_number DESC";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) list.add(mapVersion(rs));
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<DocumentVersion> findVersionById(long versionId) {
            String sql = "SELECT version_id, doc_id, version_number, revision_number, snapshot_content, checksum_sha256, commit_message, created_by, created_at FROM document_versions WHERE version_id=?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, versionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(mapVersion(rs));
                }
                return Optional.empty();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Optional<DocumentVersion> findLatestVersion(long docId) {
            List<DocumentVersion> list = listVersions(docId);
            return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
        }

        @Override
        public DocumentVersion createVersion(long docId, long revisionNumber, String snapshotContent,
                                             String checksumSha256, String commitMessage, long createdBy) {
            String nextSql = "SELECT COALESCE(MAX(version_number), 0) + 1 FROM document_versions WHERE doc_id = ?";
            String sql = "INSERT INTO document_versions (doc_id, version_number, revision_number, snapshot_content, checksum_sha256, commit_message, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)";
            try (Connection c = getConnection()) {
                int nextNum = 1;
                try (PreparedStatement nps = c.prepareStatement(nextSql)) {
                    nps.setLong(1, docId);
                    try (ResultSet nrs = nps.executeQuery()) {
                        if (nrs.next()) nextNum = nrs.getInt(1);
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, docId);
                    ps.setInt(2, nextNum);
                    ps.setLong(3, revisionNumber);
                    ps.setString(4, snapshotContent);
                    ps.setString(5, checksumSha256);
                    ps.setString(6, commitMessage);
                    ps.setLong(7, createdBy);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) throw new SQLException("No generated key returned for document_versions");
                        return findVersionById(keys.getLong(1)).orElseThrow();
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public DocumentOperation appendOperation(long docId, Long baseVersionId, long serverRevision,
                                                 String opType, int positionIndex, String payloadText,
                                                 int deleteLength, long userId) {
            String sql = "INSERT INTO document_operations (doc_id, base_version_id, server_revision, op_type, position_index, payload_text, delete_length, user_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, docId);
                if (baseVersionId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, baseVersionId);
                ps.setLong(3, serverRevision);
                ps.setString(4, opType);
                ps.setInt(5, positionIndex);
                ps.setString(6, payloadText);
                ps.setInt(7, deleteLength);
                ps.setLong(8, userId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return new DocumentOperation(keys.getLong(1), docId, baseVersionId, serverRevision,
                            opType, positionIndex, payloadText, deleteLength, userId, "");
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<DocumentOperation> listOperationsSince(long docId, long exclusiveRevision) {
            List<DocumentOperation> list = new ArrayList<>();
            String sql = "SELECT op_id, doc_id, base_version_id, server_revision, op_type, position_index, payload_text, delete_length, user_id, created_at FROM document_operations WHERE doc_id=? AND server_revision>? ORDER BY server_revision";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                ps.setLong(2, exclusiveRevision);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long bv = rs.getLong(3);
                        Long baseVer = rs.wasNull() ? null : bv;
                        list.add(new DocumentOperation(rs.getLong(1), rs.getLong(2), baseVer, rs.getLong(4),
                                rs.getString(5), rs.getInt(6), rs.getString(7), rs.getInt(8),
                                rs.getLong(9), String.valueOf(rs.getTimestamp(10))));
                    }
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<WhiteboardElement> listWhiteboardElements(long docId) {
            List<WhiteboardElement> list = new ArrayList<>();
            String sql = "SELECT element_id, doc_id, element_uuid, shape_type, geometry_json, stroke_color, stroke_width, is_deleted, created_by, updated_at FROM whiteboard_elements WHERE doc_id=? AND is_deleted=0 ORDER BY element_id";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new WhiteboardElement(rs.getLong(1), rs.getLong(2), rs.getString(3),
                                ShapeType.valueOf(rs.getString(4)), rs.getString(5), rs.getString(6),
                                rs.getInt(7), rs.getBoolean(8), rs.getLong(9), String.valueOf(rs.getTimestamp(10))));
                    }
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void upsertWhiteboardElement(WhiteboardElement el) {
            String check = "SELECT element_id FROM whiteboard_elements WHERE element_uuid = ?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(check)) {
                ps.setString(1, el.elementUuid());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String upd = "UPDATE whiteboard_elements SET geometry_json=?, stroke_color=?, stroke_width=?, is_deleted=?, updated_at=CURRENT_TIMESTAMP WHERE element_uuid=?";
                        try (PreparedStatement u = c.prepareStatement(upd)) {
                            u.setString(1, el.geometryJson());
                            u.setString(2, el.strokeColor());
                            u.setInt(3, el.strokeWidth());
                            u.setBoolean(4, el.deleted());
                            u.setString(5, el.elementUuid());
                            u.executeUpdate();
                        }
                        return;
                    }
                }
                String ins = "INSERT INTO whiteboard_elements (doc_id, element_uuid, shape_type, geometry_json, stroke_color, stroke_width, is_deleted, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement i = c.prepareStatement(ins)) {
                    i.setLong(1, el.docId());
                    i.setString(2, el.elementUuid());
                    i.setString(3, el.shapeType().name());
                    i.setString(4, el.geometryJson());
                    i.setString(5, el.strokeColor());
                    i.setInt(6, el.strokeWidth());
                    i.setBoolean(7, el.deleted());
                    i.setLong(8, el.createdBy());
                    i.executeUpdate();
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void clearWhiteboardElements(long docId) {
            String sql = "UPDATE whiteboard_elements SET is_deleted=1, updated_at=CURRENT_TIMESTAMP WHERE doc_id=?";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, docId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void appendAuditLog(Long userId, Long docId, String actionCode, String sourceIp, String detailMessage) {
            String sql = "INSERT INTO audit_logs (user_id, doc_id, action_code, source_ip, detail_message) VALUES (?, ?, ?, ?, ?)";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                if (userId == null) ps.setNull(1, Types.BIGINT); else ps.setLong(1, userId);
                if (docId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, docId);
                ps.setString(3, actionCode);
                ps.setString(4, sourceIp);
                ps.setString(5, detailMessage);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public List<AuditLog> listRecentAuditLogs(int limit) {
            List<AuditLog> list = new ArrayList<>();
            String sql = "SELECT log_id, user_id, doc_id, action_code, source_ip, detail_message, created_at FROM audit_logs ORDER BY log_id DESC";
            try (Connection c = getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setMaxRows(limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long u = rs.getLong(2);
                        Long uid = rs.wasNull() ? null : u;
                        long d = rs.getLong(3);
                        Long did = rs.wasNull() ? null : d;
                        list.add(new AuditLog(rs.getLong(1), uid, did, rs.getString(4),
                                rs.getString(5), rs.getString(6), String.valueOf(rs.getTimestamp(7))));
                    }
                }
                return list;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        private User mapUser(ResultSet rs) throws SQLException {
            return new User(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getInt(6), rs.getBoolean(7), String.valueOf(rs.getTimestamp(8)));
        }

        private DocumentRecord mapDoc(ResultSet rs) throws SQLException {
            long p = rs.getLong(3);
            Long parentId = rs.wasNull() ? null : p;
            return new DocumentRecord(rs.getLong(1), rs.getLong(2), parentId, rs.getString(4),
                    DocType.valueOf(rs.getString(5)), rs.getString(6), rs.getString(7),
                    rs.getLong(8), rs.getString(9), rs.getLong(10), rs.getLong(11),
                    rs.getBoolean(12), String.valueOf(rs.getTimestamp(13)));
        }

        private DocumentVersion mapVersion(ResultSet rs) throws SQLException {
            return new DocumentVersion(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getLong(4),
                    rs.getString(5), rs.getString(6), rs.getString(7), rs.getLong(8),
                    String.valueOf(rs.getTimestamp(9)));
        }
    }
}
