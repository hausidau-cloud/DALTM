package com.collabcommander;

import com.collabcommander.client.NetworkClients.*;
import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.common.OtEngine.OtTransformer;
import com.collabcommander.common.OtEngine.TextDiff;
import com.collabcommander.common.OtEngine.TextOp;
import com.collabcommander.server.DataStore.EmbeddedDataStore;
import com.collabcommander.server.ServerMain;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.SecretKey;
import javax.net.ssl.SSLContext;

/**
 * Zero-dependency comprehensive automated test suite covering:
 *   1. JsonUtil round-trip (Vietnamese UTF-8, escapes, nested objects/arrays)
 *   2. SecurityUtils (PBKDF2 password hashing, SHA-256)
 *   3. OT convergence (all 4 pairs, DELETE split around INSERT, 1000-trial fuzz test!)
 *   4. TextDiff line-level diff
 *   5. RFC 6455 WebSocket frame encoding/decoding (short, 16-bit, >65KB, Vietnamese UTF-8, masked/unmasked)
 *   6. EmbeddedDataStore 3NF constraints (FK, UK, persistence across reload)
 *   7. Full End-to-End Integration: Live Server + Alice (EDITOR) + Bob (EDITOR) + Viewer1 (VIEWER):
 *      - Auth & RBAC enforcement
 *      - Concurrent OT editing convergence over WebSocket + Pub/Sub
 *      - Version Snapshot, Diff & Rollback broadcast
 *      - Whiteboard realtime sync & persistence
 *      - TCP Chunked binary upload/download (>512 KB) with SHA-256 verification
 *      - UDP live cursor relay
 */
public class TestRunner {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== CollabCommander Automated Test Suite ===");
        runTest("JsonUtil UTF-8 & Escape Round-trip", TestRunner::testJsonUtil);
        runTest("SecurityUtils PBKDF2 & SHA-256", TestRunner::testSecurity);
        runTest("OT Exact Convergence (4 pairs + DELETE split)", TestRunner::testOtExact);
        runTest("OT Fuzz Convergence (1,000 random trials)", TestRunner::testOtFuzz);
        runTest("TextDiff Line Diff", TestRunner::testDiff);
        runTest("RFC 6455 WebSocket Framing (7/16/64-bit + UTF-8)", TestRunner::testWsFraming);
        runTest("EmbeddedDataStore 3NF FK/UK & Persistence", TestRunner::testDataStore3nf);
        runTest("AES-256-GCM Encrypt/Decrypt & Tamper Check", TestRunner::testAesGcm);
        runTest("E2E Integration (WS + OT + PubSub + Chat + Cursor + RBAC + WB + TCP + UDP + Web)", TestRunner::testEndToEnd);
        runTest("TLS/SSL Encrypted Server (wss:// + https:// + SSLSocket)", TestRunner::testTlsEndToEnd);

        System.out.println("==========================================");
        System.out.printf("RESULT: %d passed, %d failed%n", passed, failed);
        System.exit(failed > 0 ? 1 : 0);
    }

    private interface TestCase { void run() throws Exception; }

    private static void runTest(String name, TestCase tc) {
        try {
            tc.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t.getMessage());
            t.printStackTrace(System.out);
        }
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " | expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testJsonUtil() {
        Map<String, Object> in = JsonUtil.obj(
                "text", "Xin chào \"CollabCommander\"!\nDòng 2\t\\ok",
                "num", 1234567890123L,
                "dbl", 3.14,
                "bool", true,
                "nil", null,
                "arr", List.of("a", 2, JsonUtil.obj("k", "tiếng Việt"))
        );
        String json = JsonUtil.stringify(in);
        Map<String, Object> out = JsonUtil.parseObject(json);
        assertEq(in.get("text"), out.get("text"), "UTF-8/escape mismatch");
        assertEq(1234567890123L, JsonUtil.getLong(out, "num", 0), "long mismatch");
        assertEq(true, JsonUtil.getBoolean(out, "bool", false), "bool mismatch");
        assertTrue(out.get("nil") == null, "null mismatch");
    }

    private static void testSecurity() {
        String h1 = SecurityUtils.hashPassword("hieu123");
        String h2 = SecurityUtils.hashPassword("hieu123");
        assertTrue(!h1.equals(h2), "Salt must be random");
        assertTrue(SecurityUtils.verifyPassword("hieu123", h1), "Valid password must verify");
        assertTrue(!SecurityUtils.verifyPassword("wrong", h1), "Invalid password must fail");
        assertEq(64, SecurityUtils.sha256String("abc").length(), "SHA-256 hex length must be 64");
    }

    private static void testOtExact() {
        // 1. INSERT vs INSERT (different positions)
        checkConverge("abcdef", TextOp.insert(2, "XY", "a"), TextOp.insert(5, "Z", "b"), "INS/INS diff");
        // 2. INSERT vs INSERT (same position tie-breaker)
        checkConverge("abcdef", TextOp.insert(3, "AA", "a"), TextOp.insert(3, "BB", "b"), "INS/INS tie");
        // 3. DELETE spanning concurrent INSERT (split!)
        String res = checkConverge("0123456", TextOp.delete(1, 4, "a"), TextOp.insert(3, "XX", "b"), "DEL spans INS");
        assertEq("0XX56", res, "Split DELETE result");
        // 4. Overlapping DELETE vs DELETE
        String res2 = checkConverge("0123456", TextOp.delete(1, 3, "a"), TextOp.delete(2, 3, "b"), "DEL/DEL overlap");
        assertEq("056", res2, "Overlap DELETE result");
        // 5. Contained DELETE vs DELETE
        String res3 = checkConverge("0123456", TextOp.delete(2, 2, "a"), TextOp.delete(1, 4, "b"), "DEL/DEL contained");
        assertEq("056", res3, "Contained DELETE result");
    }

    private static String checkConverge(String doc, TextOp a, TextOp b, String label) {
        String aFirst = OtTransformer.applyAll(a.apply(doc), OtTransformer.transform(b, a));
        String bFirst = OtTransformer.applyAll(b.apply(doc), OtTransformer.transform(a, b));
        assertEq(aFirst, bFirst, "OT failed to converge for " + label);
        return aFirst;
    }

    private static void testOtFuzz() {
        Random rng = new Random(42);
        String alphabet = "abcdefgh0123456789";
        for (int i = 0; i < 1000; i++) {
            int len = rng.nextInt(15) + 1;
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < len; k++) sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
            String doc = sb.toString();
            TextOp a = randomOp(rng, doc.length(), "clientA");
            TextOp b = randomOp(rng, doc.length(), "clientB");
            checkConverge(doc, a, b, "fuzz#" + i + " a=" + a + " b=" + b);
        }
    }

    private static TextOp randomOp(Random rng, int docLen, String cid) {
        if (rng.nextBoolean() || docLen == 0) {
            int pos = rng.nextInt(docLen + 1);
            int n = rng.nextInt(4) + 1;
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < n; i++) s.append((char) ('A' + rng.nextInt(26)));
            return TextOp.insert(pos, s.toString(), cid);
        } else {
            int pos = rng.nextInt(docLen);
            int delLen = rng.nextInt(docLen - pos) + 1;
            return TextOp.delete(pos, delLen, cid);
        }
    }

    private static void testDiff() {
        List<TextDiff.DiffLine> d = TextDiff.diffLines("a\nb\nc", "a\nB\nc\nd");
        assertTrue(d.stream().anyMatch(l -> l.kind() == TextDiff.Kind.REMOVE && l.text().equals("b")), "missing REMOVE b");
        assertTrue(d.stream().anyMatch(l -> l.kind() == TextDiff.Kind.ADD && l.text().equals("B")), "missing ADD B");
        assertTrue(d.stream().anyMatch(l -> l.kind() == TextDiff.Kind.ADD && l.text().equals("d")), "missing ADD d");
    }

    private static void testWsFraming() throws Exception {
        for (String payload : List.of(
                "Xin chào WS ngắn",
                "D".repeat(300),        // 16-bit extended length
                "V".repeat(70_000)      // 64-bit extended length
        )) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Protocol.writeWsText(baos, payload, true);
            Protocol.WsFrame f = Protocol.readWsFrame(new ByteArrayInputStream(baos.toByteArray()));
            assertEq(0x1, f.opcode(), "opcode mismatch");
            assertEq(payload, f.payload(), "masked payload mismatch len=" + payload.length());

            ByteArrayOutputStream baos2 = new ByteArrayOutputStream();
            Protocol.writeWsText(baos2, payload, false);
            Protocol.WsFrame f2 = Protocol.readWsFrame(new ByteArrayInputStream(baos2.toByteArray()));
            assertEq(payload, f2.payload(), "unmasked payload mismatch len=" + payload.length());
        }
    }

    private static void testDataStore3nf() throws Exception {
        Path tmp = Files.createTempDirectory("cc_3nf_test");
        try {
            EmbeddedDataStore s1 = new EmbeddedDataStore(tmp.resolve("db").toString(), tmp.resolve("files").toString());
            s1.init();
            assertTrue(s1.findUserByUsername("hieu").isPresent(), "Seed user hieu missing");
            // Duplicate username must throw UK violation
            boolean threw = false;
            try {
                s1.createUser("hieu", "dup@test.local", "h", "Dup", 2);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            assertTrue(threw, "Duplicate username must fail UK check");
            // Invalid role_id must throw FK violation
            boolean fkThrew = false;
            try {
                s1.createUser("newu", "newu@test.local", "h", "New", 999);
            } catch (IllegalArgumentException e) {
                fkThrew = true;
            }
            assertTrue(fkThrew, "Invalid role_id must fail FK check");
            // Persistence across reload
            s1.createUser("charlie", "charlie@test.local", SecurityUtils.hashPassword("pass1234"), "Charlie", 2);
            EmbeddedDataStore s2 = new EmbeddedDataStore(tmp.resolve("db").toString(), tmp.resolve("files").toString());
            s2.init();
            assertTrue(s2.findUserByUsername("charlie").isPresent(), "Persisted user charlie missing after reload");
        } finally {
            deleteTree(tmp);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testEndToEnd() throws Exception {
        Path tmp = Files.createTempDirectory("cc_e2e_test");
        Properties cfg = new Properties();
        cfg.setProperty("db.mode", "embedded");
        cfg.setProperty("db.embedded.dir", tmp.resolve("db").toString());
        cfg.setProperty("storage.root", tmp.resolve("files").toString());
        cfg.setProperty("server.ws.port", "0");
        cfg.setProperty("server.web.port", "0");
        cfg.setProperty("server.tcp.port", "0");
        cfg.setProperty("server.udp.port", "0");
        cfg.setProperty("server.multicast.port", "19888");

        ServerMain srv = new ServerMain(cfg);
        srv.start();
        try {
            int wsPort = srv.getWsPort();
            int tcpPort = srv.getTcpPort();
            int udpPort = srv.getUdpPort();

            WsClient alice = new WsClient("127.0.0.1", wsPort);
            WsClient bob = new WsClient("127.0.0.1", wsPort);
            WsClient viewer = new WsClient("127.0.0.1", wsPort);
            alice.connect();
            bob.connect();
            viewer.connect();

            Map<String, Object> aAuth = alice.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "hieu", "password", "hieu123"), 5000);
            Map<String, Object> bAuth = bob.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "cuong", "password", "cuong123"), 5000);
            viewer.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "hau", "password", "hau123"), 5000);
            String aToken = JsonUtil.getString(aAuth, "token", "");
            assertTrue(!aToken.isEmpty() && !JsonUtil.getString(bAuth, "token", "").isEmpty(), "Auth token missing");

            // Create a fresh doc for OT testing
            Map<String, Object> created = alice.request(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "OtTest.txt", "docType", "TEXT", "content", "Hello World"), 5000);
            Map<String, Object> createdDoc = (Map<String, Object>) created.get("document");
            long docId = JsonUtil.getLong(createdDoc, "docId", 0);

            // Verify non-admin (alice) is BLOCKED from PERM_LIST / PERM_SET even as doc creator
            boolean aliceDenied = false;
            try {
                alice.request(JsonUtil.obj("type", Protocol.MSG_PERM_LIST, "docId", docId), 5000);
            } catch (IOException expected) {
                aliceDenied = expected.getMessage().contains("ADMIN");
            }
            assertTrue(aliceDenied, "Non-admin alice must NOT view/edit permissions");

            // Admin manages RBAC permissions: grant VIEWER to viewer1
            WsClient admin = new WsClient("127.0.0.1", wsPort);
            admin.connect();
            admin.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "admin", "password", "admin123"), 5000);
            List<Object> allUsers = (List<Object>) admin.request(JsonUtil.obj("type", Protocol.MSG_PERM_LIST, "docId", docId), 5000).get("users");
            long viewerId = allUsers.stream().map(u -> (Map<String, Object>) u)
                    .filter(u -> "hau".equals(JsonUtil.getString(u, "username", "")))
                    .mapToLong(u -> JsonUtil.getLong(u, "userId", 0)).findFirst().orElseThrow();
            admin.request(JsonUtil.obj("type", Protocol.MSG_PERM_SET, "docId", docId, "userId", viewerId, "permCode", "VIEWER"), 5000);
            // Notification test: ALL members (admin + cuong) receive NOTIFY when hieu creates a file
            CountDownLatch adminAlertLatch = new CountDownLatch(1);
            CountDownLatch cuongAlertLatch = new CountDownLatch(1);
            admin.addEventListener(m -> {
                if ("NOTIFY".equals(JsonUtil.getString(m, "type", ""))
                        && "hieu".equals(JsonUtil.getString(m, "actor", ""))) {
                    adminAlertLatch.countDown();
                }
            });
            bob.addEventListener(m -> {
                if ("NOTIFY".equals(JsonUtil.getString(m, "type", ""))
                        && "hieu".equals(JsonUtil.getString(m, "actor", ""))) {
                    cuongAlertLatch.countDown();
                }
            });
            alice.request(JsonUtil.obj("type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "BaoCaoMoi.txt", "docType", "TEXT", "content", "alert test"), 5000);
            assertTrue(adminAlertLatch.await(3, TimeUnit.SECONDS), "Admin must receive live NOTIFY on file create");
            assertTrue(cuongAlertLatch.await(3, TimeUnit.SECONDS), "Members must ALSO receive live NOTIFY on file create");
            List<Object> alertHist = (List<Object>) alice.request(JsonUtil.obj("type", "ALERTS_LIST"), 5000).get("alerts");
            assertTrue(!alertHist.isEmpty(), "ALERTS_LIST must return persisted alerts for all users");

            // Admin-only MEMBER_STATS test: shows online status & active seconds
            Map<String, Object> mStats = admin.request(JsonUtil.obj("type", "MEMBER_STATS"), 5000);
            List<Object> membersList = (List<Object>) mStats.getOrDefault("members", List.of());
            assertTrue(membersList.size() >= 4, "MEMBER_STATS must list all members");
            boolean hieuOnline = membersList.stream().map(x -> (Map<String, Object>) x)
                    .anyMatch(x -> "hieu".equals(JsonUtil.getString(x, "username", "")) && JsonUtil.getBoolean(x, "online", false));
            assertTrue(hieuOnline, "hieu must be marked online in MEMBER_STATS");
            boolean hieuBlockedStats = false;
            try { alice.request(JsonUtil.obj("type", "MEMBER_STATS"), 5000); } catch (IOException ex) { hieuBlockedStats = true; }
            assertTrue(hieuBlockedStats, "Non-admin must NOT access MEMBER_STATS");

            // Admin-only ADMIN_CREATE_USER test: create new member & verify non-admin blocked
            boolean hieuBlockedCreate = false;
            try {
                alice.request(JsonUtil.obj("type", "ADMIN_CREATE_USER", "username", "hack", "password", "123456"), 5000);
            } catch (IOException ex) { hieuBlockedCreate = true; }
            assertTrue(hieuBlockedCreate, "Non-admin must NOT create accounts via ADMIN_CREATE_USER");
            Map<String, Object> newMem = admin.request(JsonUtil.obj(
                    "type", "ADMIN_CREATE_USER", "username", "minh1", "password", "minh123",
                    "fullName", "Minh Test", "roleCode", "MEMBER", "defaultPerm", "EDITOR"), 5000);
            assertEq("ADMIN_CREATE_USER", newMem.get("type"), "Admin must create new member");
            admin.close();

            // Verify creating real WORD (.docx) and PDF (.pdf) documents + DOCX preview extraction
            Map<String, Object> pdfCreated = alice.request(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "BaoCao.pdf", "docType", "PDF", "content", ""), 5000);
            assertEq("PDF", JsonUtil.getString((Map<String, Object>) pdfCreated.get("document"), "docType", ""), "PDF docType");
            byte[] pdfBytes = Files.readAllBytes(tmp.resolve("files/ws_shared_cmp180/BaoCao.pdf"));
            assertTrue(new String(pdfBytes, 0, 8, StandardCharsets.ISO_8859_1).startsWith("%PDF-1.4"), "Valid PDF header");

            Map<String, Object> docxCreated = alice.request(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "DeCuong.docx", "docType", "WORD", "content", "Xin chao Word!"), 5000);
            long docxId = JsonUtil.getLong((Map<String, Object>) docxCreated.get("document"), "docId", 0);
            assertEq("WORD", JsonUtil.getString((Map<String, Object>) docxCreated.get("document"), "docType", ""), "WORD docType");
            byte[] docxBytes = Files.readAllBytes(tmp.resolve("files/ws_shared_cmp180/DeCuong.docx"));
            assertTrue(docxBytes.length > 100 && docxBytes[0] == 'P' && docxBytes[1] == 'K', "Valid DOCX ZIP header");
            Map<String, Object> docxPreview = alice.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docxId), 5000);
            assertEq("Xin chao Word!", JsonUtil.getString(docxPreview, "content", ""), "DOCX preview text must extract cleanly");
            assertTrue(!JsonUtil.getBoolean(docxPreview, "readOnlyPreview", true), "DOCX must be editable realtime like Google Docs");
            long docxRev = JsonUtil.getLong(docxPreview, "revision", 0);
            // Both hieu and cuong edit the same .docx simultaneously!
            bob.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docxId), 5000);
            alice.request(JsonUtil.obj("type", Protocol.MSG_OT_OP, "docId", docxId, "baseRevision", docxRev,
                    "op", TextOp.insert(0, "[HIEU] ", "hieu").toMap()), 5000);
            bob.request(JsonUtil.obj("type", Protocol.MSG_OT_OP, "docId", docxId, "baseRevision", docxRev,
                    "op", TextOp.insert(14, " [CUONG]", "cuong").toMap()), 5000);
            String mergedDocxText = com.collabcommander.server.Services.WorkspaceService.extractDocxPreviewText(
                    tmp.resolve("files/ws_shared_cmp180/DeCuong.docx"));
            assertEq("[HIEU] Xin chao Word! [CUONG]", mergedDocxText, "Saved .docx on disk must contain BOTH users' edits!");

            // Subscribe all 3 clients
            CountDownLatch bobGotAlice = new CountDownLatch(1);
            bob.addEventListener(m -> {
                if (Protocol.MSG_OT_BROADCAST.equals(JsonUtil.getString(m, "type", ""))) bobGotAlice.countDown();
            });
            Map<String, Object> aState = alice.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 5000);
            bob.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 5000);
            viewer.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 5000);
            long baseRev = JsonUtil.getLong(aState, "revision", 0);

            // Viewer MUST be rejected when attempting to edit
            boolean viewerBlocked = false;
            try {
                viewer.request(JsonUtil.obj("type", Protocol.MSG_OT_OP, "docId", docId, "baseRevision", baseRev,
                        "op", TextOp.insert(0, "HACK", "v").toMap()), 5000);
            } catch (IOException ex) {
                viewerBlocked = true;
            }
            assertTrue(viewerBlocked, "VIEWER must be rejected from editing");

            // Alice & Bob send concurrent ops at exact same baseRevision
            alice.request(JsonUtil.obj("type", Protocol.MSG_OT_OP, "docId", docId, "baseRevision", baseRev,
                    "op", TextOp.insert(0, ">>> ", "alice").toMap()), 5000);
            bob.request(JsonUtil.obj("type", Protocol.MSG_OT_OP, "docId", docId, "baseRevision", baseRev,
                    "op", TextOp.insert(11, "!!!", "bob").toMap()), 5000);
            assertTrue(bobGotAlice.await(3, TimeUnit.SECONDS), "Bob should receive Pub/Sub OT broadcast");

            // Re-fetch authoritative state from server -> must contain BOTH edits!
            Map<String, Object> finalState = alice.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 5000);
            assertEq(">>> Hello World!!!", JsonUtil.getString(finalState, "content", ""), "Server OT result mismatch");

            // Snapshot & Rollback test
            Map<String, Object> vList = alice.request(JsonUtil.obj("type", Protocol.MSG_VER_LIST, "docId", docId), 5000);
            List<Object> vers = (List<Object>) vList.get("versions");
            long v1Id = JsonUtil.getLong((Map<String, Object>) vers.get(vers.size() - 1), "versionId", 0);
            Map<String, Object> rolled = alice.request(JsonUtil.obj("type", Protocol.MSG_VER_ROLLBACK, "docId", docId, "versionId", v1Id), 5000);
            assertEq("Hello World", JsonUtil.getString(rolled, "content", ""), "Rollback content mismatch");

            // Whiteboard realtime test
            Map<String, Object> wbDoc = (Map<String, Object>) alice.request(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "Board.wb", "docType", "WHITEBOARD", "content", ""), 5000).get("document");
            long wbId = JsonUtil.getLong(wbDoc, "docId", 0);
            CountDownLatch wbLatch = new CountDownLatch(1);
            bob.addEventListener(m -> {
                if (Protocol.MSG_WB_OP.equals(JsonUtil.getString(m, "type", ""))) wbLatch.countDown();
            });
            alice.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "wb:" + wbId), 5000);
            bob.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "wb:" + wbId), 5000);
            alice.request(JsonUtil.obj("type", Protocol.MSG_WB_OP, "docId", wbId, "element", JsonUtil.obj(
                    "elementUuid", UUID.randomUUID().toString(), "shapeType", "RECT",
                    "geometryJson", "{\"x1\":10,\"y1\":10,\"x2\":100,\"y2\":80}",
                    "strokeColor", "#1D4ED8", "strokeWidth", 2, "deleted", false)), 5000);
            assertTrue(wbLatch.await(3, TimeUnit.SECONDS), "Bob must receive Whiteboard draw event");

            // TCP File Upload & Download (512 KB binary + SHA-256 check)
            byte[] binData = new byte[512 * 1024];
            new Random(7).nextBytes(binData);
            Path upFile = tmp.resolve("payload_512k.bin");
            Files.write(upFile, binData);
            String expectedSha = SecurityUtils.sha256File(upFile);

            TcpFileClient tcp = new TcpFileClient("127.0.0.1", tcpPort);
            FileTransferResponse upResp = tcp.upload(aToken, 1L, null, upFile, null);
            assertTrue(upResp.ok(), "TCP upload failed: " + upResp.message());
            assertEq(expectedSha, upResp.checksumSha256(), "TCP upload SHA-256 mismatch");

            Path downFile = tmp.resolve("downloaded_512k.bin");
            FileTransferResponse downResp = tcp.download(aToken, upResp.docId(), downFile, null);
            assertTrue(downResp.ok(), "TCP download failed: " + downResp.message());
            assertEq(expectedSha, SecurityUtils.sha256File(downFile), "TCP download SHA-256 mismatch");

            // UDP live cursor relay
            CountDownLatch udpLatch = new CountDownLatch(1);
            UdpPresenceClient ua = new UdpPresenceClient("127.0.0.1", udpPort);
            UdpPresenceClient ub = new UdpPresenceClient("127.0.0.1", udpPort);
            ua.start(m -> {});
            ub.start(m -> {
                if ("hieu".equals(JsonUtil.getString(m, "username", ""))
                        && JsonUtil.getInt(m, "caret", -1) == 7) {
                    udpLatch.countDown();
                }
            });
            ub.sendCursor("cuong", docId, 3);
            Thread.sleep(100);
            ua.sendCursor("hieu", docId, 7);
            assertTrue(udpLatch.await(3, TimeUnit.SECONDS), "Bob must receive Alice's UDP cursor");
            ua.close();
            ub.close();

            // Built-in Web HTTP Server test (/api/config, static index.html, upload & download)
            int webPort = srv.getWebPort();
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            var cfgResp = http.send(java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://127.0.0.1:" + webPort + "/api/config")).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEq(200, cfgResp.statusCode(), "GET /api/config status");
            Map<String, Object> cfgJson = JsonUtil.parseObject(cfgResp.body());
            assertEq((long) wsPort, JsonUtil.getLong(cfgJson, "wsPort", -1), "/api/config wsPort mismatch");

            var htmlResp = http.send(java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://127.0.0.1:" + webPort + "/")).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEq(200, htmlResp.statusCode(), "GET / status");
            assertTrue(htmlResp.body().contains("CollabCommander"), "index.html must contain brand");

            byte[] webPayload = "Xin chào từ Web HTTP upload!".getBytes(StandardCharsets.UTF_8);
            var upHttp = http.send(java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://127.0.0.1:" + webPort + "/api/upload?token=" + aToken + "&workspaceId=1&fileName=web_note.txt"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(webPayload)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEq(200, upHttp.statusCode(), "POST /api/upload status: " + upHttp.body());
            long webDocId = JsonUtil.getLong(JsonUtil.parseObject(upHttp.body()), "docId", 0);
            var dlHttp = http.send(java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://127.0.0.1:" + webPort + "/api/download?token=" + aToken + "&docId=" + webDocId))
                    .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEq(200, dlHttp.statusCode(), "GET /api/download status");
            assertEq(SecurityUtils.sha256Bytes(webPayload), SecurityUtils.sha256Bytes(dlHttp.body()), "HTTP upload/download SHA-256 mismatch");

            // Realtime Chat Pub/Sub & Colored Cursor over WebSocket
            CountDownLatch chatLatch = new CountDownLatch(1);
            CountDownLatch cursorLatch = new CountDownLatch(1);
            bob.addEventListener(m -> {
                String t = JsonUtil.getString(m, "type", "");
                if (Protocol.MSG_CHAT_MSG.equals(t)
                        && "Xin chào từ Hiệu!".equals(JsonUtil.getString(m, "text", ""))
                        && !JsonUtil.getString(m, "color", "").isBlank()) {
                    chatLatch.countDown();
                } else if (Protocol.MSG_CURSOR_MOVE.equals(t)
                        && "hieu".equals(JsonUtil.getString(m, "username", ""))
                        && JsonUtil.getInt(m, "line", 0) == 4) {
                    cursorLatch.countDown();
                }
            });
            alice.request(JsonUtil.obj("type", Protocol.MSG_CHAT_SEND, "docId", docId, "text", "Xin chào từ Hiệu!"), 4000);
            alice.sendFireAndForget(JsonUtil.obj("type", Protocol.MSG_CURSOR_MOVE, "docId", docId, "caret", 12, "line", 4, "col", 3));
            assertTrue(chatLatch.await(3, TimeUnit.SECONDS), "Bob must receive Alice's realtime CHAT_MSG");
            assertTrue(cursorLatch.await(3, TimeUnit.SECONDS), "Bob must receive Alice's colored CURSOR_MOVE");

            // Late joiner (hau) MUST see prior chatHistory when opening the same doc!
            Map<String, Object> hauDocState = viewer.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 5000);
            List<Object> hist = (List<Object>) hauDocState.getOrDefault("chatHistory", List.of());
            assertTrue(hist.stream().map(x -> (Map<String, Object>) x)
                    .anyMatch(x -> "Xin chào từ Hiệu!".equals(JsonUtil.getString(x, "text", ""))),
                    "Late joiner must receive saved chatHistory!");

            alice.close();
            bob.close();
            viewer.close();
        } finally {
            srv.stop();
            deleteTree(tmp);
        }
    }

    private static void testAesGcm() {
        SecretKey key = SecurityUtils.deriveAesKey("CollabCommander-CMP180-AES256-GCM-Key");
        SecretKey wrongKey = SecurityUtils.deriveAesKey("wrong-passphrase");
        String secret = "Dữ liệu mật CMP180 — Tổng hợp AES-256-GCM!";
        String enc = SecurityUtils.encryptTextAesGcm(secret, key);
        assertEq(secret, SecurityUtils.decryptTextAesGcm(enc, key), "AES-256-GCM round-trip");
        boolean wrongRejected = false;
        try { SecurityUtils.decryptTextAesGcm(enc, wrongKey); } catch (Exception expected) { wrongRejected = true; }
        assertTrue(wrongRejected, "Wrong AES key must fail GCM authentication");
        byte[] raw = Base64.getDecoder().decode(enc);
        raw[raw.length - 1] ^= 0x01;
        boolean tamperRejected = false;
        try { SecurityUtils.decryptAesGcm(raw, key); } catch (Exception expected) { tamperRejected = true; }
        assertTrue(tamperRejected, "Tampered ciphertext must fail GCM tag check");
    }

    private static void testTlsEndToEnd() throws Exception {
        Path ks = Paths.get("cert/collab_keystore.p12");
        assertTrue(Files.exists(ks), "TLS keystore cert/collab_keystore.p12 must exist");
        Path tmp = Files.createTempDirectory("cc_tls_test");
        Properties cfg = new Properties();
        cfg.setProperty("db.mode", "embedded");
        cfg.setProperty("db.embedded.dir", tmp.resolve("db").toString());
        cfg.setProperty("storage.root", tmp.resolve("files").toString());
        cfg.setProperty("tls.enabled", "true");
        cfg.setProperty("tls.keystore", ks.toString());
        cfg.setProperty("tls.password", "collab123");
        cfg.setProperty("server.ws.port", "0");
        cfg.setProperty("server.web.port", "0");
        cfg.setProperty("server.tcp.port", "0");
        cfg.setProperty("server.udp.port", "0");
        cfg.setProperty("server.multicast.port", "19889");
        ServerMain srv = new ServerMain(cfg);
        srv.start();
        try {
            SSLContext trustAll = SecurityUtils.createTrustAllSslContext();
            WsClient wss = new WsClient("127.0.0.1", srv.getWsPort(), trustAll);
            wss.connect();
            Map<String, Object> resp = wss.request(JsonUtil.obj(
                    "type", Protocol.MSG_AUTH_LOGIN, "username", "hieu", "password", "hieu123"), 5000);
            assertEq(Protocol.MSG_AUTH_OK, resp.get("type"), "wss:// AUTH_LOGIN over TLS must succeed");
            String token = JsonUtil.getString(resp, "token", "");
            wss.close();

            // Verify TLS TCP file upload via SSLSocket
            Path src = tmp.resolve("tls_secret.txt");
            byte[] payload = "Nội dung bảo mật truyền qua TLS SSLSocket!".getBytes(StandardCharsets.UTF_8);
            Files.write(src, payload);
            TcpFileClient tlsTcp = new TcpFileClient("127.0.0.1", srv.getTcpPort(), trustAll);
            FileTransferResponse up = tlsTcp.upload(token, 1, null, src, null);
            assertTrue(up.ok(), "TLS TCP upload must succeed: " + up.message());
            assertEq(SecurityUtils.sha256Bytes(payload), up.checksumSha256(), "TLS upload SHA-256 mismatch");

            // Verify https:// /api/config returns tlsEnabled=true
            var httpsClient = java.net.http.HttpClient.newBuilder().sslContext(trustAll).build();
            var cfgResp = httpsClient.send(java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("https://127.0.0.1:" + srv.getWebPort() + "/api/config")).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEq(200, cfgResp.statusCode(), "https:// /api/config must return 200");
            assertTrue(JsonUtil.getBoolean(JsonUtil.parseObject(cfgResp.body()), "tlsEnabled", false), "tlsEnabled must be true");
        } finally {
            srv.stop();
            deleteTree(tmp);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        }
    }
}
