package com.collabcommander.common;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;

/** Tiện ích dùng chung: JSON (UTF-8), Bảo mật (PBKDF2/SHA-256), Models (11 bảng 3NF + FileMetaDTO), Giao thức (RFC 6455 WS + TCP). */
public final class CoreUtils {
    private CoreUtils() {}

    // ===== JsonUtil.java =====
    /**
     * Lightweight RFC 8259 JSON parser and serializer (zero external dependencies, full UTF-8 support).
     */
    public static final class JsonUtil {

        private JsonUtil() {}

        public static String stringify(Object value) {
            StringBuilder sb = new StringBuilder();
            writeValue(value, sb);
            return sb.toString();
        }

        public static Map<String, Object> parseObject(String json) {
            Object parsed = parse(json);
            if (parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> result = (Map<String, Object>) map;
                return result;
            }
            throw new IllegalArgumentException("Expected JSON object");
        }

        public static List<Object> parseArray(String json) {
            Object parsed = parse(json);
            if (parsed instanceof List<?> list) {
                @SuppressWarnings("unchecked")
                List<Object> result = (List<Object>) list;
                return result;
            }
            throw new IllegalArgumentException("Expected JSON array");
        }

        public static Object parse(String json) {
            if (json == null) throw new IllegalArgumentException("JSON input is null");
            Parser parser = new Parser(json);
            Object val = parser.parseValue();
            parser.skipWs();
            if (parser.pos < parser.len) {
                throw new IllegalArgumentException("Trailing characters at index " + parser.pos);
            }
            return val;
        }

        public static String getString(Map<String, Object> map, String key, String def) {
            Object v = map.get(key);
            return v == null ? def : String.valueOf(v);
        }

        public static long getLong(Map<String, Object> map, String key, long def) {
            Object v = map.get(key);
            if (v instanceof Number n) return n.longValue();
            if (v instanceof String s) {
                try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
            }
            return def;
        }

        public static int getInt(Map<String, Object> map, String key, int def) {
            return (int) getLong(map, key, def);
        }

        public static double getDouble(Map<String, Object> map, String key, double def) {
            Object v = map.get(key);
            if (v instanceof Number n) return n.doubleValue();
            if (v instanceof String s) {
                try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
            }
            return def;
        }

        public static boolean getBoolean(Map<String, Object> map, String key, boolean def) {
            Object v = map.get(key);
            if (v instanceof Boolean b) return b;
            if (v instanceof String s) return Boolean.parseBoolean(s.trim());
            return def;
        }

        public static Map<String, Object> obj(Object... kv) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(String.valueOf(kv[i]), kv[i + 1]);
            }
            return m;
        }

        private static void writeValue(Object value, StringBuilder sb) {
            if (value == null) {
                sb.append("null");
            } else if (value instanceof String s) {
                writeString(s, sb);
            } else if (value instanceof Boolean || value instanceof Integer || value instanceof Long
                    || value instanceof Short || value instanceof Byte) {
                sb.append(value);
            } else if (value instanceof Double d) {
                if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
                else sb.append(d);
            } else if (value instanceof Float f) {
                if (Float.isNaN(f) || Float.isInfinite(f)) sb.append("null");
                else sb.append(f);
            } else if (value instanceof Number n) {
                sb.append(n);
            } else if (value instanceof Map<?, ?> map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    writeString(String.valueOf(e.getKey()), sb);
                    sb.append(':');
                    writeValue(e.getValue(), sb);
                }
                sb.append('}');
            } else if (value instanceof Collection<?> col) {
                sb.append('[');
                boolean first = true;
                for (Object item : col) {
                    if (!first) sb.append(',');
                    first = false;
                    writeValue(item, sb);
                }
                sb.append(']');
            } else if (value.getClass().isArray()) {
                sb.append('[');
                int n = java.lang.reflect.Array.getLength(value);
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(',');
                    writeValue(java.lang.reflect.Array.get(value, i), sb);
                }
                sb.append(']');
            } else {
                writeString(String.valueOf(value), sb);
            }
        }

        private static void writeString(String s, StringBuilder sb) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        }

        private static final class Parser {
            final String s;
            final int len;
            int pos;

            Parser(String s) {
                this.s = s;
                this.len = s.length();
            }

            void skipWs() {
                while (pos < len) {
                    char c = s.charAt(pos);
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                    else break;
                }
            }

            Object parseValue() {
                skipWs();
                if (pos >= len) throw new IllegalArgumentException("Unexpected end of JSON");
                char c = s.charAt(pos);
                return switch (c) {
                    case '{' -> parseObject();
                    case '[' -> parseArray();
                    case '"' -> parseString();
                    case 't' -> parseLiteral("true", Boolean.TRUE);
                    case 'f' -> parseLiteral("false", Boolean.FALSE);
                    case 'n' -> parseLiteral("null", null);
                    default -> {
                        if (c == '-' || (c >= '0' && c <= '9')) yield parseNumber();
                        throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
                    }
                };
            }

            Object parseLiteral(String lit, Object val) {
                if (s.startsWith(lit, pos)) {
                    pos += lit.length();
                    return val;
                }
                throw new IllegalArgumentException("Expected " + lit + " at " + pos);
            }

            Map<String, Object> parseObject() {
                pos++; // '{'
                Map<String, Object> map = new LinkedHashMap<>();
                skipWs();
                if (pos < len && s.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWs();
                    if (pos >= len || s.charAt(pos) != '"') {
                        throw new IllegalArgumentException("Expected string key at " + pos);
                    }
                    String key = parseString();
                    skipWs();
                    if (pos >= len || s.charAt(pos) != ':') {
                        throw new IllegalArgumentException("Expected ':' at " + pos);
                    }
                    pos++;
                    Object val = parseValue();
                    map.put(key, val);
                    skipWs();
                    if (pos >= len) throw new IllegalArgumentException("Unterminated object");
                    char sep = s.charAt(pos++);
                    if (sep == '}') break;
                    if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}' at " + (pos - 1));
                }
                return map;
            }

            List<Object> parseArray() {
                pos++; // '['
                List<Object> list = new ArrayList<>();
                skipWs();
                if (pos < len && s.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWs();
                    if (pos >= len) throw new IllegalArgumentException("Unterminated array");
                    char sep = s.charAt(pos++);
                    if (sep == ']') break;
                    if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']' at " + (pos - 1));
                }
                return list;
            }

            String parseString() {
                pos++; // '"'
                StringBuilder sb = new StringBuilder();
                while (pos < len) {
                    char c = s.charAt(pos++);
                    if (c == '"') return sb.toString();
                    if (c == '\\') {
                        if (pos >= len) throw new IllegalArgumentException("Unterminated escape");
                        char esc = s.charAt(pos++);
                        switch (esc) {
                            case '"' -> sb.append('"');
                            case '\\' -> sb.append('\\');
                            case '/' -> sb.append('/');
                            case 'b' -> sb.append('\b');
                            case 'f' -> sb.append('\f');
                            case 'n' -> sb.append('\n');
                            case 'r' -> sb.append('\r');
                            case 't' -> sb.append('\t');
                            case 'u' -> {
                                if (pos + 4 > len) throw new IllegalArgumentException("Invalid unicode escape");
                                String hex = s.substring(pos, pos + 4);
                                sb.append((char) Integer.parseInt(hex, 16));
                                pos += 4;
                            }
                            default -> throw new IllegalArgumentException("Invalid escape \\" + esc);
                        }
                    } else {
                        sb.append(c);
                    }
                }
                throw new IllegalArgumentException("Unterminated string");
            }

            Number parseNumber() {
                int start = pos;
                if (s.charAt(pos) == '-') pos++;
                while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
                boolean isFloat = false;
                if (pos < len && s.charAt(pos) == '.') {
                    isFloat = true;
                    pos++;
                    while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
                }
                if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                    isFloat = true;
                    pos++;
                    if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                    while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
                }
                String num = s.substring(start, pos);
                if (isFloat) return Double.parseDouble(num);
                long l = Long.parseLong(num);
                return l;
            }
        }
    }

    // ===== SecurityUtils.java =====
    /**
     * Security utilities: PBKDF2-HMAC-SHA256 password hashing, SHA-256 checksums, and secure tokens.
     */
    public static final class SecurityUtils {
        private static final SecureRandom RNG = new SecureRandom();
        private static final int PBKDF2_ITERATIONS = 65536;
        private static final int SALT_BYTES = 16;
        private static final int KEY_BITS = 256;

        private SecurityUtils() {}

        public static String hashPassword(String plainPassword) {
            byte[] salt = new byte[SALT_BYTES];
            RNG.nextBytes(salt);
            byte[] hash = pbkdf2(plainPassword.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS);
            return "pbkdf2$" + PBKDF2_ITERATIONS + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(hash);
        }

        public static boolean verifyPassword(String plainPassword, String storedHash) {
            if (plainPassword == null || storedHash == null) return false;
            String[] parts = storedHash.split("\\$");
            if (parts.length != 4 || !"pbkdf2".equals(parts[0])) return false;
            try {
                int iterations = Integer.parseInt(parts[1]);
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expected = Base64.getDecoder().decode(parts[3]);
                byte[] actual = pbkdf2(plainPassword.toCharArray(), salt, iterations, expected.length * 8);
                return MessageDigest.isEqual(expected, actual);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        private static byte[] pbkdf2(char[] password, byte[] salt, int iterations, int keyBits) {
            try {
                PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, keyBits);
                SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                return skf.generateSecret(spec).getEncoded();
            } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
                throw new IllegalStateException("PBKDF2 unavailable", e);
            }
        }

        public static String generateToken() {
            byte[] buf = new byte[32];
            RNG.nextBytes(buf);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        }

        public static String sha256String(String text) {
            return sha256Bytes((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        }

        public static String sha256Bytes(byte[] data) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                return HexFormat.of().formatHex(md.digest(data));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }

        public static String sha256File(Path path) throws IOException {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        md.update(buf, 0, n);
                    }
                }
                return HexFormat.of().formatHex(md.digest());
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }

        // --- AES-256-GCM authenticated encryption (for transport payload confidentiality) ---
        public static SecretKey deriveAesKey(String passphrase) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest((passphrase == null ? "" : passphrase).getBytes(StandardCharsets.UTF_8));
                return new SecretKeySpec(digest, "AES");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }

        public static byte[] encryptAesGcm(byte[] plaintext, SecretKey key) {
            try {
                byte[] iv = new byte[12];
                RNG.nextBytes(iv);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
                byte[] ct = cipher.doFinal(plaintext);
                byte[] out = new byte[iv.length + ct.length];
                System.arraycopy(iv, 0, out, 0, iv.length);
                System.arraycopy(ct, 0, out, iv.length, ct.length);
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("AES-GCM encrypt failed", e);
            }
        }

        public static byte[] decryptAesGcm(byte[] ivAndCiphertext, SecretKey key) {
            if (ivAndCiphertext == null || ivAndCiphertext.length < 13) {
                throw new IllegalArgumentException("Invalid AES-GCM payload");
            }
            try {
                byte[] iv = Arrays.copyOfRange(ivAndCiphertext, 0, 12);
                byte[] ct = Arrays.copyOfRange(ivAndCiphertext, 12, ivAndCiphertext.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                return cipher.doFinal(ct);
            } catch (Exception e) {
                throw new IllegalStateException("AES-GCM decrypt failed (wrong key or tampered data)", e);
            }
        }

        public static String encryptTextAesGcm(String text, SecretKey key) {
            return Base64.getEncoder().encodeToString(
                    encryptAesGcm((text == null ? "" : text).getBytes(StandardCharsets.UTF_8), key));
        }

        public static String decryptTextAesGcm(String base64Payload, SecretKey key) {
            return new String(decryptAesGcm(Base64.getDecoder().decode(base64Payload), key), StandardCharsets.UTF_8);
        }

        // --- TLS/SSL Context (PKCS12 keystore for wss://, https://, SSLSocket) ---
        public static SSLContext loadSslContext(Path keystorePath, String password) {
            try {
                char[] pass = (password == null ? "" : password).toCharArray();
                KeyStore ks = KeyStore.getInstance("PKCS12");
                try (InputStream in = Files.newInputStream(keystorePath)) {
                    ks.load(in, pass);
                }
                KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, pass);
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(kmf.getKeyManagers(), null, RNG);
                return ctx;
            } catch (Exception e) {
                throw new IllegalStateException("Cannot load TLS keystore (" + keystorePath + "): " + e.getMessage(), e);
            }
        }

        /** Trust-all SSLContext strictly for local lab/demo self-signed certificates. */
        public static SSLContext createTrustAllSslContext() {
            try {
                TrustManager[] trustAll = {
                    new X509TrustManager() {
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                    }
                };
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, trustAll, RNG);
                return ctx;
            } catch (Exception e) {
                throw new IllegalStateException("Cannot init client SSLContext", e);
            }
        }
    }

    // ===== Models.java =====
    /**
     * Domain models mapped directly 1:1 to the 11 normalized 3NF database tables,
     * plus Serializable DTOs used for Java Object Serialization over TCP (CMP180 Bài 6).
     */
    public static final class Models {
        private Models() {}

        public enum DocType { FOLDER, TEXT, CODE, WHITEBOARD, WORD, PDF, EXCEL, POWERPOINT, BINARY }
        public enum PermCode { OWNER, EDITOR, VIEWER }
        public enum ShapeType { PEN, LINE, RECT, OVAL, TEXT }

        public record Role(int roleId, String roleCode, String roleName) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record User(
                long userId,
                String username,
                String email,
                String passwordHash,
                String fullName,
                int roleId,
                boolean active,
                String createdAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;

            public Map<String, Object> toPublicMap(String roleCode) {
                return JsonUtil.obj(
                        "userId", userId,
                        "username", username,
                        "email", email,
                        "fullName", fullName,
                        "roleCode", roleCode
                );
            }
        }

        public record AuthSession(
                String tokenHash,
                long userId,
                String clientIp,
                long expiresAtEpochMs,
                boolean revoked
        ) {}

        public record Workspace(
                long workspaceId,
                String name,
                long ownerId,
                String storageFolder,
                String createdAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;

            public Map<String, Object> toMap() {
                return JsonUtil.obj(
                        "workspaceId", workspaceId,
                        "name", name,
                        "ownerId", ownerId,
                        "storageFolder", storageFolder,
                        "createdAt", createdAt
                );
            }
        }

        public record DocumentRecord(
                long docId,
                long workspaceId,
                Long parentDocId,
                String docName,
                DocType docType,
                String mimeType,
                String storagePath,
                long fileSize,
                String checksumSha256,
                long currentRevision,
                long ownerId,
                boolean deleted,
                String updatedAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;

            public Map<String, Object> toMap(String ownerUsername, String myPermission) {
                return JsonUtil.obj(
                        "docId", docId,
                        "workspaceId", workspaceId,
                        "parentDocId", parentDocId,
                        "docName", docName,
                        "docType", docType.name(),
                        "mimeType", mimeType,
                        "fileSize", fileSize,
                        "checksumSha256", checksumSha256 == null ? "" : checksumSha256,
                        "currentRevision", currentRevision,
                        "ownerId", ownerId,
                        "ownerUsername", ownerUsername == null ? "" : ownerUsername,
                        "myPermission", myPermission == null ? "" : myPermission,
                        "updatedAt", updatedAt
                );
            }
        }

        public record PermissionLevel(
                int permLevelId,
                String permCode,
                boolean canRead,
                boolean canWrite,
                boolean canShare,
                boolean canDelete
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record DocumentPermission(
                long docId,
                long userId,
                int permLevelId,
                long grantedBy,
                String grantedAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record DocumentVersion(
                long versionId,
                long docId,
                int versionNumber,
                long revisionNumber,
                String snapshotContent,
                String checksumSha256,
                String commitMessage,
                long createdBy,
                String createdAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;

            public Map<String, Object> toSummaryMap(String authorName) {
                return JsonUtil.obj(
                        "versionId", versionId,
                        "docId", docId,
                        "versionNumber", versionNumber,
                        "revisionNumber", revisionNumber,
                        "checksumSha256", checksumSha256,
                        "commitMessage", commitMessage,
                        "createdBy", createdBy,
                        "authorName", authorName,
                        "createdAt", createdAt,
                        "length", snapshotContent == null ? 0 : snapshotContent.length()
                );
            }
        }

        public record DocumentOperation(
                long opId,
                long docId,
                Long baseVersionId,
                long serverRevision,
                String opType,
                int positionIndex,
                String payloadText,
                int deleteLength,
                long userId,
                String createdAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record WhiteboardElement(
                long elementId,
                long docId,
                String elementUuid,
                ShapeType shapeType,
                String geometryJson,
                String strokeColor,
                int strokeWidth,
                boolean deleted,
                long createdBy,
                String updatedAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;

            public Map<String, Object> toMap() {
                return JsonUtil.obj(
                        "elementUuid", elementUuid,
                        "docId", docId,
                        "shapeType", shapeType.name(),
                        "geometryJson", geometryJson,
                        "strokeColor", strokeColor,
                        "strokeWidth", strokeWidth,
                        "deleted", deleted,
                        "createdBy", createdBy,
                        "updatedAt", updatedAt
                );
            }

            public static WhiteboardElement fromMap(Map<String, Object> m, long docId, long userId, String now) {
                return new WhiteboardElement(
                        0,
                        docId,
                        JsonUtil.getString(m, "elementUuid", ""),
                        ShapeType.valueOf(JsonUtil.getString(m, "shapeType", "PEN")),
                        JsonUtil.getString(m, "geometryJson", "{}"),
                        JsonUtil.getString(m, "strokeColor", "#1D4ED8"),
                        JsonUtil.getInt(m, "strokeWidth", 2),
                        JsonUtil.getBoolean(m, "deleted", false),
                        userId,
                        now
                );
            }
        }

        public record AuditLog(
                long logId,
                Long userId,
                Long docId,
                String actionCode,
                String sourceIp,
                String detailMessage,
                String createdAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        /**
         * Serializable metadata packet exchanged via ObjectOutputStream / ObjectInputStream
         * on TCP File Transfer Server (port 9090) — demonstrating CMP180 Bài 6.
         */
        public record FileMetaDTO(
                long docId,
                long workspaceId,
                Long parentDocId,
                String docName,
                String docType,
                long fileSize,
                String checksumSha256,
                long revision,
                String permission,
                String updatedAt
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }
    }

    // ===== Protocol.java =====
    /**
     * Shared network protocol constants, TCP File Transfer Serializable header,
     * and RFC 6455 WebSocket handshake + frame encoder/decoder.
     */
    public static final class Protocol {
        public static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        public static final int DEFAULT_WS_PORT = 8080;
        public static final int DEFAULT_TCP_PORT = 9090;
        public static final int DEFAULT_UDP_PORT = 9876;
        public static final String DEFAULT_MULTICAST_GROUP = "239.255.10.10";
        public static final int DEFAULT_MULTICAST_PORT = 9888;
        public static final int CHUNK_SIZE = 65536;

        // WebSocket message types
        public static final String MSG_AUTH_LOGIN = "AUTH_LOGIN";
        public static final String MSG_AUTH_REGISTER = "AUTH_REGISTER";
        public static final String MSG_AUTH_OK = "AUTH_OK";
        public static final String MSG_AUTH_LOGOUT = "AUTH_LOGOUT";
        public static final String MSG_ERROR = "ERROR";

        public static final String MSG_WS_LIST = "WS_LIST";
        public static final String MSG_DOC_LIST = "DOC_LIST";
        public static final String MSG_DOC_CREATE = "DOC_CREATE";
        public static final String MSG_DOC_RENAME = "DOC_RENAME";
        public static final String MSG_DOC_DELETE = "DOC_DELETE";
        public static final String MSG_DOC_CHANGED = "DOC_CHANGED";

        public static final String MSG_SUBSCRIBE = "SUBSCRIBE";
        public static final String MSG_UNSUBSCRIBE = "UNSUBSCRIBE";
        public static final String MSG_DOC_STATE = "DOC_STATE";
        public static final String MSG_OT_OP = "OT_OP";
        public static final String MSG_OT_ACK = "OT_ACK";
        public static final String MSG_OT_BROADCAST = "OT_BROADCAST";

        public static final String MSG_VER_SAVE = "VER_SAVE";
        public static final String MSG_VER_LIST = "VER_LIST";
        public static final String MSG_VER_GET = "VER_GET";
        public static final String MSG_VER_ROLLBACK = "VER_ROLLBACK";

        public static final String MSG_PERM_LIST = "PERM_LIST";
        public static final String MSG_PERM_SET = "PERM_SET";
        public static final String MSG_USER_LIST = "USER_LIST";

        public static final String MSG_WB_STATE = "WB_STATE";
        public static final String MSG_WB_OP = "WB_OP";
        public static final String MSG_WB_CLEAR = "WB_CLEAR";
        public static final String MSG_PRESENCE_LIST = "PRESENCE_LIST";
        public static final String MSG_AUDIT_LIST = "AUDIT_LIST";
        public static final String MSG_SYSTEM_NOTICE = "SYSTEM_NOTICE";
        public static final String MSG_CHAT_SEND = "CHAT_SEND";
        public static final String MSG_CHAT_MSG = "CHAT_MSG";
        public static final String MSG_CURSOR_MOVE = "CURSOR_MOVE";

        private static final String[] USER_COLORS = {
            "#3B82F6", "#10B981", "#F59E0B", "#EC4899", "#8B5CF6", "#06B6D4", "#F97316", "#22C55E"
        };

        public static String userColor(String username) {
            if (username == null || username.isEmpty()) return USER_COLORS[0];
            return USER_COLORS[Math.abs(username.hashCode()) % USER_COLORS.length];
        }

        // TCP File Transfer commands (Object Serialization header)
        public enum TcpCommand {
            UPLOAD, DOWNLOAD, STAT
        }

        /**
         * Serializable request header sent over TCP port 9090 before binary stream chunks.
         */
        public record FileTransferHeader(
                TcpCommand command,
                String token,
                long workspaceId,
                Long parentDocId,
                long docId,
                String fileName,
                long fileSize,
                String checksumSha256
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record FileTransferResponse(
                boolean ok,
                String message,
                long docId,
                long fileSize,
                String checksumSha256
        ) implements Serializable {
            private static final long serialVersionUID = 1L;
        }

        public record WsFrame(int opcode, String payload) {}

        private static final SecureRandom RNG = new SecureRandom();

        private Protocol() {}

        public static String computeWsAccept(String clientKey) {
            try {
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                byte[] digest = sha1.digest((clientKey.trim() + WS_GUID).getBytes(StandardCharsets.UTF_8));
                return Base64.getEncoder().encodeToString(digest);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-1 unavailable", e);
            }
        }

        /**
         * Write an RFC 6455 WebSocket frame. Server sends unmasked frames; client MUST send masked frames.
         */
        public static void writeWsFrame(OutputStream out, int opcode, byte[] payload, boolean mask) throws IOException {
            int len = payload.length;
            ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 14);
            frame.write(0x80 | (opcode & 0x0F)); // FIN=1

            int maskBit = mask ? 0x80 : 0x00;
            if (len <= 125) {
                frame.write(maskBit | len);
            } else if (len <= 65535) {
                frame.write(maskBit | 126);
                frame.write((len >>> 8) & 0xFF);
                frame.write(len & 0xFF);
            } else {
                frame.write(maskBit | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) {
                    frame.write((int) ((l >>> (8 * i)) & 0xFF));
                }
            }

            if (mask) {
                byte[] maskKey = new byte[4];
                RNG.nextBytes(maskKey);
                frame.write(maskKey);
                for (int i = 0; i < len; i++) {
                    frame.write((payload[i] ^ maskKey[i & 3]) & 0xFF);
                }
            } else {
                frame.write(payload);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        public static void writeWsText(OutputStream out, String text, boolean mask) throws IOException {
            writeWsFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8), mask);
        }

        /**
         * Read one complete RFC 6455 WebSocket frame (supports 7/16/64-bit length, masking,
         * and handles fragmented continuation frames transparently).
         */
        public static WsFrame readWsFrame(InputStream in) throws IOException {
            ByteArrayOutputStream msgBuf = new ByteArrayOutputStream();
            int firstOpcode = -1;

            while (true) {
                int b1 = in.read();
                if (b1 == -1) return null;
                int b2 = in.read();
                if (b2 == -1) throw new EOFException("Truncated WebSocket frame header");

                boolean fin = (b1 & 0x80) != 0;
                int opcode = b1 & 0x0F;
                boolean masked = (b2 & 0x80) != 0;
                long payloadLen = b2 & 0x7F;

                if (payloadLen == 126) {
                    int hi = readUnsignedByte(in);
                    int lo = readUnsignedByte(in);
                    payloadLen = (hi << 8) | lo;
                } else if (payloadLen == 127) {
                    payloadLen = 0;
                    for (int i = 0; i < 8; i++) {
                        payloadLen = (payloadLen << 8) | readUnsignedByte(in);
                    }
                }

                if (payloadLen > 32L * 1024L * 1024L) {
                    throw new IOException("WebSocket frame too large: " + payloadLen);
                }

                byte[] maskKey = null;
                if (masked) {
                    maskKey = readExact(in, 4);
                }

                byte[] payload = readExact(in, (int) payloadLen);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ maskKey[i & 3]);
                    }
                }

                // Control frames (ping=0x9, pong=0xA, close=0x8)
                if (opcode == 0x8 || opcode == 0x9 || opcode == 0xA) {
                    return new WsFrame(opcode, new String(payload, StandardCharsets.UTF_8));
                }

                if (opcode != 0x0) {
                    firstOpcode = opcode;
                }
                msgBuf.write(payload);

                if (fin) {
                    return new WsFrame(firstOpcode == -1 ? opcode : firstOpcode,
                            msgBuf.toString(StandardCharsets.UTF_8));
                }
            }
        }

        private static int readUnsignedByte(InputStream in) throws IOException {
            int b = in.read();
            if (b == -1) throw new EOFException("Unexpected EOF in WebSocket frame");
            return b;
        }

        private static byte[] readExact(InputStream in, int length) throws IOException {
            byte[] buf = new byte[length];
            int off = 0;
            while (off < length) {
                int n = in.read(buf, off, length - off);
                if (n == -1) throw new EOFException("Unexpected EOF reading WebSocket payload");
                off += n;
            }
            return buf;
        }
    }
}
