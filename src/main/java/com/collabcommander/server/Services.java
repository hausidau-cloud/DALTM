package com.collabcommander.server;

import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.common.OtEngine.OtTransformer;
import com.collabcommander.common.OtEngine.TextOp;
import com.collabcommander.server.NetworkServers.ClientSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/** Tầng nghiệp vụ Server: Auth, RBAC, Workspace, Version, PubSubBroker và DocumentSessionManager (OT). */
public final class Services {
    private Services() {}

    // ===== AuthService.java =====
    public static class AuthService {
        private static final long SESSION_TTL_MS = 24L * 60L * 60L * 1000L; // 24 hours
        private final DataStore store;

        public record LoginResult(String token, User user, String roleCode) {}

        public AuthService(DataStore store) {
            this.store = store;
        }

        public LoginResult login(String username, String password, String clientIp) {
            if (username == null || username.isBlank() || password == null || password.isEmpty()) {
                throw new IllegalArgumentException("Vui lòng nhập tên đăng nhập và mật khẩu.");
            }
            User user = store.findUserByUsername(username.trim())
                    .orElseThrow(() -> new IllegalArgumentException("Sai tài khoản hoặc mật khẩu."));
            if (!user.active()) {
                throw new IllegalArgumentException("Tài khoản đã bị khóa.");
            }
            if (!SecurityUtils.verifyPassword(password, user.passwordHash())) {
                store.appendAuditLog(user.userId(), null, "LOGIN_FAIL", clientIp, "Sai mật khẩu");
                throw new IllegalArgumentException("Sai tài khoản hoặc mật khẩu.");
            }
            String token = SecurityUtils.generateToken();
            String tokenHash = SecurityUtils.sha256String(token);
            store.createSession(new AuthSession(tokenHash, user.userId(), clientIp,
                    System.currentTimeMillis() + SESSION_TTL_MS, false));
            String roleCode = store.findRoleById(user.roleId()).map(Role::roleCode).orElse("MEMBER");
            store.appendAuditLog(user.userId(), null, "LOGIN_OK", clientIp, "Đăng nhập thành công: " + user.username());
            return new LoginResult(token, user, roleCode);
        }

        public LoginResult register(String username, String email, String fullName, String password, String clientIp) {
            if (username == null || username.trim().length() < 3) {
                throw new IllegalArgumentException("Username phải có ít nhất 3 ký tự.");
            }
            if (password == null || password.length() < 6) {
                throw new IllegalArgumentException("Mật khẩu phải có ít nhất 6 ký tự.");
            }
            if (email == null || !email.contains("@")) {
                throw new IllegalArgumentException("Email không hợp lệ.");
            }
            Role memberRole = store.findRoleByCode("MEMBER")
                    .orElseThrow(() -> new IllegalStateException("Role MEMBER missing"));
            String hash = SecurityUtils.hashPassword(password);
            User user = store.createUser(username.trim(), email.trim(), hash,
                    (fullName == null || fullName.isBlank()) ? username.trim() : fullName.trim(), memberRole.roleId());
            // Grant default VIEWER on existing workspace sample documents so new member can collaborate immediately
            PermissionLevel viewer = store.findPermissionLevelByCode("VIEWER").orElseThrow();
            for (Workspace ws : store.listWorkspaces()) {
                for (DocumentRecord doc : store.listAllActiveDocuments(ws.workspaceId())) {
                    store.upsertPermission(doc.docId(), user.userId(), viewer.permLevelId(), ws.ownerId());
                }
            }
            store.appendAuditLog(user.userId(), null, "REGISTER", clientIp, "Đăng ký tài khoản mới: " + user.username());
            return login(user.username(), password, clientIp);
        }

        public Optional<User> verifyToken(String token) {
            if (token == null || token.isBlank()) return Optional.empty();
            String hash = SecurityUtils.sha256String(token);
            Optional<AuthSession> opt = store.findSession(hash);
            if (opt.isEmpty()) return Optional.empty();
            AuthSession s = opt.get();
            if (s.revoked() || s.expiresAtEpochMs() < System.currentTimeMillis()) return Optional.empty();
            return store.findUserById(s.userId()).filter(User::active);
        }

        public void logout(String token, String clientIp) {
            if (token == null || token.isBlank()) return;
            String hash = SecurityUtils.sha256String(token);
            store.findSession(hash).ifPresent(s -> {
                store.revokeSession(hash);
                store.appendAuditLog(s.userId(), null, "LOGOUT", clientIp, "Đăng xuất phiên làm việc");
            });
        }
    }

    // ===== RbacService.java =====
    /**
     * Role-Based Access Control (RBAC) service enforcing OWNER / EDITOR / VIEWER permissions
     * per document (system ADMIN has OWNER rights on every document).
     */
    public static class RbacService {
        private final DataStore store;

        public RbacService(DataStore store) {
            this.store = store;
        }

        public boolean isSystemAdmin(User user) {
            return store.findRoleById(user.roleId())
                    .map(r -> "ADMIN".equalsIgnoreCase(r.roleCode()))
                    .orElse(false);
        }

        public Optional<PermissionLevel> effectivePermission(User user, long docId) {
            if (user == null) return Optional.empty();
            if (isSystemAdmin(user)) {
                return store.findPermissionLevelByCode("OWNER");
            }
            // Explicit per-file permission set by ADMIN ALWAYS takes precedence
            Optional<DocumentPermission> dp = store.findPermission(docId, user.userId());
            if (dp.isPresent()) {
                return store.findPermissionLevelById(dp.get().permLevelId());
            }
            Optional<DocumentRecord> docOpt = store.findDocumentById(docId);
            if (docOpt.isPresent() && docOpt.get().ownerId() == user.userId()) {
                return store.findPermissionLevelByCode("EDITOR");
            }
            // Fallback: inherit read permission if parent folder grants permission
            if (docOpt.isPresent() && docOpt.get().parentDocId() != null) {
                return effectivePermission(user, docOpt.get().parentDocId());
            }
            return Optional.empty();
        }

        public String effectivePermCode(User user, long docId) {
            return effectivePermission(user, docId).map(PermissionLevel::permCode).orElse("NONE");
        }

        public boolean canRead(User user, long docId) {
            return effectivePermission(user, docId).map(PermissionLevel::canRead).orElse(false);
        }

        public boolean canWrite(User user, long docId) {
            return effectivePermission(user, docId).map(PermissionLevel::canWrite).orElse(false);
        }

        public boolean canShare(User user, long docId) {
            return isSystemAdmin(user);
        }

        public boolean canDelete(User user, long docId) {
            return effectivePermission(user, docId).map(PermissionLevel::canDelete).orElse(false);
        }

        public void setPermission(User actor, long docId, long targetUserId, String permCode, String clientIp) {
            if (!isSystemAdmin(actor)) {
                throw new SecurityException("Chỉ tài khoản ADMIN mới được chỉnh phân quyền tài liệu.");
            }
            PermissionLevel level = store.findPermissionLevelByCode(permCode.toUpperCase())
                    .orElseThrow(() -> new IllegalArgumentException("Mức quyền không hợp lệ: " + permCode));
            store.upsertPermission(docId, targetUserId, level.permLevelId(), actor.userId());
            User target = store.findUserById(targetUserId).orElse(null);
            store.appendAuditLog(actor.userId(), docId, "PERM_SET", clientIp,
                    "Cấp quyền " + level.permCode() + " cho " + (target == null ? targetUserId : target.username()));
        }
    }

    // ===== WorkspaceService.java =====
    public static class WorkspaceService {
        private final DataStore store;
        private final RbacService rbac;

        public WorkspaceService(DataStore store, RbacService rbac) {
            this.store = store;
            this.rbac = rbac;
        }

        public List<Workspace> listWorkspaces() {
            return store.listWorkspaces();
        }

        public Path resolveStoragePath(String relativePath) {
            Path root = Paths.get(store.getStorageRoot()).toAbsolutePath().normalize();
            Path resolved = root.resolve(relativePath == null ? "" : relativePath).normalize();
            if (!resolved.startsWith(root)) {
                throw new SecurityException("Path traversal blocked: " + relativePath);
            }
            return resolved;
        }

        public String buildRelativePath(long workspaceId, Long parentDocId, String name) {
            Workspace ws = store.findWorkspaceById(workspaceId)
                    .orElseThrow(() -> new IllegalArgumentException("Workspace không tồn tại: " + workspaceId));
            String safeName = sanitizeFileName(name);
            if (parentDocId == null) {
                return ws.storageFolder() + "/" + safeName;
            }
            DocumentRecord parent = store.findDocumentById(parentDocId)
                    .orElseThrow(() -> new IllegalArgumentException("Thư mục cha không tồn tại."));
            return (parent.storagePath() == null ? ws.storageFolder() : parent.storagePath()) + "/" + safeName;
        }

        public static String sanitizeFileName(String name) {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("Tên file/thư mục không được rỗng.");
            String cleaned = name.trim().replace("\\", "").replace("/", "").replace("..", "");
            if (cleaned.isEmpty() || cleaned.equals(".")) {
                throw new IllegalArgumentException("Tên file không hợp lệ: " + name);
            }
            return cleaned;
        }

        public static DocType detectDocType(String fileName) {
            String lower = fileName.toLowerCase();
            if (lower.endsWith(".wb")) return DocType.WHITEBOARD;
            if (lower.endsWith(".doc") || lower.endsWith(".docx") || lower.endsWith(".rtf")) return DocType.WORD;
            if (lower.endsWith(".pdf")) return DocType.PDF;
            if (lower.endsWith(".xls") || lower.endsWith(".xlsx")) return DocType.EXCEL;
            if (lower.endsWith(".ppt") || lower.endsWith(".pptx")) return DocType.POWERPOINT;
            if (lower.endsWith(".java") || lower.endsWith(".py") || lower.endsWith(".js") || lower.endsWith(".ts")
                    || lower.endsWith(".c") || lower.endsWith(".cpp") || lower.endsWith(".cs") || lower.endsWith(".sql")
                    || lower.endsWith(".html") || lower.endsWith(".css") || lower.endsWith(".xml") || lower.endsWith(".json")) {
                return DocType.CODE;
            }
            if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".csv") || lower.endsWith(".log")
                    || lower.endsWith(".properties") || lower.endsWith(".yml") || lower.endsWith(".yaml")) {
                return DocType.TEXT;
            }
            return DocType.BINARY;
        }

        public static String detectMimeType(DocType type, String fileName) {
            String l = fileName == null ? "" : fileName.toLowerCase();
            return switch (type) {
                case FOLDER -> "inode/directory";
                case WHITEBOARD -> "application/x-whiteboard";
                case WORD -> l.endsWith(".doc") ? "application/msword"
                        : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                case PDF -> "application/pdf";
                case EXCEL -> l.endsWith(".xls") ? "application/vnd.ms-excel"
                        : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                case POWERPOINT -> l.endsWith(".ppt") ? "application/vnd.ms-powerpoint"
                        : "application/vnd.openxmlformats-officedocument.presentationml.presentation";
                case TEXT -> l.endsWith(".csv") ? "text/csv" : l.endsWith(".md") ? "text/markdown" : "text/plain";
                case CODE -> l.endsWith(".java") ? "text/x-java-source"
                        : l.endsWith(".html") ? "text/html"
                        : l.endsWith(".json") ? "application/json"
                        : l.endsWith(".js") ? "application/javascript"
                        : l.endsWith(".css") ? "text/css" : "text/plain";
                case BINARY -> "application/octet-stream";
            };
        }

        private static byte[] buildMinimalPdfBytes(String title) {
            String safe = title.replaceAll("[^\\x20-\\x7E]", " ").replace("(", "[").replace(")", "]");
            String stream = "BT /F1 16 Tf 50 760 Td (" + safe + ") Tj 0 -28 Td /F1 11 Tf (Created with CollabCommander CMP180) Tj ET";
            String pdf = "%PDF-1.4\n"
                    + "1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n"
                    + "2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n"
                    + "3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >> endobj\n"
                    + "4 0 obj << /Length " + stream.length() + " >> stream\n" + stream + "\nendstream endobj\n"
                    + "5 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> endobj\n"
                    + "xref\n0 6\n0000000000 65535 f \ntrailer << /Size 6 /Root 1 0 R >>\nstartxref\n0\n%%EOF\n";
            return pdf.getBytes(StandardCharsets.ISO_8859_1);
        }

        private static byte[] buildMinimalDocxBytes(String text) throws IOException {
            String body = (text == null || text.isBlank() ? "Tai lieu Word - CollabCommander (CMP180)" : text)
                    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(baos)) {
                addZipEntry(zos, "[Content_Types].xml",
                        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                        + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                        + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                        + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>");
                addZipEntry(zos, "_rels/.rels",
                        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>");
                addZipEntry(zos, "word/document.xml",
                        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                        + "<w:body><w:p><w:r><w:t>" + body + "</w:t></w:r></w:p></w:body></w:document>");
            }
            return baos.toByteArray();
        }

        private static void addZipEntry(java.util.zip.ZipOutputStream zos, String name, String xml) throws IOException {
            zos.putNextEntry(new java.util.zip.ZipEntry(name));
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        public DocumentRecord createFolderOrDoc(User actor, long workspaceId, Long parentDocId,
                                                String name, DocType type, String initialContent, String clientIp) throws IOException {
            if (parentDocId != null && !rbac.canWrite(actor, parentDocId)) {
                throw new SecurityException("Bạn không có quyền tạo tài liệu trong thư mục này.");
            }
            String safeName = sanitizeFileName(name);
            String lower = safeName.toLowerCase();
            if (type == DocType.WHITEBOARD && !lower.endsWith(".wb")) safeName += ".wb";
            else if (type == DocType.WORD && !lower.endsWith(".docx") && !lower.endsWith(".doc") && !lower.endsWith(".rtf")) safeName += ".docx";
            else if (type == DocType.PDF && !lower.endsWith(".pdf")) safeName += ".pdf";
            else if (type == DocType.EXCEL && !lower.endsWith(".xlsx") && !lower.endsWith(".xls") && !lower.endsWith(".csv")) safeName += ".xlsx";
            else if (type == DocType.POWERPOINT && !lower.endsWith(".pptx") && !lower.endsWith(".ppt")) safeName += ".pptx";
            Optional<DocumentRecord> existing = store.findDocumentByName(workspaceId, parentDocId, safeName);
            if (existing.isPresent()) {
                throw new IllegalArgumentException("Tên đã tồn tại trong thư mục: " + safeName);
            }
            String relPath = buildRelativePath(workspaceId, parentDocId, safeName);
            Path fullPath = resolveStoragePath(relPath);
            long size = 0;
            String sha = "";
            if (type == DocType.FOLDER) {
                Files.createDirectories(fullPath);
            } else {
                Files.createDirectories(fullPath.getParent());
                byte[] bytes;
                if (type == DocType.PDF) {
                    bytes = buildMinimalPdfBytes(safeName);
                } else if (type == DocType.WORD && safeName.toLowerCase().endsWith(".docx")) {
                    bytes = buildMinimalDocxBytes(initialContent);
                } else {
                    String content = initialContent == null ? "" : initialContent;
                    bytes = content.getBytes(StandardCharsets.UTF_8);
                }
                Files.write(fullPath, bytes);
                size = bytes.length;
                sha = SecurityUtils.sha256Bytes(bytes);
            }
            DocumentRecord doc = store.createDocument(workspaceId, parentDocId, safeName, type,
                    detectMimeType(type, safeName), relPath, size, sha, actor.userId());
            // Make creator EDITOR (only ADMIN is OWNER & manages permissions per file)
            PermissionLevel initLvl = store.findPermissionLevelByCode(rbac.isSystemAdmin(actor) ? "OWNER" : "EDITOR").orElseThrow();
            store.upsertPermission(doc.docId(), actor.userId(), initLvl.permLevelId(), actor.userId());
            PermissionLevel editorLvl = store.findPermissionLevelByCode("EDITOR").orElseThrow();
            for (User u : store.listAllUsers()) {
                if (u.userId() != actor.userId()) {
                    store.upsertPermission(doc.docId(), u.userId(), editorLvl.permLevelId(), actor.userId());
                }
            }
            if (type == DocType.TEXT || type == DocType.CODE || type == DocType.WORD) {
                String content = initialContent == null ? "" : initialContent;
                store.createVersion(doc.docId(), 0, content, sha, "Khởi tạo tài liệu", actor.userId());
            }
            store.appendAuditLog(actor.userId(), doc.docId(), "DOC_CREATE", clientIp,
                    "Tạo " + type.name() + ": " + safeName);
            return doc;
        }

        public DocumentRecord renameDocument(User actor, long docId, String newName, String clientIp) throws IOException {
            if (!rbac.canWrite(actor, docId)) {
                throw new SecurityException("Bạn không có quyền đổi tên tài liệu này.");
            }
            DocumentRecord doc = store.findDocumentById(docId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài liệu."));
            String safeName = sanitizeFileName(newName);
            String newRel = buildRelativePath(doc.workspaceId(), doc.parentDocId(), safeName);
            Path oldPath = resolveStoragePath(doc.storagePath());
            Path newPath = resolveStoragePath(newRel);
            if (Files.exists(oldPath) && !oldPath.equals(newPath)) {
                Files.createDirectories(newPath.getParent());
                Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING);
            }
            DocumentRecord updated = store.updateDocument(new DocumentRecord(
                    doc.docId(), doc.workspaceId(), doc.parentDocId(), safeName,
                    doc.docType(), doc.mimeType(), newRel, doc.fileSize(),
                    doc.checksumSha256(), doc.currentRevision(), doc.ownerId(), false, doc.updatedAt()));
            store.appendAuditLog(actor.userId(), docId, "DOC_RENAME", clientIp,
                    "Đổi tên " + doc.docName() + " → " + safeName);
            return updated;
        }

        public void deleteDocument(User actor, long docId, String clientIp) {
            if (!rbac.canDelete(actor, docId)) {
                throw new SecurityException("Bạn không có quyền xóa tài liệu này (cần quyền OWNER).");
            }
            DocumentRecord doc = store.findDocumentById(docId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài liệu."));
            store.softDeleteDocumentRecursive(docId);
            store.appendAuditLog(actor.userId(), docId, "DOC_DELETE", clientIp, "Xóa: " + doc.docName());
        }

        public String readTextContent(DocumentRecord doc) {
            if (doc.storagePath() != null) {
                Path p = resolveStoragePath(doc.storagePath());
                if (Files.exists(p) && Files.isRegularFile(p)) {
                    if (doc.docType() == DocType.WORD && doc.docName().toLowerCase().endsWith(".docx")) {
                        return extractDocxPreviewText(p);
                    }
                    try {
                        return Files.readString(p, StandardCharsets.UTF_8);
                    } catch (IOException ignored) {}
                }
            }
            return store.findLatestVersion(doc.docId()).map(DocumentVersion::snapshotContent).orElse("");
        }

        public static String extractDocxPreviewText(Path docxPath) {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(docxPath.toFile())) {
                java.util.zip.ZipEntry entry = zf.getEntry("word/document.xml");
                if (entry == null) return "[Không tìm thấy word/document.xml trong file Word]";
                String xml;
                try (java.io.InputStream in = zf.getInputStream(entry)) {
                    xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                // Preserve paragraph/tab/line-break structure cleanly without external XML libs
                String withBreaks = xml
                        .replaceAll("</w:p>", "\n")
                        .replaceAll("<w:br[^>]*/>", "\n")
                        .replaceAll("<w:tab[^>]*/>", "\t")
                        .replaceAll("<[^>]+>", "");
                String decoded = withBreaks
                        .replace("&amp;", "&")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&quot;", "\"")
                        .replace("&apos;", "'")
                        .replaceAll("\\n{3,}", "\n\n")
                        .trim();
                return decoded.isEmpty() ? "[File Word trống]" : decoded;
            } catch (Exception e) {
                return "[Không đọc được nội dung xem trước Word: " + e.getMessage() + "]";
            }
        }

        public void writeTextContent(DocumentRecord doc, String content) {
            if (doc.storagePath() == null) return;
            try {
                Path p = resolveStoragePath(doc.storagePath());
                Files.createDirectories(p.getParent());
                if (doc.docType() == DocType.WORD && doc.docName().toLowerCase().endsWith(".docx")) {
                    writeDocxContent(p, content == null ? "" : content);
                } else {
                    Files.writeString(p, content == null ? "" : content, StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Không thể ghi file: " + doc.storagePath(), e);
            }
        }

        /** Updates word/document.xml inside a .docx ZIP atomically while preserving styles/rels/page setup. */
        public static void writeDocxContent(Path docxPath, String text) throws IOException {
            String safeText = text == null ? "" : text.replace("\r\n", "\n");
            StringBuilder bodyXml = new StringBuilder();
            for (String line : safeText.split("\n", -1)) {
                String esc = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                bodyXml.append("<w:p><w:r><w:t xml:space=\"preserve\">").append(esc).append("</w:t></w:r></w:p>");
            }

            if (!Files.exists(docxPath) || Files.size(docxPath) < 22) {
                Files.write(docxPath, buildMinimalDocxBytes(safeText));
                return;
            }

            Path tmp = docxPath.resolveSibling(docxPath.getFileName().toString() + ".docxtmp");
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(docxPath.toFile());
                 java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(tmp))) {
                String sectPr = "";
                java.util.zip.ZipEntry docEntry = zf.getEntry("word/document.xml");
                if (docEntry != null) {
                    try (java.io.InputStream in = zf.getInputStream(docEntry)) {
                        String oldXml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        int spStart = oldXml.lastIndexOf("<w:sectPr");
                        int spEnd = oldXml.lastIndexOf("</w:sectPr>");
                        if (spStart >= 0 && spEnd > spStart) {
                            sectPr = oldXml.substring(spStart, spEnd + "</w:sectPr>".length());
                        }
                    }
                }
                String newDocXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                        + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                        + "<w:body>" + bodyXml + sectPr + "</w:body></w:document>";

                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zf.entries();
                boolean wroteDoc = false;
                while (entries.hasMoreElements()) {
                    java.util.zip.ZipEntry e = entries.nextElement();
                    java.util.zip.ZipEntry copy = new java.util.zip.ZipEntry(e.getName());
                    zos.putNextEntry(copy);
                    if ("word/document.xml".equals(e.getName())) {
                        zos.write(newDocXml.getBytes(StandardCharsets.UTF_8));
                        wroteDoc = true;
                    } else {
                        try (java.io.InputStream in = zf.getInputStream(e)) {
                            in.transferTo(zos);
                        }
                    }
                    zos.closeEntry();
                }
                if (!wroteDoc) {
                    zos.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
                    zos.write(newDocXml.getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            } catch (Exception e) {
                Files.deleteIfExists(tmp);
                // Fallback to valid minimal docx if source was corrupted/non-zip
                Files.write(docxPath, buildMinimalDocxBytes(safeText));
                return;
            }
            Files.move(tmp, docxPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ===== VersionService.java =====
    public static class VersionService {
        private final DataStore store;
        private final WorkspaceService workspaceService;

        public VersionService(DataStore store, WorkspaceService workspaceService) {
            this.store = store;
            this.workspaceService = workspaceService;
        }

        public DocumentVersion saveSnapshot(long docId, long revision, String content, String message, User actor, String clientIp) {
            String safeContent = content == null ? "" : content;
            String sha = SecurityUtils.sha256String(safeContent);
            DocumentVersion ver = store.createVersion(docId, revision, safeContent, sha,
                    (message == null || message.isBlank()) ? "Lưu phiên bản thủ công" : message.trim(),
                    actor.userId());
            DocumentRecord doc = store.findDocumentById(docId).orElseThrow();
            workspaceService.writeTextContent(doc, safeContent);
            store.updateDocument(new DocumentRecord(
                    doc.docId(), doc.workspaceId(), doc.parentDocId(), doc.docName(), doc.docType(),
                    doc.mimeType(), doc.storagePath(), safeContent.getBytes(StandardCharsets.UTF_8).length,
                    sha, revision, doc.ownerId(), false, doc.updatedAt()));
            store.appendAuditLog(actor.userId(), docId, "VER_SAVE", clientIp,
                    "Lưu phiên bản v" + ver.versionNumber() + " (rev " + revision + "): " + ver.commitMessage());
            return ver;
        }

        public List<DocumentVersion> listVersions(long docId) {
            return store.listVersions(docId);
        }

        public DocumentVersion getVersion(long versionId) {
            return store.findVersionById(versionId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên bản: " + versionId));
        }
    }

    // ===== PubSubBroker.java =====
    /**
     * Thread-safe Publish/Subscribe broker managing topic channels such as:
     *   - "doc:<docId>" (realtime text/code OT events)
     *   - "wb:<docId>"  (realtime whiteboard drawing events)
     *   - "dir:<wsId>"  (Total Commander remote folder change events)
     *   - "system"      (global server notifications)
     */
    public static class PubSubBroker {
        private final ConcurrentHashMap<String, CopyOnWriteArraySet<ClientSession>> topics = new ConcurrentHashMap<>();

        public void subscribe(String topic, ClientSession session) {
            topics.computeIfAbsent(topic, k -> new CopyOnWriteArraySet<>()).add(session);
            session.addTopic(topic);
        }

        public void unsubscribe(String topic, ClientSession session) {
            CopyOnWriteArraySet<ClientSession> set = topics.get(topic);
            if (set != null) {
                set.remove(session);
                if (set.isEmpty()) {
                    topics.remove(topic, set);
                }
            }
            session.removeTopic(topic);
        }

        public void unsubscribeAll(ClientSession session) {
            for (String topic : new ArrayList<>(session.getTopics())) {
                unsubscribe(topic, session);
            }
        }

        public void publish(String topic, String jsonMessage, ClientSession exclude) {
            CopyOnWriteArraySet<ClientSession> set = topics.get(topic);
            if (set == null) return;
            for (ClientSession s : set) {
                if (s == exclude || s.isClosed()) continue;
                s.sendJson(jsonMessage);
            }
        }

        public void publishAll(String topic, String jsonMessage) {
            publish(topic, jsonMessage, null);
        }

        public List<String> getActiveUsernames(String topic) {
            CopyOnWriteArraySet<ClientSession> set = topics.get(topic);
            if (set == null) return List.of();
            Set<String> names = new LinkedHashSet<>();
            for (ClientSession s : set) {
                if (!s.isClosed() && s.getUser() != null) {
                    names.add(s.getUser().username());
                }
            }
            return new ArrayList<>(names);
        }

        public int subscriberCount(String topic) {
            CopyOnWriteArraySet<ClientSession> set = topics.get(topic);
            return set == null ? 0 : set.size();
        }
    }

    // ===== DocumentSessionManager.java =====
    /**
     * Manages active realtime document sessions on the Server.
     * Every edit operation is serialized per document, transformed via OT against missed revisions,
     * logged to document_operations (3NF), and auto-snapshotted periodically.
     */
    public static class DocumentSessionManager {
        private static final int AUTO_SNAPSHOT_EVERY_OPS = 25;

        private final DataStore store;
        private final WorkspaceService workspaceService;
        private final VersionService versionService;
        private final ConcurrentHashMap<Long, DocState> activeDocs = new ConcurrentHashMap<>();

        public record AppliedResult(long newRevision, List<TextOp> transformedOps, String currentContent, boolean snapshotSaved) {}
        public record DocSnapshot(String content, long revision) {}

        private static final class DocState {
            final long docId;
            String content;
            long revision;
            Long latestVersionId;
            int opsSinceSnapshot;
            final List<HistoryEntry> history = new ArrayList<>();

            DocState(long docId, String content, long revision, Long latestVersionId) {
                this.docId = docId;
                this.content = content;
                this.revision = revision;
                this.latestVersionId = latestVersionId;
            }
        }

        private record HistoryEntry(long serverRevision, TextOp op) {}

        public DocumentSessionManager(DataStore store, WorkspaceService workspaceService, VersionService versionService) {
            this.store = store;
            this.workspaceService = workspaceService;
            this.versionService = versionService;
        }

        private DocState getOrLoad(long docId) {
            return activeDocs.computeIfAbsent(docId, id -> {
                DocumentRecord doc = store.findDocumentById(id)
                        .orElseThrow(() -> new IllegalArgumentException("Tài liệu không tồn tại: " + id));
                String content = workspaceService.readTextContent(doc);
                Optional<DocumentVersion> latestVer = store.findLatestVersion(id);
                DocState st = new DocState(id, content, doc.currentRevision(), latestVer.map(DocumentVersion::versionId).orElse(null));
                // Rebuild in-memory recent op log for OT transforms if needed
                List<DocumentOperation> ops = store.listOperationsSince(id, Math.max(0, doc.currentRevision() - 500));
                for (DocumentOperation o : ops) {
                    TextOp.OpType t = "DELETE".equalsIgnoreCase(o.opType()) ? TextOp.OpType.DELETE : TextOp.OpType.INSERT;
                    st.history.add(new HistoryEntry(o.serverRevision(),
                            new TextOp(t, o.positionIndex(), o.payloadText(), o.deleteLength(), "u" + o.userId())));
                }
                return st;
            });
        }

        public DocSnapshot openDocument(long docId) {
            DocState st = getOrLoad(docId);
            synchronized (st) {
                return new DocSnapshot(st.content, st.revision);
            }
        }

        public AppliedResult applyIncomingOp(long docId, long baseRevision, TextOp incoming, User actor, String clientIp) {
            DocState st = getOrLoad(docId);
            synchronized (st) {
                List<TextOp> missed = new ArrayList<>();
                for (HistoryEntry entry : st.history) {
                    if (entry.serverRevision > baseRevision) {
                        missed.add(entry.op);
                    }
                }
                List<TextOp> transformed = OtTransformer.transformAgainstHistory(incoming, missed);
                if (transformed.isEmpty()) {
                    return new AppliedResult(st.revision, List.of(), st.content, false);
                }

                List<TextOp> appliedFinal = new ArrayList<>();
                for (TextOp op : transformed) {
                    if (op.isNoOp()) continue;
                    st.content = op.apply(st.content);
                    st.revision++;
                    st.history.add(new HistoryEntry(st.revision, op));
                    if (st.history.size() > 1000) {
                        st.history.remove(0);
                    }
                    store.appendOperation(docId, st.latestVersionId, st.revision, op.type().name(),
                            op.pos(), op.text(), op.length(), actor.userId());
                    appliedFinal.add(op);
                    st.opsSinceSnapshot++;
                }

                // Keep disk copy & document metadata synced (using actual file bytes/SHA for .docx)
                DocumentRecord doc = store.findDocumentById(docId).orElseThrow();
                workspaceService.writeTextContent(doc, st.content);
                long fileSize = st.content.getBytes(StandardCharsets.UTF_8).length;
                String sha = SecurityUtils.sha256String(st.content);
                if (doc.storagePath() != null && doc.docType() == DocType.WORD) {
                    try {
                        Path fp = workspaceService.resolveStoragePath(doc.storagePath());
                        if (Files.exists(fp)) {
                            fileSize = Files.size(fp);
                            sha = SecurityUtils.sha256File(fp);
                        }
                    } catch (IOException ignored) {}
                }
                store.updateDocument(new DocumentRecord(
                        doc.docId(), doc.workspaceId(), doc.parentDocId(), doc.docName(), doc.docType(),
                        doc.mimeType(), doc.storagePath(), fileSize, sha, st.revision, doc.ownerId(), false, doc.updatedAt()));

                boolean snapshotSaved = false;
                if (st.opsSinceSnapshot >= AUTO_SNAPSHOT_EVERY_OPS) {
                    DocumentVersion v = versionService.saveSnapshot(docId, st.revision, st.content,
                            "Auto-snapshot tại rev " + st.revision, actor, clientIp);
                    st.latestVersionId = v.versionId();
                    st.opsSinceSnapshot = 0;
                    snapshotSaved = true;
                }
                return new AppliedResult(st.revision, appliedFinal, st.content, snapshotSaved);
            }
        }

        public DocumentVersion saveManualSnapshot(long docId, String message, User actor, String clientIp) {
            DocState st = getOrLoad(docId);
            synchronized (st) {
                DocumentVersion v = versionService.saveSnapshot(docId, st.revision, st.content, message, actor, clientIp);
                st.latestVersionId = v.versionId();
                st.opsSinceSnapshot = 0;
                return v;
            }
        }

        public DocSnapshot rollbackToVersion(long docId, long versionId, User actor, String clientIp) {
            DocState st = getOrLoad(docId);
            synchronized (st) {
                DocumentVersion target = versionService.getVersion(versionId);
                if (target.docId() != docId) {
                    throw new IllegalArgumentException("Phiên bản không thuộc tài liệu này.");
                }
                st.content = target.snapshotContent();
                st.revision++;
                // Clear prior OT history base so clients reload full DOC_STATE cleanly
                st.history.clear();
                DocumentVersion rollbackVer = versionService.saveSnapshot(docId, st.revision, st.content,
                        "Khôi phục về v" + target.versionNumber(), actor, clientIp);
                st.latestVersionId = rollbackVer.versionId();
                st.opsSinceSnapshot = 0;
                store.appendAuditLog(actor.userId(), docId, "VER_ROLLBACK", clientIp,
                        "Rollback tài liệu về v" + target.versionNumber() + " -> tạo v" + rollbackVer.versionNumber());
                return new DocSnapshot(st.content, st.revision);
            }
        }

        public void reloadFromDisk(long docId) {
            activeDocs.remove(docId);
        }
    }
}
