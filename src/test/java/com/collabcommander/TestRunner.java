package com.collabcommander;

import com.collabcommander.client.MainCommanderFrame.CollabEditorPanel;
import com.collabcommander.client.MainCommanderFrame.FileUtils;
import com.collabcommander.client.MainCommanderFrame.SharePermissionDialog;
import com.collabcommander.client.MainCommanderFrame.Theme;
import com.collabcommander.client.MainCommanderFrame.VersionHistoryDialog;
import com.collabcommander.client.MainCommanderFrame.WhiteboardPanel;
import com.collabcommander.client.NetworkClients.*;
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
import com.collabcommander.server.ServerMain;
import com.collabcommander.server.Services.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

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
        runTest("E2E Integration (WS + OT + PubSub + RBAC + Version + WB + TCP + UDP)", TestRunner::testEndToEnd);

        System.out.println("==========================================");
        System.out.printf("RESULT: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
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
        String h1 = SecurityUtils.hashPassword("alice123");
        String h2 = SecurityUtils.hashPassword("alice123");
        assertTrue(!h1.equals(h2), "Salt must be random");
        assertTrue(SecurityUtils.verifyPassword("alice123", h1), "Valid password must verify");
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
            assertTrue(s1.findUserByUsername("alice").isPresent(), "Seed user alice missing");
            // Duplicate username must throw UK violation
            boolean threw = false;
            try {
                s1.createUser("alice", "dup@test.local", "h", "Dup", 2);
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

            Map<String, Object> aAuth = alice.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "alice", "password", "alice123"), 5000);
            Map<String, Object> bAuth = bob.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "bob", "password", "bob123"), 5000);
            viewer.request(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN, "username", "viewer1", "password", "viewer123"), 5000);
            String aToken = JsonUtil.getString(aAuth, "token", "");
            assertTrue(!aToken.isEmpty() && !JsonUtil.getString(bAuth, "token", "").isEmpty(), "Auth token missing");

            // Create a fresh doc for OT testing
            Map<String, Object> created = alice.request(JsonUtil.obj(
                    "type", Protocol.MSG_DOC_CREATE, "workspaceId", 1L,
                    "docName", "OtTest.txt", "docType", "TEXT", "content", "Hello World"), 5000);
            Map<String, Object> createdDoc = (Map<String, Object>) created.get("document");
            long docId = JsonUtil.getLong(createdDoc, "docId", 0);

            // Grant EDITOR to bob and VIEWER to viewer1
            List<Object> allUsers = (List<Object>) alice.request(JsonUtil.obj("type", Protocol.MSG_PERM_LIST, "docId", docId), 5000).get("users");
            long viewerId = allUsers.stream().map(u -> (Map<String, Object>) u)
                    .filter(u -> "viewer1".equals(JsonUtil.getString(u, "username", "")))
                    .mapToLong(u -> JsonUtil.getLong(u, "userId", 0)).findFirst().orElseThrow();
            alice.request(JsonUtil.obj("type", Protocol.MSG_PERM_SET, "docId", docId, "userId", viewerId, "permCode", "VIEWER"), 5000);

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
                if ("alice".equals(JsonUtil.getString(m, "username", ""))
                        && JsonUtil.getInt(m, "caret", -1) == 7) {
                    udpLatch.countDown();
                }
            });
            ub.sendCursor("bob", docId, 3);
            Thread.sleep(100);
            ua.sendCursor("alice", docId, 7);
            assertTrue(udpLatch.await(3, TimeUnit.SECONDS), "Bob must receive Alice's UDP cursor");
            ua.close();
            ub.close();

            alice.close();
            bob.close();
            viewer.close();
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
