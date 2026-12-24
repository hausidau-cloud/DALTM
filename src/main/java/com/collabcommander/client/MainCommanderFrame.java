package com.collabcommander.client;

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
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import javax.swing.text.*;

/**
 * Main Dual-Pane Total Commander Frame integrated with:
 *   Tab 1: Dual-Pane File Manager (Local ↔ Remote Shared Workspace, F3/F4/F5/F6/F7/F8)
 *   Tab 2: Realtime Collaborative Text/Code Editor (WebSocket + OT + Pub/Sub + UDP Cursor)
 *   Tab 3: Realtime Collaborative Whiteboard
 *   Tab 4: Network & 3NF Audit Log Inspector
 */
public class MainCommanderFrame extends JFrame {
    private final WsClient ws;
    private final TcpFileClient tcp;
    private final UdpPresenceClient udp;
    private final String host;
    private final int wsPort, tcpPort, udpPort;
    private final String token;
    private final Map<String, Object> user;
    private final String username;

    private final JTabbedPane tabs = new JTabbedPane();

    // Dual-pane Local
    private Path localDir;
    private final JTextField txtLocalPath = new JTextField();
    private final DefaultTableModel localModel;
    private final JTable localTable;
    private final List<File> localEntries = new ArrayList<>();

    // Dual-pane Remote
    private long currentWorkspaceId = 1;
    private Long currentRemoteParentId = null;
    private final Deque<Long> remoteParentStack = new ArrayDeque<>();
    private final JTextField txtRemotePath = new JTextField("/Shared Lab CMP180");
    private final DefaultTableModel remoteModel;
    private final JTable remoteTable;
    private final List<Map<String, Object>> remoteEntries = new ArrayList<>();
    private final JComboBox<String> cmbWorkspace = new JComboBox<>();
    private final List<Map<String, Object>> workspaces = new ArrayList<>();

    // Active pane tracking ("LOCAL" or "REMOTE")
    private String activePane = "REMOTE";

    // Collab tabs
    private final CollabEditorPanel editorPanel;
    private final WhiteboardPanel whiteboardPanel;

    // Network & Audit tab
    private final DefaultTableModel auditModel;
    private final JTextArea netInfoArea = new JTextArea();

    // Status bar
    private final JLabel lblStatus = new JLabel("Đã kết nối.");
    private final JProgressBar progressBar = new JProgressBar(0, 100);

    @SuppressWarnings("unchecked")
    public MainCommanderFrame(WsClient ws, String host, int wsPort, int tcpPort, int udpPort,
                              Map<String, Object> authResp) {
        super("CollabCommander — Total Commander + Cộng tác thời gian thực (CMP180)");
        this.ws = ws;
        this.host = host;
        this.wsPort = wsPort;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.tcp = new TcpFileClient(host, tcpPort);
        this.token = JsonUtil.getString(authResp, "token", "");
        this.user = (Map<String, Object>) authResp.getOrDefault("user", Map.of());
        this.username = JsonUtil.getString(user, "username", "user");

        UdpPresenceClient tmpUdp = null;
        try {
            tmpUdp = new UdpPresenceClient(host, udpPort);
        } catch (Exception ignored) {}
        this.udp = tmpUdp;

        for (Object o : (List<Object>) authResp.getOrDefault("workspaces", List.of())) {
            Map<String, Object> w = (Map<String, Object>) o;
            workspaces.add(w);
            cmbWorkspace.addItem(JsonUtil.getString(w, "name", "Workspace"));
        }
        if (!workspaces.isEmpty()) {
            currentWorkspaceId = JsonUtil.getLong(workspaces.get(0), "workspaceId", 1);
        }

        // Default local directory: user Documents or home
        Path docs = Paths.get(System.getProperty("user.home"), "Documents");
        this.localDir = Files.exists(docs) ? docs : Paths.get(System.getProperty("user.home"));

        localModel = new DefaultTableModel(new String[]{"Loại", "Tên", "Kích thước", "Sửa đổi"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        localTable = styledTable(localModel);
        localTable.getColumnModel().getColumn(0).setPreferredWidth(58);
        localTable.getColumnModel().getColumn(1).setPreferredWidth(240);
        localTable.getColumnModel().getColumn(2).setPreferredWidth(80);

        remoteModel = new DefaultTableModel(new String[]{"Loại", "Tên", "Kích thước", "Rev", "Quyền", "Chủ"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        remoteTable = styledTable(remoteModel);
        remoteTable.getColumnModel().getColumn(0).setPreferredWidth(58);
        remoteTable.getColumnModel().getColumn(1).setPreferredWidth(220);
        remoteTable.getColumnModel().getColumn(2).setPreferredWidth(75);
        remoteTable.getColumnModel().getColumn(3).setPreferredWidth(45);
        remoteTable.getColumnModel().getColumn(4).setPreferredWidth(70);

        auditModel = new DefaultTableModel(new String[]{"Thời gian", "Tài khoản", "Hành động", "IP", "Chi tiết"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };

        editorPanel = new CollabEditorPanel(this, ws, udp, username);
        whiteboardPanel = new WhiteboardPanel(this, ws);

        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1280, 780);
        setLocationRelativeTo(null);

        buildUi();
        wireEvents();
        refreshLocal();
        subscribeAndRefreshRemote();
        if (udp != null) {
            try {
                udp.start(msg -> SwingUtilities.invokeLater(() -> editorPanel.handleUdpCursor(msg)));
            } catch (Exception ignored) {}
        }
        refreshNetworkInfo();
        refreshAuditLogs();
    }

    private JTable styledTable(DefaultTableModel m) {
        JTable t = new JTable(m);
        t.setRowHeight(25);
        t.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        t.setShowGrid(false);
        t.setIntercellSpacing(new Dimension(0, 1));
        t.setSelectionBackground(Theme.BG_SELECT);
        t.setSelectionForeground(Theme.TEXT_PRIMARY);
        t.getTableHeader().setReorderingAllowed(false);
        return t;
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.BG_APP);

        // Top app bar
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setBackground(Theme.BG_HEADER);
        header.setBorder(new EmptyBorder(10, 16, 10, 16));
        JLabel title = new JLabel("CollabCommander");
        title.setFont(Theme.FONT_TITLE);
        title.setForeground(Color.WHITE);
        JLabel subtitle = new JLabel("   Total Commander Dual-Pane  •  WS/OT/PubSub  •  TCP/UDP/Multicast  •  3NF");
        subtitle.setFont(Theme.FONT_SMALL);
        subtitle.setForeground(new Color(148, 163, 184));
        JPanel hLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 2));
        hLeft.setOpaque(false);
        hLeft.add(title);
        hLeft.add(subtitle);
        header.add(hLeft, BorderLayout.WEST);

        JPanel hRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        hRight.setOpaque(false);
        JLabel userLbl = new JLabel(JsonUtil.getString(user, "fullName", username)
                + " (" + username + " / " + JsonUtil.getString(user, "roleCode", "MEMBER") + ")");
        userLbl.setForeground(Color.WHITE);
        userLbl.setFont(Theme.FONT_UI_BOLD);
        JButton btnLogout = Theme.secondaryButton("Đăng xuất");
        btnLogout.addActionListener(e -> doLogout());
        hRight.add(userLbl);
        hRight.add(btnLogout);
        header.add(hRight, BorderLayout.EAST);
        root.add(header, BorderLayout.NORTH);

        // Tab 1: Total Commander Dual-Pane
        JPanel commanderTab = new JPanel(new BorderLayout(0, 0));
        commanderTab.setBackground(Theme.BG_APP);

        JSplitPane dualSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                buildLocalPane(), buildRemotePane());
        dualSplit.setResizeWeight(0.47);
        dualSplit.setBorder(new EmptyBorder(8, 8, 4, 8));
        commanderTab.add(dualSplit, BorderLayout.CENTER);
        commanderTab.add(buildFunctionKeyBar(), BorderLayout.SOUTH);

        tabs.addTab("  Total Commander (2 Khung)  ", commanderTab);
        tabs.addTab("  Collab Editor (Text/Code)  ", editorPanel);
        tabs.addTab("  Bảng trắng (Whiteboard)  ", whiteboardPanel);
        tabs.addTab("  Mạng & Audit Log (3NF)  ", buildNetworkAuditTab());

        root.add(tabs, BorderLayout.CENTER);

        // Global bottom status bar
        JPanel statusBar = new JPanel(new BorderLayout(10, 0));
        statusBar.setBackground(Theme.BG_SUBHEADER);
        statusBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                new EmptyBorder(4, 12, 4, 12)));
        lblStatus.setFont(Theme.FONT_SMALL);
        lblStatus.setForeground(Theme.TEXT_PRIMARY);
        progressBar.setPreferredSize(new Dimension(180, 14));
        progressBar.setStringPainted(true);
        progressBar.setVisible(false);
        statusBar.add(lblStatus, BorderLayout.CENTER);
        statusBar.add(progressBar, BorderLayout.EAST);
        root.add(statusBar, BorderLayout.SOUTH);

        setContentPane(root);
    }

    private JPanel buildLocalPane() {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        p.setBackground(Theme.BG_SURFACE);
        p.setBorder(Theme.cardBorder());

        JPanel top = new JPanel(new BorderLayout(6, 4));
        top.setBackground(Theme.BG_SUBHEADER);
        top.setBorder(new EmptyBorder(6, 8, 6, 8));
        JLabel lbl = new JLabel("LOCAL (Máy của bạn)");
        lbl.setFont(Theme.FONT_UI_BOLD);
        lbl.setForeground(Theme.ACCENT);

        JButton btnUp = new JButton("..");
        JButton btnRef = new JButton("Tải lại");
        btnUp.addActionListener(e -> {
            Path parent = localDir.getParent();
            if (parent != null) { localDir = parent; refreshLocal(); }
        });
        btnRef.addActionListener(e -> refreshLocal());
        txtLocalPath.addActionListener(e -> {
            Path pth = Paths.get(txtLocalPath.getText().trim());
            if (Files.isDirectory(pth)) { localDir = pth; refreshLocal(); }
        });

        JPanel nav = new JPanel(new BorderLayout(4, 0));
        nav.setOpaque(false);
        nav.add(txtLocalPath, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 3, 0));
        btns.setOpaque(false);
        btns.add(btnUp);
        btns.add(btnRef);
        nav.add(btns, BorderLayout.EAST);

        top.add(lbl, BorderLayout.NORTH);
        top.add(nav, BorderLayout.SOUTH);
        p.add(top, BorderLayout.NORTH);
        p.add(new JScrollPane(localTable), BorderLayout.CENTER);
        return p;
    }

    private JPanel buildRemotePane() {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        p.setBackground(Theme.BG_SURFACE);
        p.setBorder(Theme.cardBorder());

        JPanel top = new JPanel(new BorderLayout(6, 4));
        top.setBackground(Theme.BG_SUBHEADER);
        top.setBorder(new EmptyBorder(6, 8, 6, 8));

        JPanel hdr = new JPanel(new BorderLayout(6, 0));
        hdr.setOpaque(false);
        JLabel lbl = new JLabel("REMOTE (Server Shared Workspace — Realtime Pub/Sub)");
        lbl.setFont(Theme.FONT_UI_BOLD);
        lbl.setForeground(Theme.SUCCESS);
        cmbWorkspace.setPreferredSize(new Dimension(170, 24));
        hdr.add(lbl, BorderLayout.WEST);
        hdr.add(cmbWorkspace, BorderLayout.EAST);

        txtRemotePath.setEditable(false);
        JButton btnUp = new JButton("..");
        JButton btnRef = new JButton("Tải lại");
        btnUp.addActionListener(e -> navigateRemoteUp());
        btnRef.addActionListener(e -> refreshRemote());

        JPanel nav = new JPanel(new BorderLayout(4, 0));
        nav.setOpaque(false);
        nav.add(txtRemotePath, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 3, 0));
        btns.setOpaque(false);
        btns.add(btnUp);
        btns.add(btnRef);
        nav.add(btns, BorderLayout.EAST);

        top.add(hdr, BorderLayout.NORTH);
        top.add(nav, BorderLayout.SOUTH);
        p.add(top, BorderLayout.NORTH);
        p.add(new JScrollPane(remoteTable), BorderLayout.CENTER);
        return p;
    }

    private JPanel buildFunctionKeyBar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 6));
        bar.setBackground(Theme.BG_APP);
        bar.setBorder(new EmptyBorder(0, 6, 4, 6));

        JButton f3 = Theme.funcKeyButton("F3", "Xem/Mở");
        JButton f4 = Theme.funcKeyButton("F4", "Cộng tác/Sửa");
        JButton f5 = Theme.funcKeyButton("F5", "Copy <-> (TCP)");
        JButton f6 = Theme.funcKeyButton("F6", "Đổi tên");
        JButton f7 = Theme.funcKeyButton("F7", "Thư mục mới");
        JButton f8 = Theme.funcKeyButton("F8", "Xóa");
        JButton btnNewDoc = Theme.primaryButton("+ File cộng tác");
        JButton btnShare = Theme.secondaryButton("Phân quyền");

        f3.addActionListener(e -> openSelectedRemote());
        f4.addActionListener(e -> openSelectedRemote());
        f5.addActionListener(e -> copyBetweenPanes());
        f6.addActionListener(e -> renameSelected());
        f7.addActionListener(e -> createFolder());
        f8.addActionListener(e -> deleteSelected());
        btnNewDoc.addActionListener(e -> createCollabDoc());
        btnShare.addActionListener(e -> shareSelectedRemote());

        bar.add(f3); bar.add(f4); bar.add(f5); bar.add(f6);
        bar.add(f7); bar.add(f8); bar.add(btnNewDoc); bar.add(btnShare);
        return bar;
    }

    private JPanel buildNetworkAuditTab() {
        JPanel p = new JPanel(new BorderLayout(8, 8));
        p.setBorder(new EmptyBorder(12, 12, 12, 12));
        p.setBackground(Theme.BG_APP);

        netInfoArea.setEditable(false);
        netInfoArea.setFont(Theme.FONT_MONO);
        netInfoArea.setBackground(Theme.BG_SURFACE);
        netInfoArea.setBorder(BorderFactory.createCompoundBorder(Theme.cardBorder(), new EmptyBorder(10, 12, 10, 12)));

        JPanel top = new JPanel(new BorderLayout());
        top.add(netInfoArea, BorderLayout.CENTER);
        JButton btnRefAudit = Theme.secondaryButton("Tải lại Audit Log");
        btnRefAudit.addActionListener(e -> { refreshNetworkInfo(); refreshAuditLogs(); });
        JPanel r = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        r.setOpaque(false);
        r.add(btnRefAudit);
        top.add(r, BorderLayout.SOUTH);

        JTable auditTable = styledTable(auditModel);
        auditTable.getColumnModel().getColumn(0).setPreferredWidth(130);
        auditTable.getColumnModel().getColumn(1).setPreferredWidth(85);
        auditTable.getColumnModel().getColumn(2).setPreferredWidth(110);
        auditTable.getColumnModel().getColumn(3).setPreferredWidth(100);
        auditTable.getColumnModel().getColumn(4).setPreferredWidth(460);

        p.add(top, BorderLayout.NORTH);
        p.add(new JScrollPane(auditTable), BorderLayout.CENTER);
        return p;
    }

    private void wireEvents() {
        localTable.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) { activePane = "LOCAL"; }
        });
        remoteTable.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) { activePane = "REMOTE"; }
        });

        localTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                activePane = "LOCAL";
                if (e.getClickCount() == 2) {
                    int row = localTable.getSelectedRow();
                    if (row >= 0 && row < localEntries.size()) {
                        File f = localEntries.get(row);
                        if (f.isDirectory()) { localDir = f.toPath(); refreshLocal(); }
                    }
                }
            }
        });
        remoteTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                activePane = "REMOTE";
                if (e.getClickCount() == 2) openSelectedRemote();
            }
        });

        // Keyboard shortcuts F5/F6/F7/F8
        JComponent root = getRootPane();
        bindKey(root, KeyEvent.VK_F3, "open", this::openSelectedRemote);
        bindKey(root, KeyEvent.VK_F4, "edit", this::openSelectedRemote);
        bindKey(root, KeyEvent.VK_F5, "copy", this::copyBetweenPanes);
        bindKey(root, KeyEvent.VK_F6, "rename", this::renameSelected);
        bindKey(root, KeyEvent.VK_F7, "mkdir", this::createFolder);
        bindKey(root, KeyEvent.VK_F8, "delete", this::deleteSelected);

        // Push events from WebSocket Server
        ws.addEventListener(msg -> SwingUtilities.invokeLater(() -> {
            String type = JsonUtil.getString(msg, "type", "");
            switch (type) {
                case Protocol.MSG_DOC_CHANGED -> {
                    setStatus("Cập nhật từ " + JsonUtil.getString(msg, "actor", "") + ": "
                            + JsonUtil.getString(msg, "action", "") + " " + JsonUtil.getString(msg, "name", ""));
                    refreshRemote();
                }
                case Protocol.MSG_SYSTEM_NOTICE -> setStatus("[Thông báo] " + JsonUtil.getString(msg, "message", ""));
                case Protocol.MSG_OT_BROADCAST, Protocol.MSG_DOC_STATE -> editorPanel.handleServerEvent(msg);
                case Protocol.MSG_WB_OP, Protocol.MSG_WB_CLEAR -> whiteboardPanel.handleServerEvent(msg);
                case Protocol.MSG_PRESENCE_LIST -> {
                    editorPanel.handleServerEvent(msg);
                    whiteboardPanel.handleServerEvent(msg);
                }
            }
        }));
        ws.setOnDisconnect(() -> SwingUtilities.invokeLater(() -> {
            lblStatus.setForeground(Theme.DANGER);
            lblStatus.setText("Mất kết nối tới Server!");
        }));

        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (udp != null) udp.close();
                ws.close();
            }
        });
    }

    private void bindKey(JComponent comp, int keyCode, String name, Runnable action) {
        comp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(keyCode, 0), name);
        comp.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { action.run(); }
        });
    }

    private void refreshLocal() {
        txtLocalPath.setText(localDir.toAbsolutePath().toString());
        localEntries.clear();
        localModel.setRowCount(0);
        File[] files = localDir.toFile().listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::isFile).thenComparing(f -> f.getName().toLowerCase()));
        for (File f : files) {
            localEntries.add(f);
            localModel.addRow(new Object[]{
                    FileUtils.iconForType(f.isDirectory() ? "FOLDER" : "BINARY", f.isDirectory()),
                    f.getName(),
                    f.isDirectory() ? "<DIR>" : FileUtils.formatSize(f.length()),
                    FileUtils.formatTime(f.lastModified())
            });
        }
    }

    private void subscribeAndRefreshRemote() {
        ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "dir:" + currentWorkspaceId));
        refreshRemote();
    }

    @SuppressWarnings("unchecked")
    private void refreshRemote() {
        new SwingWorker<List<Map<String, Object>>, Void>() {
            @Override
            protected List<Map<String, Object>> doInBackground() throws Exception {
                Map<String, Object> resp = ws.request(JsonUtil.obj(
                        "type", Protocol.MSG_DOC_LIST,
                        "workspaceId", currentWorkspaceId,
                        "parentDocId", currentRemoteParentId
                ), 6000);
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : (List<Object>) resp.getOrDefault("documents", List.of())) {
                    out.add((Map<String, Object>) o);
                }
                return out;
            }

            @Override
            protected void done() {
                try {
                    remoteEntries.clear();
                    remoteEntries.addAll(get());
                    remoteModel.setRowCount(0);
                    for (Map<String, Object> d : remoteEntries) {
                        String type = JsonUtil.getString(d, "docType", "BINARY");
                        boolean isDir = "FOLDER".equals(type);
                        remoteModel.addRow(new Object[]{
                                FileUtils.iconForType(type, isDir),
                                JsonUtil.getString(d, "docName", ""),
                                isDir ? "<DIR>" : FileUtils.formatSize(JsonUtil.getLong(d, "fileSize", 0)),
                                isDir ? "" : "r" + JsonUtil.getLong(d, "currentRevision", 0),
                                JsonUtil.getString(d, "myPermission", ""),
                                JsonUtil.getString(d, "ownerUsername", "")
                        });
                    }
                    txtRemotePath.setText("/" + cmbWorkspace.getSelectedItem()
                            + (currentRemoteParentId == null ? "" : "/... (folder #" + currentRemoteParentId + ")"));
                } catch (Exception ex) {
                    setStatus("Lỗi tải Remote: " + ex.getMessage());
                }
            }
        }.execute();
    }

    private void navigateRemoteUp() {
        if (remoteParentStack.isEmpty()) {
            currentRemoteParentId = null;
        } else {
            currentRemoteParentId = remoteParentStack.pop();
        }
        refreshRemote();
    }

    private void openSelectedRemote() {
        int row = remoteTable.getSelectedRow();
        if (row < 0 || row >= remoteEntries.size()) return;
        Map<String, Object> d = remoteEntries.get(row);
        long docId = JsonUtil.getLong(d, "docId", 0);
        String type = JsonUtil.getString(d, "docType", "BINARY");
        if ("FOLDER".equals(type)) {
            if (currentRemoteParentId != null) remoteParentStack.push(currentRemoteParentId);
            currentRemoteParentId = docId;
            refreshRemote();
        } else if ("TEXT".equals(type) || "CODE".equals(type)) {
            tabs.setSelectedIndex(1);
            editorPanel.openDocument(docId);
        } else if ("WHITEBOARD".equals(type)) {
            tabs.setSelectedIndex(2);
            whiteboardPanel.openWhiteboard(docId);
        } else {
            downloadSelectedRemote(d);
        }
    }

    private void copyBetweenPanes() {
        if ("LOCAL".equals(activePane)) {
            int row = localTable.getSelectedRow();
            if (row < 0 || row >= localEntries.size()) return;
            File f = localEntries.get(row);
            if (f.isDirectory()) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn file lẻ để upload qua TCP Socket.");
                return;
            }
            uploadLocalFile(f.toPath());
        } else {
            int row = remoteTable.getSelectedRow();
            if (row < 0 || row >= remoteEntries.size()) return;
            Map<String, Object> d = remoteEntries.get(row);
            if ("FOLDER".equals(JsonUtil.getString(d, "docType", ""))) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn file lẻ để download qua TCP Socket.");
                return;
            }
            downloadSelectedRemote(d);
        }
    }

    private void uploadLocalFile(Path localFile) {
        progressBar.setVisible(true);
        progressBar.setValue(0);
        setStatus("Đang upload TCP (chunk 64KB + SHA-256): " + localFile.getFileName());
        new SwingWorker<FileTransferResponse, Long>() {
            @Override
            protected FileTransferResponse doInBackground() throws Exception {
                return tcp.upload(token, currentWorkspaceId, currentRemoteParentId, localFile, this::publish);
            }

            @Override
            protected void process(List<Long> chunks) {
                progressBar.setValue(chunks.get(chunks.size() - 1).intValue());
            }

            @Override
            protected void done() {
                progressBar.setVisible(false);
                try {
                    FileTransferResponse r = get();
                    if (r.ok()) {
                        setStatus("Upload thành công: " + localFile.getFileName()
                                + " (SHA-256: " + r.checksumSha256().substring(0, 12) + "...)");
                        refreshRemote();
                    } else {
                        JOptionPane.showMessageDialog(MainCommanderFrame.this, r.message(), "Upload lỗi", JOptionPane.WARNING_MESSAGE);
                    }
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(MainCommanderFrame.this, "Upload thất bại: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void downloadSelectedRemote(Map<String, Object> d) {
        long docId = JsonUtil.getLong(d, "docId", 0);
        String name = JsonUtil.getString(d, "docName", "download.bin");
        Path target = localDir.resolve(name);
        progressBar.setVisible(true);
        progressBar.setValue(0);
        setStatus("Đang download TCP (chunk 64KB + SHA-256): " + name);
        new SwingWorker<FileTransferResponse, Long>() {
            @Override
            protected FileTransferResponse doInBackground() throws Exception {
                return tcp.download(token, docId, target, this::publish);
            }

            @Override
            protected void process(List<Long> chunks) {
                progressBar.setValue(chunks.get(chunks.size() - 1).intValue());
            }

            @Override
            protected void done() {
                progressBar.setVisible(false);
                try {
                    FileTransferResponse r = get();
                    if (r.ok()) {
                        setStatus("Download thành công về " + target + " (SHA-256 OK)");
                        refreshLocal();
                    } else {
                        JOptionPane.showMessageDialog(MainCommanderFrame.this, r.message(), "Download lỗi", JOptionPane.WARNING_MESSAGE);
                    }
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(MainCommanderFrame.this, "Download thất bại: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void createFolder() {
        String name = JOptionPane.showInputDialog(this, "Tên thư mục mới:", "Tạo thư mục (F7)");
        if (name == null || name.isBlank()) return;
        if ("LOCAL".equals(activePane)) {
            try {
                Files.createDirectories(localDir.resolve(name.trim()));
                refreshLocal();
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(this, ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
            }
        } else {
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_DOC_CREATE,
                    "workspaceId", currentWorkspaceId, "parentDocId", currentRemoteParentId,
                    "docName", name.trim(), "docType", "FOLDER", "content", ""))
                    .whenComplete((r, e) -> SwingUtilities.invokeLater(() -> {
                        if (r != null && Protocol.MSG_ERROR.equals(JsonUtil.getString(r, "type", ""))) {
                            JOptionPane.showMessageDialog(this, JsonUtil.getString(r, "message", ""), "Lỗi", JOptionPane.ERROR_MESSAGE);
                        } else {
                            refreshRemote();
                        }
                    }));
        }
    }

    private void createCollabDoc() {
        JTextField txtName = new JTextField("GhiChu.java");
        JComboBox<String> cmbType = new JComboBox<>(new String[]{"CODE", "TEXT", "WHITEBOARD"});
        JPanel p = new JPanel(new GridLayout(2, 2, 6, 6));
        p.add(new JLabel("Tên tài liệu:")); p.add(txtName);
        p.add(new JLabel("Loại:")); p.add(cmbType);
        if (JOptionPane.showConfirmDialog(this, p, "Tạo tài liệu cộng tác mới", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }
        String name = txtName.getText().trim();
        String type = (String) cmbType.getSelectedItem();
        if (name.isEmpty()) return;
        String starter = "CODE".equals(type) ? "// Code cộng tác thời gian thực\npublic class Demo {\n}\n"
                : "TEXT".equals(type) ? "Ghi chú cộng tác nhóm...\n" : "";
        ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_DOC_CREATE,
                "workspaceId", currentWorkspaceId, "parentDocId", currentRemoteParentId,
                "docName", name, "docType", type, "content", starter))
                .whenComplete((r, e) -> SwingUtilities.invokeLater(() -> {
                    if (r != null && Protocol.MSG_ERROR.equals(JsonUtil.getString(r, "type", ""))) {
                        JOptionPane.showMessageDialog(this, JsonUtil.getString(r, "message", ""), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    } else {
                        refreshRemote();
                    }
                }));
    }

    private void renameSelected() {
        if ("LOCAL".equals(activePane)) {
            int row = localTable.getSelectedRow();
            if (row < 0 || row >= localEntries.size()) return;
            File f = localEntries.get(row);
            String nn = JOptionPane.showInputDialog(this, "Tên mới:", f.getName());
            if (nn == null || nn.isBlank()) return;
            try {
                Files.move(f.toPath(), f.toPath().resolveSibling(nn.trim()));
                refreshLocal();
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(this, ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
            }
        } else {
            int row = remoteTable.getSelectedRow();
            if (row < 0 || row >= remoteEntries.size()) return;
            Map<String, Object> d = remoteEntries.get(row);
            String nn = JOptionPane.showInputDialog(this, "Tên mới:", JsonUtil.getString(d, "docName", ""));
            if (nn == null || nn.isBlank()) return;
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_DOC_RENAME,
                    "docId", JsonUtil.getLong(d, "docId", 0), "newName", nn.trim()))
                    .whenComplete((r, e) -> SwingUtilities.invokeLater(() -> {
                        if (r != null && Protocol.MSG_ERROR.equals(JsonUtil.getString(r, "type", ""))) {
                            JOptionPane.showMessageDialog(this, JsonUtil.getString(r, "message", ""), "Từ chối", JOptionPane.WARNING_MESSAGE);
                        } else {
                            refreshRemote();
                        }
                    }));
        }
    }

    private void deleteSelected() {
        if ("REMOTE".equals(activePane)) {
            int row = remoteTable.getSelectedRow();
            if (row < 0 || row >= remoteEntries.size()) return;
            Map<String, Object> d = remoteEntries.get(row);
            String name = JsonUtil.getString(d, "docName", "");
            if (JOptionPane.showConfirmDialog(this, "Xóa '" + name + "' trên Server?",
                    "Xác nhận xóa (F8)", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_DOC_DELETE,
                    "docId", JsonUtil.getLong(d, "docId", 0)))
                    .whenComplete((r, e) -> SwingUtilities.invokeLater(() -> {
                        if (r != null && Protocol.MSG_ERROR.equals(JsonUtil.getString(r, "type", ""))) {
                            JOptionPane.showMessageDialog(this, JsonUtil.getString(r, "message", ""), "Từ chối", JOptionPane.WARNING_MESSAGE);
                        } else {
                            refreshRemote();
                        }
                    }));
        } else {
            int row = localTable.getSelectedRow();
            if (row < 0 || row >= localEntries.size()) return;
            File f = localEntries.get(row);
            if (JOptionPane.showConfirmDialog(this, "Xóa local '" + f.getName() + "'?",
                    "Xác nhận xóa (F8)", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            try {
                Files.deleteIfExists(f.toPath());
                refreshLocal();
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(this, "Không thể xóa (thư mục phải rỗng): " + ex.getMessage());
            }
        }
    }

    private void shareSelectedRemote() {
        int row = remoteTable.getSelectedRow();
        if (row < 0 || row >= remoteEntries.size()) return;
        Map<String, Object> d = remoteEntries.get(row);
        new SharePermissionDialog(this, ws, JsonUtil.getLong(d, "docId", 0),
                JsonUtil.getString(d, "docName", "")).setVisible(true);
    }

    private void refreshNetworkInfo() {
        String localIp = "127.0.0.1";
        try { localIp = InetAddress.getLocalHost().getHostAddress(); } catch (Exception ignored) {}
        netInfoArea.setText("""
                === THÔNG TIN KẾT NỐI MẠNG (CMP180) ===
                Local IP (InetAddress)  : %s
                Remote Server Host      : %s
                WebSocket (RFC 6455)    : ws://%s:%d  (Change Events, OT, Pub/Sub, Whiteboard, RBAC)
                TCP File Transfer       : %s:%d  (Object*Stream Serializable + 64KB Buffered Chunk + SHA-256)
                UDP Presence / Cursor   : %s:%d  (DatagramSocket connectionless live cursor)
                Multicast LAN Discovery : %s:%d  (Class D group, TTL=1)
                """.formatted(localIp, host, host, wsPort, host, tcpPort, host, udpPort,
                Protocol.DEFAULT_MULTICAST_GROUP, Protocol.DEFAULT_MULTICAST_PORT));
    }

    @SuppressWarnings("unchecked")
    private void refreshAuditLogs() {
        new SwingWorker<List<Map<String, Object>>, Void>() {
            @Override
            protected List<Map<String, Object>> doInBackground() throws Exception {
                Map<String, Object> resp = ws.request(JsonUtil.obj("type", Protocol.MSG_AUDIT_LIST), 6000);
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : (List<Object>) resp.getOrDefault("logs", List.of())) {
                    out.add((Map<String, Object>) o);
                }
                return out;
            }

            @Override
            protected void done() {
                try {
                    auditModel.setRowCount(0);
                    for (Map<String, Object> a : get()) {
                        auditModel.addRow(new Object[]{
                                FileUtils.shortIsoTime(JsonUtil.getString(a, "createdAt", "")),
                                JsonUtil.getString(a, "username", ""),
                                JsonUtil.getString(a, "action", ""),
                                JsonUtil.getString(a, "ip", ""),
                                JsonUtil.getString(a, "detail", "")
                        });
                    }
                } catch (Exception ignored) {}
            }
        }.execute();
    }

    private void doLogout() {
        try {
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_AUTH_LOGOUT));
        } finally {
            if (udp != null) udp.close();
            ws.close();
            dispose();
            SwingUtilities.invokeLater(() -> new LoginFrame().setVisible(true));
        }
    }

    private void setStatus(String text) {
        lblStatus.setForeground(Theme.TEXT_PRIMARY);
        lblStatus.setText(text);
    }


    // ===== Theme.java =====
    /**
     * Clean, cohesive light-slate theme inspired by modern IDEs & Total Commander.
     */
    public static final class Theme {
        public static final Color BG_APP = new Color(241, 245, 249);
        public static final Color BG_SURFACE = Color.WHITE;
        public static final Color BG_HEADER = new Color(15, 23, 42);
        public static final Color BG_SUBHEADER = new Color(248, 250, 252);
        public static final Color BG_ALT_ROW = new Color(248, 250, 252);
        public static final Color BG_SELECT = new Color(219, 234, 254);

        public static final Color BORDER = new Color(203, 213, 225);
        public static final Color TEXT_PRIMARY = new Color(15, 23, 42);
        public static final Color TEXT_SECONDARY = new Color(71, 85, 105);
        public static final Color TEXT_MUTED = new Color(100, 116, 139);

        public static final Color ACCENT = new Color(29, 78, 216);
        public static final Color ACCENT_HOVER = new Color(30, 64, 175);
        public static final Color SUCCESS = new Color(5, 150, 105);
        public static final Color WARNING = new Color(217, 119, 6);
        public static final Color DANGER = new Color(220, 38, 38);

        public static final Font FONT_UI = new Font("Segoe UI", Font.PLAIN, 13);
        public static final Font FONT_UI_BOLD = new Font("Segoe UI", Font.BOLD, 13);
        public static final Font FONT_TITLE = new Font("Segoe UI", Font.BOLD, 17);
        public static final Font FONT_SMALL = new Font("Segoe UI", Font.PLAIN, 11);
        public static final Font FONT_MONO = new Font("Consolas", Font.PLAIN, 14);

        private Theme() {}

        public static void applyGlobalLookAndFeel() {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {}
            UIManager.put("Table.font", FONT_UI);
            UIManager.put("TableHeader.font", FONT_UI_BOLD);
            UIManager.put("Label.font", FONT_UI);
            UIManager.put("Button.font", FONT_UI);
            UIManager.put("TextField.font", FONT_UI);
            UIManager.put("ComboBox.font", FONT_UI);
            UIManager.put("TabbedPane.font", FONT_UI_BOLD);
        }

        public static JButton primaryButton(String text) {
            JButton b = new JButton(text);
            b.setFont(FONT_UI_BOLD);
            b.setBackground(ACCENT);
            b.setForeground(Color.WHITE);
            b.setFocusPainted(false);
            b.setBorder(BorderFactory.createEmptyBorder(7, 14, 7, 14));
            b.setOpaque(true);
            b.setContentAreaFilled(true);
            b.setBorderPainted(false);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        public static JButton secondaryButton(String text) {
            JButton b = new JButton(text);
            b.setFont(FONT_UI);
            b.setBackground(BG_SURFACE);
            b.setForeground(TEXT_PRIMARY);
            b.setFocusPainted(false);
            b.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(BORDER, 1),
                    BorderFactory.createEmptyBorder(5, 11, 5, 11)));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        public static JButton funcKeyButton(String key, String label) {
            JButton b = new JButton(key + " " + label);
            b.setFont(FONT_UI_BOLD);
            b.setBackground(new Color(226, 232, 240));
            b.setForeground(TEXT_PRIMARY);
            b.setFocusPainted(false);
            b.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(BORDER, 1),
                    BorderFactory.createEmptyBorder(6, 10, 6, 10)));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        public static JLabel badge(String text, Color bg, Color fg) {
            JLabel l = new JLabel(" " + text + " ");
            l.setFont(new Font("Segoe UI", Font.BOLD, 11));
            l.setOpaque(true);
            l.setBackground(bg);
            l.setForeground(fg);
            l.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
            return l;
        }

        public static Border cardBorder() {
            return BorderFactory.createLineBorder(BORDER, 1);
        }
    }

    // ===== FileUtils.java =====
    public static final class FileUtils {
        private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm");

        private FileUtils() {}

        public static String formatSize(long bytes) {
            if (bytes < 0) return "";
            if (bytes < 1024) return bytes + " B";
            double kb = bytes / 1024.0;
            if (kb < 1024) return String.format("%.1f KB", kb);
            double mb = kb / 1024.0;
            if (mb < 1024) return String.format("%.1f MB", mb);
            return String.format("%.2f GB", mb / 1024.0);
        }

        public static String formatTime(long epochMs) {
            return FMT.format(new Date(epochMs));
        }

        public static String shortIsoTime(String iso) {
            if (iso == null || iso.isBlank()) return "";
            if (iso.length() >= 16) return iso.substring(0, 10) + " " + iso.substring(11, 16);
            return iso;
        }

        public static String iconForType(String docType, boolean isDir) {
            if (isDir || "FOLDER".equals(docType)) return "[DIR]";
            if ("CODE".equals(docType)) return "[CODE]";
            if ("TEXT".equals(docType)) return "[TXT]";
            if ("WHITEBOARD".equals(docType)) return "[WB]";
            return "[BIN]";
        }
    }

    // ===== CollabEditorPanel.java =====
    /**
     * Realtime Collaborative Text & Code Editor powered by WebSocket + OT + Pub/Sub + UDP Cursor Presence.
     */
    public static class CollabEditorPanel extends JPanel {
        private static final Pattern JAVA_TOKENS = Pattern.compile(
                "(//[^\\n]*)|(\"([^\"\\\\]|\\\\.)*\")|\\b(package|import|public|private|protected|class|interface|record|enum|extends|implements|static|final|void|return|new|try|catch|finally|throw|throws|if|else|for|while|switch|case|break|continue|boolean|int|long|double|float|byte|char|String|var|true|false|null)\\b|(\\b\\d+\\b)"
        );

        private final Frame owner;
        private final WsClient ws;
        private final UdpPresenceClient udp;
        private final String username;
        private final String clientId;

        private final JLabel lblDocTitle = new JLabel("Chưa mở tài liệu nào (chọn file Text/Code từ khung Total Commander)");
        private final JLabel lblRevBadge = Theme.badge("REV 0", new Color(226, 232, 240), Theme.TEXT_PRIMARY);
        private final JLabel lblPermBadge = Theme.badge("-", new Color(226, 232, 240), Theme.TEXT_PRIMARY);
        private final JLabel lblOnline = new JLabel("Đang xem: -");
        private final JLabel lblCursors = new JLabel("UDP Cursors: -");

        private final JTextPane editor = new JTextPane();
        private final JTextArea lineNumbers = new JTextArea("1");
        private final JButton btnSnapshot = Theme.primaryButton("Lưu phiên bản");
        private final JButton btnHistory = Theme.secondaryButton("Lịch sử / Diff / Rollback");
        private final JButton btnShare = Theme.secondaryButton("Phân quyền");

        private long currentDocId = -1;
        private String currentDocName = "";
        private String currentDocType = "TEXT";
        private String currentPerm = "VIEWER";
        private long serverRevision = 0;
        private String lastSyncedText = "";
        private boolean applyingRemote = false;

        private final LinkedHashMap<String, Integer> remoteCursors = new LinkedHashMap<>();
        private final javax.swing.Timer highlightTimer;

        public CollabEditorPanel(Frame owner, WsClient ws, UdpPresenceClient udp, String username) {
            this.owner = owner;
            this.ws = ws;
            this.udp = udp;
            this.username = username;
            this.clientId = username + "-" + UUID.randomUUID().toString().substring(0, 6);

            highlightTimer = new javax.swing.Timer(120, e -> applySyntaxHighlight());
            highlightTimer.setRepeats(false);

            setLayout(new BorderLayout(0, 0));
            setBackground(Theme.BG_SURFACE);
            buildUi();
            wireEditorEvents();
        }

        private void buildUi() {
            JPanel topBar = new JPanel(new BorderLayout(12, 4));
            topBar.setBackground(Theme.BG_SUBHEADER);
            topBar.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                    new EmptyBorder(8, 12, 8, 12)));

            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            left.setOpaque(false);
            lblDocTitle.setFont(Theme.FONT_UI_BOLD);
            lblDocTitle.setForeground(Theme.TEXT_PRIMARY);
            left.add(lblDocTitle);
            left.add(lblRevBadge);
            left.add(lblPermBadge);
            topBar.add(left, BorderLayout.WEST);

            JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
            right.setOpaque(false);
            btnSnapshot.setEnabled(false);
            btnHistory.setEnabled(false);
            btnShare.setEnabled(false);
            right.add(btnSnapshot);
            right.add(btnHistory);
            right.add(btnShare);
            topBar.add(right, BorderLayout.EAST);
            add(topBar, BorderLayout.NORTH);

            editor.setFont(Theme.FONT_MONO);
            editor.setBackground(Color.WHITE);
            editor.setForeground(Theme.TEXT_PRIMARY);
            editor.setBorder(new EmptyBorder(8, 10, 8, 10));
            editor.setEnabled(false);

            lineNumbers.setFont(Theme.FONT_MONO);
            lineNumbers.setBackground(new Color(241, 245, 249));
            lineNumbers.setForeground(Theme.TEXT_MUTED);
            lineNumbers.setEditable(false);
            lineNumbers.setBorder(new EmptyBorder(8, 8, 8, 8));

            JScrollPane scroll = new JScrollPane(editor);
            scroll.setRowHeaderView(lineNumbers);
            scroll.setBorder(null);
            add(scroll, BorderLayout.CENTER);

            JPanel statusBar = new JPanel(new BorderLayout(12, 0));
            statusBar.setBackground(Theme.BG_SUBHEADER);
            statusBar.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(5, 12, 5, 12)));
            lblOnline.setFont(Theme.FONT_SMALL);
            lblOnline.setForeground(Theme.SUCCESS);
            lblCursors.setFont(Theme.FONT_SMALL);
            lblCursors.setForeground(Theme.TEXT_SECONDARY);
            statusBar.add(lblOnline, BorderLayout.WEST);
            statusBar.add(lblCursors, BorderLayout.EAST);
            add(statusBar, BorderLayout.SOUTH);

            btnSnapshot.addActionListener(e -> saveSnapshot());
            btnHistory.addActionListener(e -> {
                if (currentDocId > 0) {
                    new VersionHistoryDialog(owner, ws, currentDocId, currentDocName, lastSyncedText,
                            isWritable()).setVisible(true);
                }
            });
            btnShare.addActionListener(e -> {
                if (currentDocId > 0) {
                    new SharePermissionDialog(owner, ws, currentDocId, currentDocName).setVisible(true);
                }
            });
        }

        private void wireEditorEvents() {
            editor.getDocument().addDocumentListener(new DocumentListener() {
                @Override public void insertUpdate(DocumentEvent e) { onLocalTextChanged(); }
                @Override public void removeUpdate(DocumentEvent e) { onLocalTextChanged(); }
                @Override public void changedUpdate(DocumentEvent e) {}
            });

            editor.addCaretListener(e -> {
                if (currentDocId > 0 && udp != null) {
                    udp.sendCursor(username, currentDocId, e.getDot());
                }
            });
        }

        private boolean isWritable() {
            return "OWNER".equals(currentPerm) || "EDITOR".equals(currentPerm);
        }

        public long getCurrentDocId() {
            return currentDocId;
        }

        public void openDocument(long docId) {
            if (currentDocId > 0 && currentDocId != docId) {
                try {
                    ws.sendFireAndForget(JsonUtil.obj(
                            "type", Protocol.MSG_UNSUBSCRIBE, "topic", "doc:" + currentDocId));
                } catch (Exception ignored) {}
            }
            remoteCursors.clear();
            updateCursorsLabel();

            new SwingWorker<Map<String, Object>, Void>() {
                @Override
                protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj(
                            "type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 6000);
                }

                @Override
                protected void done() {
                    try {
                        Map<String, Object> state = get();
                        loadDocState(state);
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(CollabEditorPanel.this,
                                "Không thể mở tài liệu: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }

        @SuppressWarnings("unchecked")
        public void loadDocState(Map<String, Object> state) {
            currentDocId = JsonUtil.getLong(state, "docId", currentDocId);
            currentDocName = JsonUtil.getString(state, "docName", currentDocName);
            currentDocType = JsonUtil.getString(state, "docType", currentDocType);
            if (state.containsKey("permission")) {
                currentPerm = JsonUtil.getString(state, "permission", currentPerm);
            }
            serverRevision = JsonUtil.getLong(state, "revision", serverRevision);
            String content = JsonUtil.getString(state, "content", "");

            lblDocTitle.setText(currentDocName + " (" + currentDocType + ")");
            lblRevBadge.setText(" REV " + serverRevision + " ");
            updatePermissionBadge();

            boolean writable = isWritable();
            editor.setEnabled(true);
            editor.setEditable(writable);
            btnSnapshot.setEnabled(writable);
            btnHistory.setEnabled(true);
            btnShare.setEnabled(true);

            applyingRemote = true;
            try {
                int oldCaret = Math.min(editor.getCaretPosition(), content.length());
                editor.setText(content);
                lastSyncedText = content;
                editor.setCaretPosition(oldCaret);
                updateLineNumbers();
            } finally {
                applyingRemote = false;
            }
            applySyntaxHighlight();

            List<Object> users = (List<Object>) state.getOrDefault("users", List.of());
            updatePresence(users);
        }

        private void updatePermissionBadge() {
            lblPermBadge.setText(" " + currentPerm + " ");
            switch (currentPerm) {
                case "OWNER" -> {
                    lblPermBadge.setBackground(new Color(220, 252, 231));
                    lblPermBadge.setForeground(new Color(21, 128, 61));
                }
                case "EDITOR" -> {
                    lblPermBadge.setBackground(new Color(219, 234, 254));
                    lblPermBadge.setForeground(new Color(29, 78, 216));
                }
                default -> {
                    lblPermBadge.setBackground(new Color(254, 243, 199));
                    lblPermBadge.setForeground(new Color(180, 83, 9));
                }
            }
        }

        private void onLocalTextChanged() {
            if (applyingRemote || currentDocId <= 0 || !isWritable()) return;
            String newText = editor.getText();
            if (newText.equals(lastSyncedText)) return;

            // Normalize CRLF -> LF internally so OT positions match across OSes
            String normalizedNew = newText.replace("\r\n", "\n");
            String normalizedOld = lastSyncedText.replace("\r\n", "\n");
            List<TextOp> ops = OtTransformer.computeOps(normalizedOld, normalizedNew, clientId);
            lastSyncedText = normalizedNew;
            updateLineNumbers();
            highlightTimer.restart();

            for (TextOp op : ops) {
                long baseRev = serverRevision;
                ws.requestAsync(JsonUtil.obj(
                        "type", Protocol.MSG_OT_OP,
                        "docId", currentDocId,
                        "baseRevision", baseRev,
                        "op", op.toMap()
                )).whenComplete((resp, err) -> SwingUtilities.invokeLater(() -> {
                    if (err != null) return;
                    if (Protocol.MSG_OT_ACK.equals(JsonUtil.getString(resp, "type", ""))) {
                        serverRevision = Math.max(serverRevision, JsonUtil.getLong(resp, "revision", serverRevision));
                        lblRevBadge.setText(" REV " + serverRevision + " ");
                    } else if (Protocol.MSG_ERROR.equals(JsonUtil.getString(resp, "type", ""))) {
                        lblOnline.setForeground(Theme.DANGER);
                        lblOnline.setText("Server từ chối: " + JsonUtil.getString(resp, "message", ""));
                    }
                }));
            }
        }

        @SuppressWarnings("unchecked")
        public void handleServerEvent(Map<String, Object> msg) {
            String type = JsonUtil.getString(msg, "type", "");
            long docId = JsonUtil.getLong(msg, "docId", -1);
            String topic = JsonUtil.getString(msg, "topic", "");

            if (Protocol.MSG_PRESENCE_LIST.equals(type) && topic.equals("doc:" + currentDocId)) {
                updatePresence((List<Object>) msg.getOrDefault("users", List.of()));
                return;
            }
            if (docId != currentDocId) return;

            if (Protocol.MSG_DOC_STATE.equals(type)) {
                loadDocState(msg);
                String rb = JsonUtil.getString(msg, "rolledBackBy", "");
                if (!rb.isEmpty()) {
                    lblOnline.setText("Tài liệu đã được " + rb + " khôi phục (Rollback) lên rev " + serverRevision);
                }
            } else if (Protocol.MSG_OT_BROADCAST.equals(type)) {
                List<Object> opsRaw = (List<Object>) msg.getOrDefault("ops", List.of());
                long newRev = JsonUtil.getLong(msg, "revision", serverRevision);
                String curText = lastSyncedText;
                int caret = editor.getCaretPosition();

                for (Object o : opsRaw) {
                    TextOp op = TextOp.fromMap((Map<String, Object>) o);
                    curText = op.apply(curText);
                    if (op.type() == TextOp.OpType.INSERT && op.pos() <= caret) {
                        caret += op.text().length();
                    } else if (op.type() == TextOp.OpType.DELETE && op.pos() < caret) {
                        caret = Math.max(op.pos(), caret - op.length());
                    }
                }
                serverRevision = Math.max(serverRevision, newRev);
                lblRevBadge.setText(" REV " + serverRevision + " ");

                applyingRemote = true;
                try {
                    editor.setText(curText);
                    lastSyncedText = curText;
                    editor.setCaretPosition(Math.max(0, Math.min(caret, curText.length())));
                    updateLineNumbers();
                } finally {
                    applyingRemote = false;
                }
                applySyntaxHighlight();
            }
        }

        public void handleUdpCursor(Map<String, Object> msg) {
            long docId = JsonUtil.getLong(msg, "docId", -1);
            if (docId != currentDocId) return;
            String user = JsonUtil.getString(msg, "username", "");
            int caret = JsonUtil.getInt(msg, "caret", 0);
            if (!user.isEmpty() && !user.equals(username)) {
                remoteCursors.put(user, caret);
                updateCursorsLabel();
            }
        }

        private void updatePresence(List<Object> users) {
            lblOnline.setForeground(Theme.SUCCESS);
            lblOnline.setText("Đang cộng tác (" + users.size() + "): " + String.join(", ", users.stream().map(String::valueOf).toList()));
        }

        private void updateCursorsLabel() {
            if (remoteCursors.isEmpty()) {
                lblCursors.setText("UDP Cursors: -");
                return;
            }
            StringBuilder sb = new StringBuilder("UDP Cursors: ");
            remoteCursors.forEach((u, p) -> sb.append(u).append("@").append(p).append("  "));
            lblCursors.setText(sb.toString().trim());
        }

        private void updateLineNumbers() {
            int lines = 1;
            String txt = lastSyncedText;
            for (int i = 0; i < txt.length(); i++) {
                if (txt.charAt(i) == '\n') lines++;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= lines; i++) {
                sb.append(i);
                if (i < lines) sb.append('\n');
            }
            lineNumbers.setText(sb.toString());
        }

        private void applySyntaxHighlight() {
            if (!"CODE".equals(currentDocType)) return;
            StyledDocument doc = editor.getStyledDocument();
            String text;
            try {
                text = doc.getText(0, doc.getLength());
            } catch (BadLocationException e) {
                return;
            }

            SimpleAttributeSet normal = new SimpleAttributeSet();
            StyleConstants.setForeground(normal, Theme.TEXT_PRIMARY);
            SimpleAttributeSet kw = new SimpleAttributeSet();
            StyleConstants.setForeground(kw, new Color(29, 78, 216));
            StyleConstants.setBold(kw, true);
            SimpleAttributeSet str = new SimpleAttributeSet();
            StyleConstants.setForeground(str, new Color(5, 150, 105));
            SimpleAttributeSet comment = new SimpleAttributeSet();
            StyleConstants.setForeground(comment, new Color(100, 116, 139));
            StyleConstants.setItalic(comment, true);
            SimpleAttributeSet num = new SimpleAttributeSet();
            StyleConstants.setForeground(num, new Color(180, 83, 9));

            boolean prev = applyingRemote;
            applyingRemote = true;
            try {
                doc.setCharacterAttributes(0, text.length(), normal, true);
                Matcher m = JAVA_TOKENS.matcher(text);
                while (m.find()) {
                    if (m.group(1) != null) doc.setCharacterAttributes(m.start(), m.end() - m.start(), comment, true);
                    else if (m.group(2) != null) doc.setCharacterAttributes(m.start(), m.end() - m.start(), str, true);
                    else if (m.group(4) != null) doc.setCharacterAttributes(m.start(), m.end() - m.start(), kw, true);
                    else if (m.group(5) != null) doc.setCharacterAttributes(m.start(), m.end() - m.start(), num, true);
                }
            } finally {
                applyingRemote = prev;
            }
        }

        private void saveSnapshot() {
            if (currentDocId <= 0) return;
            String note = JOptionPane.showInputDialog(this, "Nhập ghi chú cho phiên bản:", "Lưu phiên bản mới");
            if (note == null) return;
            new SwingWorker<Map<String, Object>, Void>() {
                @Override
                protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj("type", Protocol.MSG_VER_SAVE,
                            "docId", currentDocId, "message", note), 6000);
                }

                @Override
                @SuppressWarnings("unchecked")
                protected void done() {
                    try {
                        Map<String, Object> resp = get();
                        Map<String, Object> v = (Map<String, Object>) resp.get("version");
                        JOptionPane.showMessageDialog(CollabEditorPanel.this,
                                "Đã lưu phiên bản v" + JsonUtil.getInt(v, "versionNumber", 1) + " thành công!");
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(CollabEditorPanel.this,
                                "Lỗi lưu phiên bản: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }
    }

    // ===== WhiteboardPanel.java =====
    /**
     * Realtime Collaborative Whiteboard (PEN, LINE, RECT, OVAL, TEXT) synced via WebSocket + Pub/Sub
     * and persisted to the 3NF whiteboard_elements table.
     */
    public static class WhiteboardPanel extends JPanel {
        private final Frame owner;
        private final WsClient ws;
        private final JLabel lblTitle = new JLabel("Chưa mở bảng trắng (.wb) — chọn từ khung Total Commander");
        private final JLabel lblPerm = Theme.badge("-", new Color(226, 232, 240), Theme.TEXT_PRIMARY);
        private final JLabel lblOnline = new JLabel("Đang xem: -");
        private final DrawCanvas canvas = new DrawCanvas();
        private final JSpinner spnWidth = new JSpinner(new SpinnerNumberModel(3, 1, 16, 1));
        private final JButton btnClear = Theme.secondaryButton("Xóa hết");
        private final JButton btnShare = Theme.secondaryButton("Phân quyền");

        private long currentDocId = -1;
        private String currentDocName = "";
        private String currentPerm = "VIEWER";
        private String activeTool = "PEN";
        private Color activeColor = new Color(29, 78, 216);
        private final List<Map<String, Object>> elements = new ArrayList<>();

        public WhiteboardPanel(Frame owner, WsClient ws) {
            this.owner = owner;
            this.ws = ws;
            setLayout(new BorderLayout());
            setBackground(Theme.BG_SURFACE);
            buildUi();
        }

        private void buildUi() {
            JPanel top = new JPanel(new BorderLayout(8, 4));
            top.setBackground(Theme.BG_SUBHEADER);
            top.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                    new EmptyBorder(6, 10, 6, 10)));

            JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            titleRow.setOpaque(false);
            lblTitle.setFont(Theme.FONT_UI_BOLD);
            titleRow.add(lblTitle);
            titleRow.add(lblPerm);
            top.add(titleRow, BorderLayout.WEST);

            JPanel tools = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
            tools.setOpaque(false);
            ButtonGroup bg = new ButtonGroup();
            for (String tool : List.of("PEN", "LINE", "RECT", "OVAL", "TEXT")) {
                JToggleButton tb = new JToggleButton(tool, "PEN".equals(tool));
                tb.setFont(Theme.FONT_SMALL);
                tb.addActionListener(e -> activeTool = tool);
                bg.add(tb);
                tools.add(tb);
            }
            for (Color c : List.of(new Color(29, 78, 216), new Color(5, 150, 105),
                    new Color(220, 38, 38), new Color(217, 119, 6), new Color(15, 23, 42))) {
                JButton sw = new JButton(" ");
                sw.setBackground(c);
                sw.setOpaque(true);
                sw.setBorderPainted(false);
                sw.setPreferredSize(new Dimension(22, 22));
                sw.addActionListener(e -> activeColor = c);
                tools.add(sw);
            }
            tools.add(new JLabel("Nét:"));
            spnWidth.setPreferredSize(new Dimension(48, 24));
            tools.add(spnWidth);
            tools.add(btnClear);
            tools.add(btnShare);
            top.add(tools, BorderLayout.EAST);
            add(top, BorderLayout.NORTH);

            canvas.setBackground(Color.WHITE);
            add(new JScrollPane(canvas), BorderLayout.CENTER);

            JPanel status = new JPanel(new BorderLayout());
            status.setBackground(Theme.BG_SUBHEADER);
            status.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(4, 12, 4, 12)));
            lblOnline.setFont(Theme.FONT_SMALL);
            lblOnline.setForeground(Theme.SUCCESS);
            status.add(lblOnline, BorderLayout.WEST);
            add(status, BorderLayout.SOUTH);

            btnClear.addActionListener(e -> clearAll());
            btnShare.addActionListener(e -> {
                if (currentDocId > 0) new SharePermissionDialog(owner, ws, currentDocId, currentDocName).setVisible(true);
            });
        }

        private boolean isWritable() {
            return "OWNER".equals(currentPerm) || "EDITOR".equals(currentPerm);
        }

        public void openWhiteboard(long docId) {
            if (currentDocId > 0 && currentDocId != docId) {
                try {
                    ws.sendFireAndForget(JsonUtil.obj("type", Protocol.MSG_UNSUBSCRIBE, "topic", "wb:" + currentDocId));
                } catch (Exception ignored) {}
            }
            new SwingWorker<Map<String, Object>, Void>() {
                @Override
                protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "wb:" + docId), 6000);
                }

                @Override
                protected void done() {
                    try {
                        loadState(get());
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(WhiteboardPanel.this,
                                "Không thể mở bảng trắng: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }

        @SuppressWarnings("unchecked")
        public void loadState(Map<String, Object> state) {
            currentDocId = JsonUtil.getLong(state, "docId", currentDocId);
            currentDocName = JsonUtil.getString(state, "docName", currentDocName);
            currentPerm = JsonUtil.getString(state, "permission", currentPerm);
            lblTitle.setText("Bảng trắng: " + currentDocName);
            lblPerm.setText(" " + currentPerm + " ");
            btnClear.setEnabled(isWritable());
            btnShare.setEnabled(true);

            elements.clear();
            for (Object o : (List<Object>) state.getOrDefault("elements", List.of())) {
                elements.add((Map<String, Object>) o);
            }
            updatePresence((List<Object>) state.getOrDefault("users", List.of()));
            canvas.repaint();
        }

        @SuppressWarnings("unchecked")
        public void handleServerEvent(Map<String, Object> msg) {
            String type = JsonUtil.getString(msg, "type", "");
            String topic = JsonUtil.getString(msg, "topic", "");
            long docId = JsonUtil.getLong(msg, "docId", -1);

            if (Protocol.MSG_PRESENCE_LIST.equals(type) && topic.equals("wb:" + currentDocId)) {
                updatePresence((List<Object>) msg.getOrDefault("users", List.of()));
                return;
            }
            if (docId != currentDocId) return;

            if (Protocol.MSG_WB_OP.equals(type)) {
                Map<String, Object> el = (Map<String, Object>) msg.get("element");
                if (el != null) {
                    elements.add(el);
                    canvas.repaint();
                }
            } else if (Protocol.MSG_WB_CLEAR.equals(type)) {
                elements.clear();
                canvas.repaint();
            }
        }

        private void updatePresence(List<Object> users) {
            lblOnline.setText("Đang cộng tác (" + users.size() + "): "
                    + String.join(", ", users.stream().map(String::valueOf).toList()));
        }

        private void clearAll() {
            if (currentDocId <= 0 || !isWritable()) return;
            int ok = JOptionPane.showConfirmDialog(this, "Xóa toàn bộ hình vẽ trên bảng trắng?",
                    "Xác nhận", JOptionPane.YES_NO_OPTION);
            if (ok != JOptionPane.YES_OPTION) return;
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_WB_CLEAR, "docId", currentDocId));
        }

        private void sendElement(Map<String, Object> el) {
            elements.add(el);
            canvas.repaint();
            ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_WB_OP, "docId", currentDocId, "element", el))
                    .whenComplete((r, e) -> {
                        if (r != null && Protocol.MSG_ERROR.equals(JsonUtil.getString(r, "type", ""))) {
                            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                                    JsonUtil.getString(r, "message", "Từ chối"), "Quyền truy cập", JOptionPane.WARNING_MESSAGE));
                        }
                    });
        }

        private static String toHex(Color c) {
            return String.format("#%02X%02X%02X", c.getRed(), c.getGreen(), c.getBlue());
        }

        private static Color fromHex(String hex) {
            try { return Color.decode(hex); } catch (Exception e) { return Theme.ACCENT; }
        }

        private final class DrawCanvas extends JPanel {
            private int startX, startY, curX, curY;
            private boolean dragging;
            private final List<List<Integer>> penPoints = new ArrayList<>();

            DrawCanvas() {
                setPreferredSize(new Dimension(1100, 650));
                MouseAdapter adapter = new MouseAdapter() {
                    @Override
                    public void mousePressed(MouseEvent e) {
                        if (currentDocId <= 0 || !isWritable()) return;
                        startX = curX = e.getX();
                        startY = curY = e.getY();
                        if ("TEXT".equals(activeTool)) {
                            String text = JOptionPane.showInputDialog(WhiteboardPanel.this, "Nhập nội dung chữ:");
                            if (text != null && !text.isBlank()) {
                                Map<String, Object> el = JsonUtil.obj(
                                        "elementUuid", UUID.randomUUID().toString(),
                                        "shapeType", "TEXT",
                                        "geometryJson", JsonUtil.stringify(JsonUtil.obj("x1", startX, "y1", startY, "text", text)),
                                        "strokeColor", toHex(activeColor),
                                        "strokeWidth", ((Number) spnWidth.getValue()).intValue(),
                                        "deleted", false
                                );
                                sendElement(el);
                            }
                            return;
                        }
                        dragging = true;
                        penPoints.clear();
                        penPoints.add(List.of(startX, startY));
                    }

                    @Override
                    public void mouseDragged(MouseEvent e) {
                        if (!dragging) return;
                        curX = e.getX();
                        curY = e.getY();
                        if ("PEN".equals(activeTool)) penPoints.add(List.of(curX, curY));
                        repaint();
                    }

                    @Override
                    public void mouseReleased(MouseEvent e) {
                        if (!dragging) return;
                        dragging = false;
                        curX = e.getX();
                        curY = e.getY();
                        String geoJson = "PEN".equals(activeTool)
                                ? JsonUtil.stringify(JsonUtil.obj("pts", new ArrayList<>(penPoints)))
                                : JsonUtil.stringify(JsonUtil.obj("x1", startX, "y1", startY, "x2", curX, "y2", curY));
                        Map<String, Object> el = JsonUtil.obj(
                                "elementUuid", UUID.randomUUID().toString(),
                                "shapeType", activeTool,
                                "geometryJson", geoJson,
                                "strokeColor", toHex(activeColor),
                                "strokeWidth", ((Number) spnWidth.getValue()).intValue(),
                                "deleted", false
                        );
                        penPoints.clear();
                        sendElement(el);
                    }
                };
                addMouseListener(adapter);
                addMouseMotionListener(adapter);
            }

            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

                // Subtle grid background
                g2.setColor(new Color(241, 245, 249));
                for (int x = 0; x < getWidth(); x += 28) g2.drawLine(x, 0, x, getHeight());
                for (int y = 0; y < getHeight(); y += 28) g2.drawLine(0, y, getWidth(), y);

                for (Map<String, Object> el : elements) {
                    drawElement(g2, el);
                }

                if (dragging) {
                    g2.setColor(activeColor);
                    g2.setStroke(new BasicStroke(((Number) spnWidth.getValue()).intValue(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    switch (activeTool) {
                        case "PEN" -> drawPolyline(g2, penPoints);
                        case "LINE" -> g2.drawLine(startX, startY, curX, curY);
                        case "RECT" -> g2.drawRect(Math.min(startX, curX), Math.min(startY, curY),
                                Math.abs(curX - startX), Math.abs(curY - startY));
                        case "OVAL" -> g2.drawOval(Math.min(startX, curX), Math.min(startY, curY),
                                Math.abs(curX - startX), Math.abs(curY - startY));
                    }
                }
                g2.dispose();
            }

            @SuppressWarnings("unchecked")
            private void drawElement(Graphics2D g2, Map<String, Object> el) {
                String shape = JsonUtil.getString(el, "shapeType", "PEN");
                Color color = fromHex(JsonUtil.getString(el, "strokeColor", "#1D4ED8"));
                int width = JsonUtil.getInt(el, "strokeWidth", 2);
                Map<String, Object> geo = JsonUtil.parseObject(JsonUtil.getString(el, "geometryJson", "{}"));

                g2.setColor(color);
                g2.setStroke(new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                switch (shape) {
                    case "PEN" -> {
                        List<List<Integer>> pts = new ArrayList<>();
                        for (Object o : (List<Object>) geo.getOrDefault("pts", List.of())) {
                            List<Object> p = (List<Object>) o;
                            if (p.size() >= 2) {
                                pts.add(List.of(((Number) p.get(0)).intValue(), ((Number) p.get(1)).intValue()));
                            }
                        }
                        drawPolyline(g2, pts);
                    }
                    case "LINE" -> g2.drawLine(JsonUtil.getInt(geo, "x1", 0), JsonUtil.getInt(geo, "y1", 0),
                            JsonUtil.getInt(geo, "x2", 0), JsonUtil.getInt(geo, "y2", 0));
                    case "RECT" -> {
                        int x1 = JsonUtil.getInt(geo, "x1", 0), y1 = JsonUtil.getInt(geo, "y1", 0);
                        int x2 = JsonUtil.getInt(geo, "x2", 0), y2 = JsonUtil.getInt(geo, "y2", 0);
                        g2.drawRect(Math.min(x1, x2), Math.min(y1, y2), Math.abs(x2 - x1), Math.abs(y2 - y1));
                    }
                    case "OVAL" -> {
                        int x1 = JsonUtil.getInt(geo, "x1", 0), y1 = JsonUtil.getInt(geo, "y1", 0);
                        int x2 = JsonUtil.getInt(geo, "x2", 0), y2 = JsonUtil.getInt(geo, "y2", 0);
                        g2.drawOval(Math.min(x1, x2), Math.min(y1, y2), Math.abs(x2 - x1), Math.abs(y2 - y1));
                    }
                    case "TEXT" -> {
                        g2.setFont(new Font("Segoe UI", Font.BOLD, 14));
                        g2.drawString(JsonUtil.getString(geo, "text", ""),
                                JsonUtil.getInt(geo, "x1", 0), JsonUtil.getInt(geo, "y1", 0));
                    }
                }
            }

            private void drawPolyline(Graphics2D g2, List<List<Integer>> pts) {
                for (int i = 1; i < pts.size(); i++) {
                    g2.drawLine(pts.get(i - 1).get(0), pts.get(i - 1).get(1),
                            pts.get(i).get(0), pts.get(i).get(1));
                }
            }
        }
    }

    // ===== VersionHistoryDialog.java =====
    public static class VersionHistoryDialog extends JDialog {
        private final WsClient ws;
        private final long docId;
        private final String currentContent;
        private final boolean canWrite;
        private final DefaultTableModel model;
        private final JTable table;
        private final JTextPane diffPane = new JTextPane();
        private final List<Map<String, Object>> versions = new ArrayList<>();
        private final JButton btnRollback = Theme.primaryButton("Khôi phục phiên bản này (Rollback)");

        public VersionHistoryDialog(Frame owner, WsClient ws, long docId, String docName,
                                    String currentContent, boolean canWrite) {
            super(owner, "Lịch sử phiên bản & Diff — " + docName, true);
            this.ws = ws;
            this.docId = docId;
            this.currentContent = currentContent == null ? "" : currentContent;
            this.canWrite = canWrite;

            setSize(900, 560);
            setLocationRelativeTo(owner);

            model = new DefaultTableModel(new String[]{"Ver", "Rev", "Tác giả", "Ghi chú", "Thời gian", "Kích thước"}, 0) {
                @Override public boolean isCellEditable(int r, int c) { return false; }
            };
            table = new JTable(model);
            table.setRowHeight(24);
            table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            table.getColumnModel().getColumn(0).setPreferredWidth(55);
            table.getColumnModel().getColumn(1).setPreferredWidth(55);
            table.getColumnModel().getColumn(2).setPreferredWidth(90);
            table.getColumnModel().getColumn(3).setPreferredWidth(240);

            diffPane.setEditable(false);
            diffPane.setFont(Theme.FONT_MONO);
            diffPane.setBackground(new Color(248, 250, 252));

            JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    new JScrollPane(table), new JScrollPane(diffPane));
            split.setDividerLocation(420);

            JPanel bottom = new JPanel(new BorderLayout());
            bottom.setBorder(new EmptyBorder(8, 12, 8, 12));
            JLabel legend = new JLabel("  Đỏ (-): có ở bản cũ   |   Xanh (+): thay đổi ở bản hiện tại");
            legend.setFont(Theme.FONT_SMALL);
            legend.setForeground(Theme.TEXT_SECONDARY);
            bottom.add(legend, BorderLayout.WEST);

            JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            btnRollback.setEnabled(false);
            JButton btnClose = Theme.secondaryButton("Đóng");
            btns.add(btnClose);
            btns.add(btnRollback);
            bottom.add(btns, BorderLayout.EAST);

            getContentPane().setLayout(new BorderLayout());
            getContentPane().add(split, BorderLayout.CENTER);
            getContentPane().add(bottom, BorderLayout.SOUTH);

            table.getSelectionModel().addListSelectionListener(e -> {
                if (!e.getValueIsAdjusting()) loadSelectedVersionDiff();
            });
            btnRollback.addActionListener(e -> rollbackSelected());
            btnClose.addActionListener(e -> dispose());

            loadVersions();
        }

        @SuppressWarnings("unchecked")
        private void loadVersions() {
            new SwingWorker<List<Map<String, Object>>, Void>() {
                @Override
                protected List<Map<String, Object>> doInBackground() throws Exception {
                    Map<String, Object> resp = ws.request(JsonUtil.obj(
                            "type", Protocol.MSG_VER_LIST, "docId", docId), 6000);
                    List<Object> raw = (List<Object>) resp.getOrDefault("versions", List.of());
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Object o : raw) out.add((Map<String, Object>) o);
                    return out;
                }

                @Override
                protected void done() {
                    try {
                        versions.clear();
                        versions.addAll(get());
                        model.setRowCount(0);
                        for (Map<String, Object> v : versions) {
                            model.addRow(new Object[]{
                                    "v" + JsonUtil.getInt(v, "versionNumber", 1),
                                    "r" + JsonUtil.getLong(v, "revisionNumber", 0),
                                    JsonUtil.getString(v, "authorName", "?"),
                                    JsonUtil.getString(v, "commitMessage", ""),
                                    FileUtils.shortIsoTime(JsonUtil.getString(v, "createdAt", "")),
                                    FileUtils.formatSize(JsonUtil.getLong(v, "length", 0))
                            });
                        }
                        if (!versions.isEmpty()) table.setRowSelectionInterval(0, 0);
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(VersionHistoryDialog.this,
                                "Không thể tải lịch sử: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }

        private void loadSelectedVersionDiff() {
            int row = table.getSelectedRow();
            if (row < 0 || row >= versions.size()) {
                btnRollback.setEnabled(false);
                return;
            }
            btnRollback.setEnabled(canWrite);
            long verId = JsonUtil.getLong(versions.get(row), "versionId", 0);
            new SwingWorker<String, Void>() {
                @Override
                protected String doInBackground() throws Exception {
                    Map<String, Object> resp = ws.request(JsonUtil.obj(
                            "type", Protocol.MSG_VER_GET, "versionId", verId), 6000);
                    return JsonUtil.getString(resp, "content", "");
                }

                @Override
                protected void done() {
                    try {
                        String oldText = get();
                        renderDiff(oldText, currentContent);
                    } catch (Exception ex) {
                        diffPane.setText("Lỗi tải nội dung: " + ex.getMessage());
                    }
                }
            }.execute();
        }

        private void renderDiff(String oldText, String newText) {
            StyledDocument doc = diffPane.getStyledDocument();
            try {
                doc.remove(0, doc.getLength());
                Style eq = doc.addStyle("eq", null);
                StyleConstants.setForeground(eq, Theme.TEXT_PRIMARY);
                Style add = doc.addStyle("add", null);
                StyleConstants.setForeground(add, new Color(4, 120, 87));
                StyleConstants.setBackground(add, new Color(209, 250, 229));
                Style rem = doc.addStyle("rem", null);
                StyleConstants.setForeground(rem, new Color(185, 28, 28));
                StyleConstants.setBackground(rem, new Color(254, 226, 226));

                List<TextDiff.DiffLine> lines = TextDiff.diffLines(oldText, newText);
                for (TextDiff.DiffLine dl : lines) {
                    switch (dl.kind()) {
                        case EQUAL -> doc.insertString(doc.getLength(), "  " + dl.text() + "\n", eq);
                        case ADD -> doc.insertString(doc.getLength(), "+ " + dl.text() + "\n", add);
                        case REMOVE -> doc.insertString(doc.getLength(), "- " + dl.text() + "\n", rem);
                    }
                }
                diffPane.setCaretPosition(0);
            } catch (BadLocationException ignored) {}
        }

        private void rollbackSelected() {
            int row = table.getSelectedRow();
            if (row < 0 || row >= versions.size()) return;
            Map<String, Object> v = versions.get(row);
            int verNum = JsonUtil.getInt(v, "versionNumber", 1);
            long verId = JsonUtil.getLong(v, "versionId", 0);

            int confirm = JOptionPane.showConfirmDialog(this,
                    "Khôi phục tài liệu về phiên bản v" + verNum + "?\n(Hệ thống sẽ tự tạo snapshot mới nên không mất lịch sử cũ.)",
                    "Xác nhận Rollback", JOptionPane.YES_NO_OPTION);
            if (confirm != JOptionPane.YES_OPTION) return;

            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() throws Exception {
                    ws.request(JsonUtil.obj("type", Protocol.MSG_VER_ROLLBACK,
                            "docId", docId, "versionId", verId), 6000);
                    return null;
                }

                @Override
                protected void done() {
                    try {
                        get();
                        JOptionPane.showMessageDialog(VersionHistoryDialog.this,
                                "Đã khôi phục về v" + verNum + " và đồng bộ cho toàn bộ thành viên đang mở!");
                        dispose();
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(VersionHistoryDialog.this,
                                "Rollback thất bại: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }
    }

    // ===== SharePermissionDialog.java =====
    public static class SharePermissionDialog extends JDialog {
        private final WsClient ws;
        private final long docId;
        private final DefaultTableModel model;
        private final JComboBox<String> cmbUser = new JComboBox<>();
        private final JComboBox<String> cmbPerm = new JComboBox<>(new String[]{"VIEWER", "EDITOR", "OWNER"});
        private final JButton btnSave = Theme.primaryButton("Cập nhật quyền");
        private final List<Map<String, Object>> allUsers = new ArrayList<>();
        private boolean canShare = false;

        public SharePermissionDialog(Frame owner, WsClient ws, long docId, String docName) {
            super(owner, "Phân quyền RBAC — " + docName, true);
            this.ws = ws;
            this.docId = docId;

            setSize(680, 440);
            setMinimumSize(new Dimension(620, 380));
            setLocationRelativeTo(owner);

            model = new DefaultTableModel(new String[]{"Tài khoản", "Họ tên", "Quyền hiện tại"}, 0) {
                @Override public boolean isCellEditable(int r, int c) { return false; }
            };
            JTable table = new JTable(model);
            table.setRowHeight(24);

            JPanel fields = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
            cmbUser.setPreferredSize(new Dimension(190, 28));
            cmbPerm.setPreferredSize(new Dimension(110, 28));
            fields.add(new JLabel("Thành viên:"));
            fields.add(cmbUser);
            fields.add(new JLabel("Quyền:"));
            fields.add(cmbPerm);

            JPanel btnWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
            btnWrap.add(btnSave);

            JPanel controls = new JPanel(new BorderLayout(8, 0));
            controls.setBorder(BorderFactory.createTitledBorder("Cấp / Thay đổi quyền (cần quyền OWNER)"));
            controls.add(fields, BorderLayout.CENTER);
            controls.add(btnWrap, BorderLayout.EAST);

            JPanel root = new JPanel(new BorderLayout(8, 8));
            root.setBorder(new EmptyBorder(12, 12, 12, 12));
            root.add(new JScrollPane(table), BorderLayout.CENTER);
            root.add(controls, BorderLayout.SOUTH);
            setContentPane(root);

            btnSave.addActionListener(e -> savePermission());
            loadPermissions();
        }

        @SuppressWarnings("unchecked")
        private void loadPermissions() {
            new SwingWorker<Map<String, Object>, Void>() {
                @Override
                protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj("type", Protocol.MSG_PERM_LIST, "docId", docId), 6000);
                }

                @Override
                protected void done() {
                    try {
                        Map<String, Object> resp = get();
                        canShare = JsonUtil.getBoolean(resp, "canShare", false);
                        btnSave.setEnabled(canShare);
                        cmbUser.setEnabled(canShare);
                        cmbPerm.setEnabled(canShare);

                        model.setRowCount(0);
                        for (Object o : (List<Object>) resp.getOrDefault("permissions", List.of())) {
                            Map<String, Object> p = (Map<String, Object>) o;
                            model.addRow(new Object[]{
                                    JsonUtil.getString(p, "username", ""),
                                    JsonUtil.getString(p, "fullName", ""),
                                    JsonUtil.getString(p, "permCode", "")
                            });
                        }
                        allUsers.clear();
                        cmbUser.removeAllItems();
                        for (Object o : (List<Object>) resp.getOrDefault("users", List.of())) {
                            Map<String, Object> u = (Map<String, Object>) o;
                            allUsers.add(u);
                            cmbUser.addItem(JsonUtil.getString(u, "username", "") + " — " + JsonUtil.getString(u, "fullName", ""));
                        }
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(SharePermissionDialog.this,
                                "Lỗi tải phân quyền: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }

        private void savePermission() {
            int idx = cmbUser.getSelectedIndex();
            if (idx < 0 || idx >= allUsers.size()) return;
            long targetUserId = JsonUtil.getLong(allUsers.get(idx), "userId", 0);
            String permCode = (String) cmbPerm.getSelectedItem();

            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() throws Exception {
                    ws.request(JsonUtil.obj("type", Protocol.MSG_PERM_SET,
                            "docId", docId, "userId", targetUserId, "permCode", permCode), 6000);
                    return null;
                }

                @Override
                protected void done() {
                    try {
                        get();
                        loadPermissions();
                        JOptionPane.showMessageDialog(SharePermissionDialog.this, "Đã cập nhật quyền thành công!");
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(SharePermissionDialog.this,
                                "Từ chối: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }
    }
}

