package com.collabcommander.common;

import com.collabcommander.common.CoreUtils.JsonUtil;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Động cơ cộng tác thời gian thực: TextOp, Operational Transformation (OT) và TextDiff (LCS). */
public final class OtEngine {
    private OtEngine() {}

    // ===== TextOp.java =====
    /**
     * Immutable atomic text edit operation used by the Operational Transformation (OT) engine.
     */
    public record TextOp(OpType type, int pos, String text, int length, String clientId) implements Serializable {
        private static final long serialVersionUID = 1L;

        public enum OpType { INSERT, DELETE }

        public TextOp {
            if (type == null) throw new IllegalArgumentException("type is null");
            if (pos < 0) pos = 0;
            if (text == null) text = "";
            if (length < 0) length = 0;
            if (clientId == null) clientId = "";
            if (type == OpType.INSERT) {
                length = 0;
            } else {
                text = "";
            }
        }

        public static TextOp insert(int pos, String text, String clientId) {
            return new TextOp(OpType.INSERT, pos, text, 0, clientId);
        }

        public static TextOp delete(int pos, int length, String clientId) {
            return new TextOp(OpType.DELETE, pos, "", length, clientId);
        }

        public boolean isNoOp() {
            return (type == OpType.INSERT && text.isEmpty())
                    || (type == OpType.DELETE && length == 0);
        }

        public String apply(String doc) {
            if (doc == null) doc = "";
            int safePos = Math.max(0, Math.min(pos, doc.length()));
            if (type == OpType.INSERT) {
                if (text.isEmpty()) return doc;
                return doc.substring(0, safePos) + text + doc.substring(safePos);
            } else {
                if (length <= 0 || safePos >= doc.length()) return doc;
                int safeEnd = Math.min(doc.length(), safePos + length);
                return doc.substring(0, safePos) + doc.substring(safeEnd);
            }
        }

        public Map<String, Object> toMap() {
            return JsonUtil.obj(
                    "opType", type.name(),
                    "pos", pos,
                    "text", text,
                    "length", length,
                    "clientId", clientId
            );
        }

        public static TextOp fromMap(Map<String, Object> map) {
            OpType t = OpType.valueOf(JsonUtil.getString(map, "opType", "INSERT"));
            int p = JsonUtil.getInt(map, "pos", 0);
            String txt = JsonUtil.getString(map, "text", "");
            int len = JsonUtil.getInt(map, "length", 0);
            String cid = JsonUtil.getString(map, "clientId", "");
            return new TextOp(t, p, txt, len, cid);
        }
    }

    // ===== OtTransformer.java =====
    /**
     * Complete Operational Transformation (OT) engine supporting all 4 pairs of
     * concurrent INSERT/DELETE operations, including splitting a DELETE around an INSERT
     * so that all replicas strictly converge to the exact same text.
     */
    public static final class OtTransformer {

        private OtTransformer() {}

        /**
         * Transform a single incoming op against a single op already applied by the Server.
         * Returns 0, 1, or 2 operations (2 occurs when a DELETE spans across a concurrent INSERT).
         */
        public static List<TextOp> transform(TextOp incoming, TextOp applied) {
            if (incoming == null || incoming.isNoOp()) return Collections.emptyList();
            if (applied == null || applied.isNoOp()) return List.of(incoming);

            if (incoming.type() == TextOp.OpType.INSERT && applied.type() == TextOp.OpType.INSERT) {
                int newPos = incoming.pos();
                if (applied.pos() < incoming.pos()
                        || (applied.pos() == incoming.pos() && applied.clientId().compareTo(incoming.clientId()) < 0)) {
                    newPos += applied.text().length();
                }
                return List.of(TextOp.insert(newPos, incoming.text(), incoming.clientId()));
            }

            if (incoming.type() == TextOp.OpType.INSERT && applied.type() == TextOp.OpType.DELETE) {
                int delStart = applied.pos();
                int delEnd = applied.pos() + applied.length();
                int newPos = incoming.pos();
                if (delEnd <= incoming.pos()) {
                    newPos -= applied.length();
                } else if (delStart < incoming.pos()) {
                    newPos = delStart;
                }
                return List.of(TextOp.insert(newPos, incoming.text(), incoming.clientId()));
            }

            if (incoming.type() == TextOp.OpType.DELETE && applied.type() == TextOp.OpType.INSERT) {
                int delStart = incoming.pos();
                int delEnd = incoming.pos() + incoming.length();
                int insPos = applied.pos();
                int insLen = applied.text().length();

                if (insPos <= delStart) {
                    return List.of(TextOp.delete(delStart + insLen, incoming.length(), incoming.clientId()));
                }
                if (insPos >= delEnd) {
                    return List.of(incoming);
                }
                // Concurrent INSERT sits strictly inside incoming DELETE -> split into 2 DELETEs
                int leftLen = insPos - delStart;
                int rightLen = delEnd - insPos;
                TextOp left = TextOp.delete(delStart, leftLen, incoming.clientId());
                // After left DELETE executes, the inserted block shifts left to delStart
                TextOp right = TextOp.delete(delStart + insLen, rightLen, incoming.clientId());
                return List.of(left, right);
            }

            // DELETE vs DELETE
            int aStart = incoming.pos();
            int aEnd = incoming.pos() + incoming.length();
            int bStart = applied.pos();
            int bEnd = applied.pos() + applied.length();

            int overlapStart = Math.max(aStart, bStart);
            int overlapEnd = Math.min(aEnd, bEnd);
            int overlap = Math.max(0, overlapEnd - overlapStart);

            int newLen = incoming.length() - overlap;
            if (newLen <= 0) return Collections.emptyList();

            int newPos = (aStart <= bStart)
                    ? aStart
                    : aStart - Math.min(applied.length(), aStart - bStart);
            return List.of(TextOp.delete(newPos, newLen, incoming.clientId()));
        }

        /**
         * Transform a list of pending ops against a single already-applied op.
         * Each subsequent op in the resulting list stays valid sequentially.
         */
        public static List<TextOp> transformAgainstApplied(List<TextOp> incomingOps, TextOp applied) {
            if (incomingOps.isEmpty()) return Collections.emptyList();
            List<TextOp> result = new ArrayList<>();
            List<TextOp> residualApplied = new ArrayList<>();
            residualApplied.add(applied);

            for (TextOp inc : incomingOps) {
                List<TextOp> curInc = new ArrayList<>();
                curInc.add(inc);
                List<TextOp> nextApplied = new ArrayList<>();
                for (TextOp app : residualApplied) {
                    List<TextOp> updatedInc = new ArrayList<>();
                    for (TextOp iPart : curInc) {
                        updatedInc.addAll(transform(iPart, app));
                    }
                    curInc = updatedInc;
                    nextApplied.addAll(transform(app, inc));
                }
                residualApplied = nextApplied;
                result.addAll(curInc);
            }
            return result;
        }

        /**
         * Transform an incoming op against an ordered history of ops applied since incoming's baseRevision.
         */
        public static List<TextOp> transformAgainstHistory(TextOp incoming, List<TextOp> history) {
            List<TextOp> current = List.of(incoming);
            for (TextOp applied : history) {
                current = transformAgainstApplied(current, applied);
                if (current.isEmpty()) break;
            }
            return current;
        }

        public static String applyAll(String doc, List<TextOp> ops) {
            String cur = doc == null ? "" : doc;
            for (TextOp op : ops) {
                cur = op.apply(cur);
            }
            return cur;
        }

        /**
         * Compute the minimal single edit op (INSERT or DELETE) transforming oldText -> newText.
         * Used by the Swing editor when the user types, pastes, or deletes text.
         */
        public static List<TextOp> computeOps(String oldText, String newText, String clientId) {
            if (oldText.equals(newText)) return Collections.emptyList();
            int prefix = 0;
            int minLen = Math.min(oldText.length(), newText.length());
            while (prefix < minLen && oldText.charAt(prefix) == newText.charAt(prefix)) {
                prefix++;
            }
            int oldEnd = oldText.length();
            int newEnd = newText.length();
            while (oldEnd > prefix && newEnd > prefix && oldText.charAt(oldEnd - 1) == newText.charAt(newEnd - 1)) {
                oldEnd--;
                newEnd--;
            }
            List<TextOp> ops = new ArrayList<>();
            if (oldEnd > prefix) {
                ops.add(TextOp.delete(prefix, oldEnd - prefix, clientId));
            }
            if (newEnd > prefix) {
                ops.add(TextOp.insert(prefix, newText.substring(prefix, newEnd), clientId));
            }
            return ops;
        }
    }

    // ===== TextDiff.java =====
    /**
     * Simple line-level LCS diff generator for displaying Version History changes.
     */
    public static final class TextDiff {

        public enum Kind { EQUAL, ADD, REMOVE }

        public record DiffLine(Kind kind, String text) {}

        private TextDiff() {}

        public static List<DiffLine> diffLines(String oldText, String newText) {
            String[] a = (oldText == null || oldText.isEmpty()) ? new String[0] : oldText.split("\n", -1);
            String[] b = (newText == null || newText.isEmpty()) ? new String[0] : newText.split("\n", -1);
            int n = a.length, m = b.length;

            // Guard against huge files in O(n*m) memory
            if ((long) n * m > 250_000L) {
                List<DiffLine> fallback = new ArrayList<>();
                for (String line : a) fallback.add(new DiffLine(Kind.REMOVE, line));
                for (String line : b) fallback.add(new DiffLine(Kind.ADD, line));
                return fallback;
            }

            int[][] dp = new int[n + 1][m + 1];
            for (int i = n - 1; i >= 0; i--) {
                for (int j = m - 1; j >= 0; j--) {
                    if (a[i].equals(b[j])) {
                        dp[i][j] = dp[i + 1][j + 1] + 1;
                    } else {
                        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                    }
                }
            }

            List<DiffLine> out = new ArrayList<>();
            int i = 0, j = 0;
            while (i < n && j < m) {
                if (a[i].equals(b[j])) {
                    out.add(new DiffLine(Kind.EQUAL, a[i]));
                    i++; j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    out.add(new DiffLine(Kind.REMOVE, a[i++]));
                } else {
                    out.add(new DiffLine(Kind.ADD, b[j++]));
                }
            }
            while (i < n) out.add(new DiffLine(Kind.REMOVE, a[i++]));
            while (j < m) out.add(new DiffLine(Kind.ADD, b[j++]));
            return Collections.unmodifiableList(out);
        }
    }
}
