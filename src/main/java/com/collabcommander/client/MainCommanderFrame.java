package com.collabcommander.client;

import com.collabcommander.client.NetworkClients.*;
import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.OtEngine.OtTransformer;
import com.collabcommander.common.OtEngine.TextDiff;
import com.collabcommander.common.OtEngine.TextOp;

import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.JTableHeader;
import javax.swing.text.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redesigned CollabCommander App Shell (Midnight Slate + Electric Blue + Emerald).
 *   View 0: Total Commander Dual-Pane (Local <-> Remote Shared Workspace, F3-F8, instant filter)
 *   View 1: Realtime Collaborative Text/Code Editor (VS Code Dark, OT, Pub/Sub, UDP Cursor)
 *   View 2: Realtime Collaborative Whiteboard (Dot-grid studio)
 *   View 3: Network KPIs & 3NF Audit Log Inspector
 */
public class MainCommanderFrame extends JFrame {
    private static final String CARD_FILES = "FILES";
    private static final String CARD_EDITOR = "EDITOR";
    private static final String CARD_WB = "WB";
    private static final String CARD_NET = "NET";

    private final WsClient ws;
    private final TcpFileClient tcp;
    private final UdpPresenceClient udp;
    private final String host;
    private final int wsPort, tcpPort, udpPort;
    private final String token;
    private final Map<String, Object> user;
    private final String username;
    private final boolean isAdmin;

    private final CardLayout cardLayout = new CardLayout();
    private final JPanel contentCards = new JPanel(cardLayout);
    private final List<JButton> navButtons = new ArrayList<>();
    private String activeCard = CARD_FILES;

    // Dual-pane Local
    private Path localDir;
    private final JTextField txtLocalPath = Theme.modernTextField("");
    private final JTextField txtLocalFilter = Theme.modernTextField("");
    private final DefaultTableModel localModel;
    private final JTable localTable;
    private final List<File> allLocalEntries = new ArrayList<>();
    private final List<File> localEntries = new ArrayList<>();
    private Theme.RoundedPanel localCard;

    // Dual-pane Remote
    private long currentWorkspaceId = 1;
    private Long currentRemoteParentId = null;
    private final Deque<Long> remoteParentStack = new ArrayDeque<>();
    private final JTextField txtRemotePath = Theme.modernTextField("/Shared Lab CMP180");
    private final JTextField txtRemoteFilter = Theme.modernTextField("");
    private final DefaultTableModel remoteModel;
    private final JTable remoteTable;
    private final List<Map<String, Object>> allRemoteEntries = new ArrayList<>();
    private final List<Map<String, Object>> remoteEntries = new ArrayList<>();
    private final JComboBox<String> cmbWorkspace = new JComboBox<>();
    private final List<Map<String, Object>> workspaces = new ArrayList<>();
    private Theme.RoundedPanel remoteCard;

    // Active pane tracking ("LOCAL" or "REMOTE")
    private String activePane = "REMOTE";

    // Collab views
    private final CollabEditorPanel editorPanel;
    private final WhiteboardPanel whiteboardPanel;

    // Network & Audit view
    private final DefaultTableModel auditModel;
    private final JLabel lblLocalIpVal = new JLabel("-");
    private final JLabel lblServerHostVal = new JLabel("-");

    // Global Status Bar
    private final JLabel lblStatusDot = new JLabel("●");
    private final JLabel lblStatus = new JLabel("Đã kết nối sẵn sàng.");
    private final JProgressBar progressBar = new JProgressBar(0, 100);
    private final JLabel lblConnBadge = new JLabel();

    @SuppressWarnings("unchecked")
    public MainCommanderFrame(WsClient ws, String host, int wsPort, int tcpPort, int udpPort,
                              Map<String, Object> authResp) {
        super("CollabCommander — Total Commander & Cộng tác thời gian thực");
        this.ws = ws;
        this.host = host;
        this.wsPort = wsPort;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.tcp = new TcpFileClient(host, tcpPort);
        this.token = JsonUtil.getString(authResp, "token", "");
        this.user = (Map<String, Object>) authResp.getOrDefault("user", Map.of());
        this.username = JsonUtil.getString(user, "username", "user");
        this.isAdmin = "ADMIN".equalsIgnoreCase(JsonUtil.getString(user, "roleCode", ""));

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

        Path docs = Paths.get(System.getProperty("user.home"), "Documents");
        this.localDir = Files.exists(docs) ? docs : Paths.get(System.getProperty("user.home"));

        localModel = new DefaultTableModel(new String[]{"Tên", "Kích thước", "Sửa đổi"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        localTable = styledTable(localModel);
        localTable.getColumnModel().getColumn(0).setPreferredWidth(270);
        localTable.getColumnModel().getColumn(1).setPreferredWidth(85);
        localTable.getColumnModel().getColumn(2).setPreferredWidth(120);
        localTable.getColumnModel().getColumn(0).setCellRenderer(new FileNameRenderer(true));
        localTable.getColumnModel().getColumn(1).setCellRenderer(new RightMutedRenderer());
        localTable.getColumnModel().getColumn(2).setCellRenderer(new MutedRenderer());

        remoteModel = new DefaultTableModel(new String[]{"Tên", "Kích thước", "Rev", "Quyền", "Chủ"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        remoteTable = styledTable(remoteModel);
        remoteTable.getColumnModel().getColumn(0).setPreferredWidth(220);
        remoteTable.getColumnModel().getColumn(1).setPreferredWidth(80);
        remoteTable.getColumnModel().getColumn(2).setPreferredWidth(52);
        remoteTable.getColumnModel().getColumn(3).setPreferredWidth(82);
        remoteTable.getColumnModel().getColumn(4).setPreferredWidth(72);
        remoteTable.getColumnModel().getColumn(0).setCellRenderer(new FileNameRenderer(false));
        remoteTable.getColumnModel().getColumn(1).setCellRenderer(new RightMutedRenderer());
        remoteTable.getColumnModel().getColumn(2).setCellRenderer(new MonoAccentRenderer());
        remoteTable.getColumnModel().getColumn(3).setCellRenderer(new PermPillRenderer());
        remoteTable.getColumnModel().getColumn(4).setCellRenderer(new MutedRenderer());

        auditModel = new DefaultTableModel(new String[]{"Thời gian", "Tài khoản", "Hành động", "IP", "Chi tiết"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };

        editorPanel = new CollabEditorPanel(this, ws, udp, username, isAdmin);
        whiteboardPanel = new WhiteboardPanel(this, ws, isAdmin);

        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1340, 820);
        setMinimumSize(new Dimension(1120, 680));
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
        updateActivePaneBorder();
    }

    private JTable styledTable(DefaultTableModel m) {
        JTable t = new JTable(m);
        t.setRowHeight(32);
        t.setBackground(Theme.BG_SURFACE);
        t.setForeground(Theme.TEXT_PRIMARY);
        t.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        t.setShowGrid(false);
        t.setIntercellSpacing(new Dimension(0, 0));
        t.setSelectionBackground(Theme.BG_SELECT);
        t.setSelectionForeground(Theme.TEXT_PRIMARY);
        t.setFillsViewportHeight(true);
        t.setBorder(null);

        JTableHeader hdr = t.getTableHeader();
        hdr.setReorderingAllowed(false);
        hdr.setBackground(Theme.BG_SIDEBAR);
        hdr.setForeground(Theme.TEXT_SECONDARY);
        hdr.setFont(new Font("Segoe UI", Font.BOLD, 11));
        hdr.setPreferredSize(new Dimension(0, 32));
        hdr.setDefaultRenderer(new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                           boolean hasFocus, int row, int column) {
                JLabel l = new JLabel(value == null ? "" : value.toString().toUpperCase());
                l.setFont(new Font("Segoe UI", Font.BOLD, 10));
                l.setForeground(Theme.TEXT_SECONDARY);
                l.setBackground(new Color(17, 25, 40));
                l.setOpaque(true);
                l.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                        new EmptyBorder(0, 10, 0, 8)));
                if (column == 1 && (table == localTable || table == remoteTable)) {
                    l.setHorizontalAlignment(SwingConstants.RIGHT);
                } else {
                    l.setHorizontalAlignment(SwingConstants.LEFT);
                }
                return l;
            }
        });
        return t;
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.BG_APP);

        root.add(buildTopHeader(), BorderLayout.NORTH);

        JPanel body = new JPanel(new BorderLayout());
        body.setBackground(Theme.BG_APP);
        body.add(buildSidebar(), BorderLayout.WEST);

        // Card container
        contentCards.setBackground(Theme.BG_APP);
        contentCards.setBorder(new EmptyBorder(12, 12, 10, 12));
        contentCards.add(buildCommanderView(), CARD_FILES);
        contentCards.add(wrapInCard(editorPanel), CARD_EDITOR);
        contentCards.add(wrapInCard(whiteboardPanel), CARD_WB);
        contentCards.add(buildNetworkAuditView(), CARD_NET);
        body.add(contentCards, BorderLayout.CENTER);
        root.add(body, BorderLayout.CENTER);

        root.add(buildStatusBar(), BorderLayout.SOUTH);
        setContentPane(root);
        selectCard(CARD_FILES);
    }

    private JPanel wrapInCard(JComponent inner) {
        Theme.RoundedPanel card = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        card.setLayout(new BorderLayout());
        card.setBorder(new EmptyBorder(1, 1, 1, 1));
        card.add(inner, BorderLayout.CENTER);
        return card;
    }

    private JPanel buildTopHeader() {
        JPanel header = new JPanel(new BorderLayout(16, 0));
        header.setBackground(Theme.BG_SIDEBAR);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                new EmptyBorder(10, 16, 10, 16)));

        // Left: Logo + Brand + Connected pill
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        left.setOpaque(false);
        left.add(new JLabel(Theme.appLogoIcon(30)));
        JLabel title = new JLabel("CollabCommander");
        title.setFont(new Font("Segoe UI", Font.BOLD, 16));
        title.setForeground(Theme.TEXT_PRIMARY);
        left.add(title);

        lblConnBadge.setText("  ●  " + host + ":" + wsPort + "  ");
        lblConnBadge.setFont(new Font("Segoe UI", Font.BOLD, 11));
        lblConnBadge.setForeground(Theme.SUCCESS);
        lblConnBadge.setOpaque(true);
        lblConnBadge.setBackground(new Color(6, 78, 59, 130));
        lblConnBadge.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(16, 185, 129, 90), 1),
                new EmptyBorder(3, 8, 3, 8)));
        left.add(lblConnBadge);
        header.add(left, BorderLayout.WEST);

        // Right: User Avatar + Name + Role pill + Logout
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        right.setOpaque(false);

        String roleCode = JsonUtil.getString(user, "roleCode", "MEMBER");
        String fullName = JsonUtil.getString(user, "fullName", username);
        String initial = username.isEmpty() ? "U" : username.substring(0, 1).toUpperCase();
        Color avatarColor = "ADMIN".equalsIgnoreCase(roleCode) ? Theme.SUCCESS : Theme.ACCENT;
        right.add(new Theme.AvatarLabel(initial, avatarColor, 30));

        JPanel userCol = new JPanel();
        userCol.setOpaque(false);
        userCol.setLayout(new BoxLayout(userCol, BoxLayout.Y_AXIS));
        JLabel lblName = new JLabel(fullName);
        lblName.setFont(new Font("Segoe UI", Font.BOLD, 12));
        lblName.setForeground(Theme.TEXT_PRIMARY);
        JLabel lblSub = new JLabel(username + " • " + roleCode);
        lblSub.setFont(new Font("Segoe UI", Font.PLAIN, 10));
        lblSub.setForeground(Theme.TEXT_SECONDARY);
        userCol.add(lblName);
        userCol.add(lblSub);
        right.add(userCol);

        JButton btnLogout = Theme.secondaryButton("Đăng xuất");
        btnLogout.setFont(new Font("Segoe UI", Font.BOLD, 12));
        btnLogout.setBorder(new EmptyBorder(6, 12, 6, 12));
        btnLogout.addActionListener(e -> doLogout());
        right.add(btnLogout);

        header.add(right, BorderLayout.EAST);
        return header;
    }

    private JPanel buildSidebar() {
        JPanel side = new JPanel(new BorderLayout(0, 12));
        side.setBackground(Theme.BG_SIDEBAR);
        side.setPreferredSize(new Dimension(208, 0));
        side.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 0, 1, Theme.BORDER),
                new EmptyBorder(14, 10, 12, 10)));

        JPanel nav = new JPanel();
        nav.setOpaque(false);
        nav.setLayout(new BoxLayout(nav, BoxLayout.Y_AXIS));

        JLabel sectionLbl = new JLabel("  KHÔNG GIAN LÀM VIỆC");
        sectionLbl.setFont(new Font("Segoe UI", Font.BOLD, 10));
        sectionLbl.setForeground(Theme.TEXT_MUTED);
        sectionLbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        nav.add(sectionLbl);
        nav.add(Box.createVerticalStrut(8));

        nav.add(createNavButton(CARD_FILES, "Quản lý File", "files"));
        nav.add(Box.createVerticalStrut(4));
        nav.add(createNavButton(CARD_EDITOR, "Collab Editor", "editor"));
        nav.add(Box.createVerticalStrut(4));
        nav.add(createNavButton(CARD_WB, "Bảng trắng", "wb"));
        nav.add(Box.createVerticalStrut(4));
        nav.add(createNavButton(CARD_NET, "Mạng & Audit", "net"));

        side.add(nav, BorderLayout.NORTH);

        // Mini Network Services Card at bottom
        Theme.RoundedPanel netMini = new Theme.RoundedPanel(10, Theme.BG_SURFACE, Theme.BORDER);
        netMini.setLayout(new BoxLayout(netMini, BoxLayout.Y_AXIS));
        netMini.setBorder(new EmptyBorder(10, 12, 10, 12));
        JLabel netHdr = new JLabel("DỊCH VỤ MẠNG");
        netHdr.setFont(new Font("Segoe UI", Font.BOLD, 9));
        netHdr.setForeground(Theme.TEXT_MUTED);
        netHdr.setAlignmentX(Component.LEFT_ALIGNMENT);
        netMini.add(netHdr);
        netMini.add(Box.createVerticalStrut(6));
        netMini.add(portStatusRow(Theme.SUCCESS, "WebSocket", ":" + wsPort));
        netMini.add(Box.createVerticalStrut(4));
        netMini.add(portStatusRow(new Color(249, 115, 22), "TCP File", ":" + tcpPort));
        netMini.add(Box.createVerticalStrut(4));
        netMini.add(portStatusRow(Theme.PURPLE, "UDP Cursor", ":" + udpPort));
        netMini.add(Box.createVerticalStrut(4));
        netMini.add(portStatusRow(new Color(236, 72, 153), "Multicast", ":9888"));
        side.add(netMini, BorderLayout.SOUTH);

        return side;
    }

    private JButton createNavButton(String cardKey, String label, String iconKind) {
        JButton b = new JButton(label, Theme.navIcon(iconKind, Theme.TEXT_SECONDARY)) {
            @Override
            protected void paintComponent(Graphics g) {
                boolean active = cardKey.equals(activeCard);
                boolean hover = getModel().isRollover();
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (active) {
                    g2.setColor(new Color(30, 58, 138, 165));
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                    g2.setColor(Theme.ACCENT);
                    g2.fillRoundRect(0, 8, 4, getHeight() - 16, 4, 4);
                } else if (hover) {
                    g2.setColor(Theme.BG_ELEVATED);
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        b.putClientProperty("cardKey", cardKey);
        b.putClientProperty("iconKind", iconKind);
        b.setHorizontalAlignment(SwingConstants.LEFT);
        b.setIconTextGap(10);
        b.setFont(new Font("Segoe UI", Font.BOLD, 13));
        b.setForeground(Theme.TEXT_SECONDARY);
        b.setOpaque(false);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setBorder(new EmptyBorder(10, 12, 10, 12));
        b.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        b.setAlignmentX(Component.LEFT_ALIGNMENT);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.addActionListener(e -> selectCard(cardKey));
        navButtons.add(b);
        return b;
    }

    private void selectCard(String cardKey) {
        activeCard = cardKey;
        cardLayout.show(contentCards, cardKey);
        for (JButton b : navButtons) {
            boolean active = cardKey.equals(b.getClientProperty("cardKey"));
            String kind = (String) b.getClientProperty("iconKind");
            b.setForeground(active ? Color.WHITE : Theme.TEXT_SECONDARY);
            b.setIcon(Theme.navIcon(kind, active ? new Color(96, 165, 250) : Theme.TEXT_SECONDARY));
            b.repaint();
        }
        if (CARD_NET.equals(cardKey)) {
            refreshNetworkInfo();
            refreshAuditLogs();
        }
    }

    private JPanel portStatusRow(Color dot, String name, String port) {
        JPanel r = new JPanel(new BorderLayout(6, 0));
        r.setOpaque(false);
        r.setAlignmentX(Component.LEFT_ALIGNMENT);
        r.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        JLabel left = new JLabel("● " + name);
        left.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        left.setForeground(Theme.TEXT_SECONDARY);
        // color only bullet via HTML? avoid HTML lag; simple two labels
        JPanel lp = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        lp.setOpaque(false);
        JLabel d = new JLabel("●");
        d.setFont(new Font("Segoe UI", Font.PLAIN, 8));
        d.setForeground(dot);
        JLabel n = new JLabel(name);
        n.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        n.setForeground(Theme.TEXT_PRIMARY);
        lp.add(d); lp.add(n);
        JLabel pv = new JLabel(port);
        pv.setFont(new Font("Consolas", Font.PLAIN, 11));
        pv.setForeground(Theme.TEXT_MUTED);
        r.add(lp, BorderLayout.WEST);
        r.add(pv, BorderLayout.EAST);
        return r;
    }

    private JPanel buildCommanderView() {
        JPanel view = new JPanel(new BorderLayout(0, 10));
        view.setOpaque(false);

        JSplitPane dualSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                buildLocalPane(), buildRemotePane());
        dualSplit.setResizeWeight(0.46);
        dualSplit.setDividerSize(10);
        dualSplit.setBorder(null);
        dualSplit.setOpaque(false);
        dualSplit.setBackground(Theme.BG_APP);
        dualSplit.setUI(new javax.swing.plaf.basic.BasicSplitPaneUI() {
            @Override
            public javax.swing.plaf.basic.BasicSplitPaneDivider createDefaultDivider() {
                return new javax.swing.plaf.basic.BasicSplitPaneDivider(this) {
                    @Override public void paint(Graphics g) {
                        g.setColor(Theme.BG_APP);
                        g.fillRect(0, 0, getWidth(), getHeight());
                    }
                };
            }
        });
        view.add(dualSplit, BorderLayout.CENTER);
        view.add(buildFunctionKeyBar(), BorderLayout.SOUTH);
        return view;
    }

    private JPanel buildLocalPane() {
        localCard = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        localCard.setLayout(new BorderLayout());

        // Top accent bar
        JPanel accent = new JPanel();
        accent.setBackground(Theme.ACCENT);
        accent.setPreferredSize(new Dimension(0, 3));

        JPanel top = new JPanel(new BorderLayout(0, 8));
        top.setBackground(new Color(17, 25, 40));
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                new EmptyBorder(10, 12, 10, 12)));

        JPanel hdr = new JPanel(new BorderLayout(8, 0));
        hdr.setOpaque(false);
        JLabel lbl = new JLabel("LOCAL  •  Máy cá nhân");
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        lbl.setForeground(new Color(96, 165, 250));
        txtLocalFilter.setPreferredSize(new Dimension(130, 26));
        txtLocalFilter.setToolTipText("Lọc nhanh tên file...");
        JPanel fWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        fWrap.setOpaque(false);
        JLabel fl = new JLabel("Lọc:");
        fl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        fl.setForeground(Theme.TEXT_MUTED);
        fWrap.add(fl);
        fWrap.add(txtLocalFilter);
        hdr.add(lbl, BorderLayout.WEST);
        hdr.add(fWrap, BorderLayout.EAST);

        JPanel nav = new JPanel(new BorderLayout(6, 0));
        nav.setOpaque(false);
        txtLocalPath.setPreferredSize(new Dimension(200, 30));
        JButton btnUp = Theme.secondaryButton("..");
        JButton btnRef = Theme.secondaryButton("Tải lại");
        btnUp.setBorder(new EmptyBorder(5, 10, 5, 10));
        btnRef.setBorder(new EmptyBorder(5, 10, 5, 10));
        btnUp.addActionListener(e -> {
            Path parent = localDir.getParent();
            if (parent != null) { localDir = parent; refreshLocal(); }
        });
        btnRef.addActionListener(e -> refreshLocal());
        txtLocalPath.addActionListener(e -> {
            Path pth = Paths.get(txtLocalPath.getText().trim());
            if (Files.isDirectory(pth)) { localDir = pth; refreshLocal(); }
        });
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        btns.setOpaque(false);
        btns.add(btnUp);
        btns.add(btnRef);
        nav.add(txtLocalPath, BorderLayout.CENTER);
        nav.add(btns, BorderLayout.EAST);

        top.add(hdr, BorderLayout.NORTH);
        top.add(nav, BorderLayout.SOUTH);

        JPanel northWrap = new JPanel(new BorderLayout());
        northWrap.setOpaque(false);
        northWrap.add(accent, BorderLayout.NORTH);
        northWrap.add(top, BorderLayout.CENTER);

        localCard.add(northWrap, BorderLayout.NORTH);
        localCard.add(Theme.darkScrollPane(localTable), BorderLayout.CENTER);
        return localCard;
    }

    private JPanel buildRemotePane() {
        remoteCard = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        remoteCard.setLayout(new BorderLayout());

        JPanel accent = new JPanel();
        accent.setBackground(Theme.SUCCESS);
        accent.setPreferredSize(new Dimension(0, 3));

        JPanel top = new JPanel(new BorderLayout(0, 8));
        top.setBackground(new Color(17, 25, 40));
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                new EmptyBorder(10, 12, 10, 12)));

        JPanel hdr = new JPanel(new BorderLayout(8, 0));
        hdr.setOpaque(false);
        JLabel lbl = new JLabel("REMOTE  •  Shared Workspace (Pub/Sub)");
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        lbl.setForeground(new Color(52, 211, 153));

        JPanel rHdr = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        rHdr.setOpaque(false);
        JLabel fl = new JLabel("Lọc:");
        fl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        fl.setForeground(Theme.TEXT_MUTED);
        txtRemoteFilter.setPreferredSize(new Dimension(110, 26));
        cmbWorkspace.setPreferredSize(new Dimension(155, 26));
        cmbWorkspace.setBackground(Theme.BG_ELEVATED);
        cmbWorkspace.setForeground(Theme.TEXT_PRIMARY);
        rHdr.add(fl);
        rHdr.add(txtRemoteFilter);
        rHdr.add(cmbWorkspace);
        hdr.add(lbl, BorderLayout.WEST);
        hdr.add(rHdr, BorderLayout.EAST);

        txtRemotePath.setEditable(false);
        txtRemotePath.setPreferredSize(new Dimension(200, 30));
        JButton btnUp = Theme.secondaryButton("..");
        JButton btnRef = Theme.secondaryButton("Tải lại");
        btnUp.setBorder(new EmptyBorder(5, 10, 5, 10));
        btnRef.setBorder(new EmptyBorder(5, 10, 5, 10));
        btnUp.addActionListener(e -> navigateRemoteUp());
        btnRef.addActionListener(e -> refreshRemote());

        JPanel nav = new JPanel(new BorderLayout(6, 0));
        nav.setOpaque(false);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        btns.setOpaque(false);
        btns.add(btnUp);
        btns.add(btnRef);
        nav.add(txtRemotePath, BorderLayout.CENTER);
        nav.add(btns, BorderLayout.EAST);

        top.add(hdr, BorderLayout.NORTH);
        top.add(nav, BorderLayout.SOUTH);

        JPanel northWrap = new JPanel(new BorderLayout());
        northWrap.setOpaque(false);
        northWrap.add(accent, BorderLayout.NORTH);
        northWrap.add(top, BorderLayout.CENTER);

        remoteCard.add(northWrap, BorderLayout.NORTH);
        remoteCard.add(Theme.darkScrollPane(remoteTable), BorderLayout.CENTER);
        return remoteCard;
    }

    private JPanel buildFunctionKeyBar() {
        Theme.RoundedPanel bar = new Theme.RoundedPanel(10, Theme.BG_SIDEBAR, Theme.BORDER);
        bar.setLayout(new BorderLayout(8, 0));
        bar.setBorder(new EmptyBorder(8, 10, 8, 10));

        JPanel keys = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        keys.setOpaque(false);

        JButton f3 = Theme.funcKeyButton("F3", "Mở");
        JButton f4 = Theme.funcKeyButton("F4", "Sửa chung");
        JButton f5 = Theme.funcKeyButton("F5", "Copy TCP");
        JButton f6 = Theme.funcKeyButton("F6", "Đổi tên");
        JButton f7 = Theme.funcKeyButton("F7", "Thư mục");
        JButton f8 = Theme.funcKeyButton("F8", "Xóa");

        f3.addActionListener(e -> openSelectedRemote());
        f4.addActionListener(e -> openSelectedRemote());
        f5.addActionListener(e -> copyBetweenPanes());
        f6.addActionListener(e -> renameSelected());
        f7.addActionListener(e -> createFolder());
        f8.addActionListener(e -> deleteSelected());

        keys.add(f3); keys.add(f4); keys.add(f5);
        keys.add(f6); keys.add(f7); keys.add(f8);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        actions.setOpaque(false);
        JButton btnShare = Theme.secondaryButton("Phân quyền");
        JButton btnNewDoc = Theme.primaryButton("+ File cộng tác");
        btnShare.addActionListener(e -> shareSelectedRemote());
        btnNewDoc.addActionListener(e -> createCollabDoc());
        btnShare.setVisible(isAdmin);
        actions.add(btnShare);
        actions.add(btnNewDoc);

        bar.add(keys, BorderLayout.WEST);
        bar.add(actions, BorderLayout.EAST);
        return bar;
    }

    private JPanel buildNetworkAuditView() {
        JPanel p = new JPanel(new BorderLayout(0, 12));
        p.setOpaque(false);

        // 4 KPI cards row
        JPanel kpis = new JPanel(new GridLayout(1, 4, 12, 0));
        kpis.setOpaque(false);
        kpis.add(kpiCard("WEBSOCKET RFC 6455", ":" + wsPort, "OT • Pub/Sub • Whiteboard", Theme.SUCCESS));
        kpis.add(kpiCard("TCP FILE TRANSFER", ":" + tcpPort, "Chunk 64KB • SHA-256", new Color(249, 115, 22)));
        kpis.add(kpiCard("UDP CURSOR RELAY", ":" + udpPort, "Phi kết nối • Độ trễ thấp", Theme.PURPLE));
        kpis.add(kpiCard("MULTICAST LAN", ":9888", Protocol.DEFAULT_MULTICAST_GROUP + " (TTL=1)", new Color(236, 72, 153)));

        Theme.RoundedPanel hostStrip = new Theme.RoundedPanel(10, Theme.BG_SURFACE, Theme.BORDER);
        hostStrip.setLayout(new BorderLayout());
        hostStrip.setBorder(new EmptyBorder(10, 14, 10, 14));
        JPanel infoLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 18, 0));
        infoLeft.setOpaque(false);
        lblLocalIpVal.setFont(new Font("Consolas", Font.BOLD, 12));
        lblLocalIpVal.setForeground(new Color(96, 165, 250));
        lblServerHostVal.setFont(new Font("Consolas", Font.BOLD, 12));
        lblServerHostVal.setForeground(Theme.SUCCESS);
        infoLeft.add(pairLabel("Local IP (InetAddress):", lblLocalIpVal));
        infoLeft.add(pairLabel("Remote Server:", lblServerHostVal));

        JButton btnRefAudit = Theme.primaryButton("Tải lại Audit Log");
        btnRefAudit.setBorder(new EmptyBorder(6, 14, 6, 14));
        btnRefAudit.addActionListener(e -> { refreshNetworkInfo(); refreshAuditLogs(); });
        hostStrip.add(infoLeft, BorderLayout.WEST);
        hostStrip.add(btnRefAudit, BorderLayout.EAST);

        JPanel northWrap = new JPanel(new BorderLayout(0, 10));
        northWrap.setOpaque(false);
        northWrap.add(kpis, BorderLayout.NORTH);
        northWrap.add(hostStrip, BorderLayout.SOUTH);

        JTable auditTable = styledTable(auditModel);
        auditTable.getColumnModel().getColumn(0).setPreferredWidth(135);
        auditTable.getColumnModel().getColumn(1).setPreferredWidth(90);
        auditTable.getColumnModel().getColumn(2).setPreferredWidth(120);
        auditTable.getColumnModel().getColumn(3).setPreferredWidth(110);
        auditTable.getColumnModel().getColumn(4).setPreferredWidth(460);
        auditTable.getColumnModel().getColumn(0).setCellRenderer(new MutedRenderer());
        auditTable.getColumnModel().getColumn(1).setCellRenderer(new BoldTextRenderer());
        auditTable.getColumnModel().getColumn(2).setCellRenderer(new AuditActionRenderer());
        auditTable.getColumnModel().getColumn(3).setCellRenderer(new MonoAccentRenderer());
        auditTable.getColumnModel().getColumn(4).setCellRenderer(new NormalTextRenderer());

        Theme.RoundedPanel tableCard = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        tableCard.setLayout(new BorderLayout());
        JLabel tblTitle = new JLabel("  NHẬT KÝ HOẠT ĐỘNG & BẢO MẬT (CSDL CHUẨN 3NF — AUDIT_LOGS)");
        tblTitle.setFont(new Font("Segoe UI", Font.BOLD, 11));
        tblTitle.setForeground(Theme.TEXT_SECONDARY);
        tblTitle.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                new EmptyBorder(10, 10, 10, 10)));
        tableCard.add(tblTitle, BorderLayout.NORTH);
        tableCard.add(Theme.darkScrollPane(auditTable), BorderLayout.CENTER);

        p.add(northWrap, BorderLayout.NORTH);
        p.add(tableCard, BorderLayout.CENTER);
        return p;
    }

    private JPanel pairLabel(String k, JLabel v) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        p.setOpaque(false);
        JLabel lk = new JLabel(k);
        lk.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        lk.setForeground(Theme.TEXT_SECONDARY);
        p.add(lk); p.add(v);
        return p;
    }

    private JPanel kpiCard(String title, String bigVal, String sub, Color accent) {
        Theme.RoundedPanel c = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        c.setLayout(new BorderLayout());
        JPanel strip = new JPanel();
        strip.setBackground(accent);
        strip.setPreferredSize(new Dimension(0, 3));
        c.add(strip, BorderLayout.NORTH);

        JPanel inner = new JPanel();
        inner.setOpaque(false);
        inner.setLayout(new BoxLayout(inner, BoxLayout.Y_AXIS));
        inner.setBorder(new EmptyBorder(12, 14, 12, 14));
        JLabel lt = new JLabel(title);
        lt.setFont(new Font("Segoe UI", Font.BOLD, 10));
        lt.setForeground(Theme.TEXT_MUTED);
        JLabel lv = new JLabel(bigVal);
        lv.setFont(new Font("Consolas", Font.BOLD, 24));
        lv.setForeground(accent);
        JLabel ls = new JLabel(sub);
        ls.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        ls.setForeground(Theme.TEXT_SECONDARY);
        inner.add(lt);
        inner.add(Box.createVerticalStrut(4));
        inner.add(lv);
        inner.add(Box.createVerticalStrut(4));
        inner.add(ls);
        c.add(inner, BorderLayout.CENTER);
        return c;
    }

    private JPanel buildStatusBar() {
        JPanel bar = new JPanel(new BorderLayout(12, 0));
        bar.setBackground(Theme.BG_SIDEBAR);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                new EmptyBorder(6, 14, 6, 14)));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        lblStatusDot.setForeground(Theme.SUCCESS);
        lblStatusDot.setFont(new Font("Segoe UI", Font.PLAIN, 9));
        lblStatus.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        lblStatus.setForeground(Theme.TEXT_SECONDARY);
        left.add(lblStatusDot);
        left.add(lblStatus);

        progressBar.setPreferredSize(new Dimension(210, 14));
        progressBar.setStringPainted(true);
        progressBar.setBackground(Theme.BG_ELEVATED);
        progressBar.setForeground(Theme.ACCENT);
        progressBar.setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1));
        progressBar.setVisible(false);

        bar.add(left, BorderLayout.CENTER);
        bar.add(progressBar, BorderLayout.EAST);
        return bar;
    }

    private void updateActivePaneBorder() {
        if (localCard != null) {
            localCard.setBorderColor("LOCAL".equals(activePane) ? Theme.ACCENT : Theme.BORDER);
            localCard.repaint();
        }
        if (remoteCard != null) {
            remoteCard.setBorderColor("REMOTE".equals(activePane) ? Theme.SUCCESS : Theme.BORDER);
            remoteCard.repaint();
        }
    }

    private void wireEvents() {
        localTable.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) { activePane = "LOCAL"; updateActivePaneBorder(); }
        });
        remoteTable.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) { activePane = "REMOTE"; updateActivePaneBorder(); }
        });

        localTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                activePane = "LOCAL";
                updateActivePaneBorder();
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
                updateActivePaneBorder();
                if (e.getClickCount() == 2) openSelectedRemote();
            }
        });

        txtLocalFilter.getDocument().addDocumentListener(simpleDocListener(this::applyLocalFilter));
        txtRemoteFilter.getDocument().addDocumentListener(simpleDocListener(this::applyRemoteFilter));

        JComponent root = getRootPane();
        bindKey(root, KeyEvent.VK_F3, "open", this::openSelectedRemote);
        bindKey(root, KeyEvent.VK_F4, "edit", this::openSelectedRemote);
        bindKey(root, KeyEvent.VK_F5, "copy", this::copyBetweenPanes);
        bindKey(root, KeyEvent.VK_F6, "rename", this::renameSelected);
        bindKey(root, KeyEvent.VK_F7, "mkdir", this::createFolder);
        bindKey(root, KeyEvent.VK_F8, "delete", this::deleteSelected);

        ws.addEventListener(msg -> SwingUtilities.invokeLater(() -> {
            String type = JsonUtil.getString(msg, "type", "");
            switch (type) {
                case Protocol.MSG_DOC_CHANGED -> {
                    setStatus(Theme.SUCCESS, "Cập nhật từ " + JsonUtil.getString(msg, "actor", "") + ": "
                            + JsonUtil.getString(msg, "action", "") + " " + JsonUtil.getString(msg, "name", ""));
                    refreshRemote();
                }
                case Protocol.MSG_SYSTEM_NOTICE ->
                        setStatus(Theme.ACCENT_LIGHT, "[Thông báo] " + JsonUtil.getString(msg, "message", ""));
                case "NOTIFY", "ADMIN_NOTIFY" -> {
                    String actor = JsonUtil.getString(msg, "actor", "");
                    if (!actor.equals(username)) {
                        setStatus(Theme.WARNING, "🔔 " + JsonUtil.getString(msg, "message", ""));
                        Toolkit.getDefaultToolkit().beep();
                    }
                }
                case Protocol.MSG_OT_BROADCAST, Protocol.MSG_DOC_STATE,
                        Protocol.MSG_CHAT_MSG, Protocol.MSG_CURSOR_MOVE -> editorPanel.handleServerEvent(msg);
                case Protocol.MSG_WB_OP, Protocol.MSG_WB_CLEAR -> whiteboardPanel.handleServerEvent(msg);
                case Protocol.MSG_PRESENCE_LIST -> {
                    editorPanel.handleServerEvent(msg);
                    whiteboardPanel.handleServerEvent(msg);
                }
            }
        }));
        ws.setOnDisconnect(() -> SwingUtilities.invokeLater(() -> {
            lblConnBadge.setText("  ●  Ngắt kết nối  ");
            lblConnBadge.setForeground(Theme.DANGER);
            lblConnBadge.setBackground(new Color(127, 29, 29, 130));
            setStatus(Theme.DANGER, "Mất kết nối tới Server!");
        }));

        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (udp != null) udp.close();
                ws.close();
            }
        });
    }

    private DocumentListener simpleDocListener(Runnable r) {
        return new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { r.run(); }
            @Override public void removeUpdate(DocumentEvent e) { r.run(); }
            @Override public void changedUpdate(DocumentEvent e) { r.run(); }
        };
    }

    private void bindKey(JComponent comp, int keyCode, String name, Runnable action) {
        comp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(keyCode, 0), name);
        comp.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { action.run(); }
        });
    }

    private void refreshLocal() {
        txtLocalPath.setText(localDir.toAbsolutePath().toString());
        allLocalEntries.clear();
        File[] files = localDir.toFile().listFiles();
        if (files != null) {
            Arrays.sort(files, Comparator.comparing(File::isFile).thenComparing(f -> f.getName().toLowerCase()));
            allLocalEntries.addAll(Arrays.asList(files));
        }
        applyLocalFilter();
    }

    private void applyLocalFilter() {
        String q = txtLocalFilter.getText().trim().toLowerCase();
        localEntries.clear();
        localModel.setRowCount(0);
        for (File f : allLocalEntries) {
            if (!q.isEmpty() && !f.getName().toLowerCase().contains(q)) continue;
            localEntries.add(f);
            localModel.addRow(new Object[]{
                    new FileCell(f.getName(), f.isDirectory() ? "FOLDER" : "BINARY"),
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
                    allRemoteEntries.clear();
                    allRemoteEntries.addAll(get());
                    applyRemoteFilter();
                    txtRemotePath.setText("/" + cmbWorkspace.getSelectedItem()
                            + (currentRemoteParentId == null ? "" : "/... (folder #" + currentRemoteParentId + ")"));
                } catch (Exception ex) {
                    setStatus(Theme.DANGER, "Lỗi tải Remote: " + ex.getMessage());
                }
            }
        }.execute();
    }

    private void applyRemoteFilter() {
        String q = txtRemoteFilter.getText().trim().toLowerCase();
        remoteEntries.clear();
        remoteModel.setRowCount(0);
        for (Map<String, Object> d : allRemoteEntries) {
            String name = JsonUtil.getString(d, "docName", "");
            if (!q.isEmpty() && !name.toLowerCase().contains(q)) continue;
            remoteEntries.add(d);
            String type = JsonUtil.getString(d, "docType", "BINARY");
            boolean isDir = "FOLDER".equals(type);
            remoteModel.addRow(new Object[]{
                    new FileCell(name, type),
                    isDir ? "<DIR>" : FileUtils.formatSize(JsonUtil.getLong(d, "fileSize", 0)),
                    isDir ? "" : "r" + JsonUtil.getLong(d, "currentRevision", 0),
                    JsonUtil.getString(d, "myPermission", ""),
                    JsonUtil.getString(d, "ownerUsername", "")
            });
        }
    }

    private void navigateRemoteUp() {
        currentRemoteParentId = remoteParentStack.isEmpty() ? null : remoteParentStack.pop();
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
        } else if ("TEXT".equals(type) || "CODE".equals(type) || "WORD".equals(type)) {
            selectCard(CARD_EDITOR);
            editorPanel.openDocument(docId);
        } else if ("WHITEBOARD".equals(type)) {
            selectCard(CARD_WB);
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
        setStatus(Theme.ACCENT_LIGHT, "Đang upload TCP (64KB + SHA-256): " + localFile.getFileName());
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
                        setStatus(Theme.SUCCESS, "Upload thành công: " + localFile.getFileName()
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
        setStatus(Theme.ACCENT_LIGHT, "Đang download TCP (64KB + SHA-256): " + name);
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
                        setStatus(Theme.SUCCESS, "Download thành công về " + target + " (SHA-256 OK)");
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
        JTextField txtName = new JTextField("TaiLieu.java");
        JComboBox<String> cmbType = new JComboBox<>(new String[]{"CODE", "TEXT", "WORD", "PDF", "EXCEL", "POWERPOINT", "WHITEBOARD"});
        Map<String, String> extMap = Map.of(
                "CODE", ".java", "TEXT", ".txt", "WORD", ".docx",
                "PDF", ".pdf", "EXCEL", ".xlsx", "POWERPOINT", ".pptx", "WHITEBOARD", ".wb");
        cmbType.addActionListener(ev -> {
            String ext = extMap.getOrDefault((String) cmbType.getSelectedItem(), ".txt");
            String cur = txtName.getText().trim();
            String base = cur.isEmpty() ? "TaiLieu" : cur.replaceAll("\\.[^.]+$", "");
            txtName.setText(base + ext);
        });
        JPanel p = new JPanel(new GridLayout(2, 2, 8, 8));
        p.add(new JLabel("Tên tài liệu:")); p.add(txtName);
        p.add(new JLabel("Loại tài liệu:")); p.add(cmbType);
        if (JOptionPane.showConfirmDialog(this, p, "Tạo tài liệu cộng tác mới", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }
        String name = txtName.getText().trim();
        String type = (String) cmbType.getSelectedItem();
        if (name.isEmpty()) return;
        String starter = "CODE".equals(type) ? "// Code cộng tác thời gian thực\npublic class Demo {\n}\n"
                : "TEXT".equals(type) ? "Ghi chú cộng tác nhóm...\n"
                : "WORD".equals(type) ? "Tài liệu Word tạo từ CollabCommander (CMP180)."
                : "";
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
        if (!isAdmin) {
            JOptionPane.showMessageDialog(this, "Chỉ tài khoản ADMIN mới được chỉnh phân quyền.");
            return;
        }
        int row = remoteTable.getSelectedRow();
        if (row < 0 || row >= remoteEntries.size()) {
            JOptionPane.showMessageDialog(this, "Vui lòng chọn 1 tài liệu ở khung REMOTE trước khi phân quyền.");
            return;
        }
        Map<String, Object> d = remoteEntries.get(row);
        new SharePermissionDialog(this, ws, JsonUtil.getLong(d, "docId", 0),
                JsonUtil.getString(d, "docName", "")).setVisible(true);
    }

    private void refreshNetworkInfo() {
        String localIp = "127.0.0.1";
        try { localIp = InetAddress.getLocalHost().getHostAddress(); } catch (Exception ignored) {}
        lblLocalIpVal.setText(localIp);
        lblServerHostVal.setText(host + " (WS:" + wsPort + " TCP:" + tcpPort + " UDP:" + udpPort + ")");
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

    private void setStatus(Color dotColor, String text) {
        lblStatusDot.setForeground(dotColor);
        lblStatus.setForeground(Theme.TEXT_PRIMARY);
        lblStatus.setText(text);
    }

    // ===== Table Cell Renderers =====
    private record FileCell(String name, String docType) {}

    private static class FileNameRenderer extends DefaultTableCellRenderer {
        private final boolean local;
        FileNameRenderer(boolean local) { this.local = local; }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int col) {
            JLabel l = new JLabel();
            l.setOpaque(true);
            l.setBorder(new EmptyBorder(0, 10, 0, 8));
            l.setBackground(isSelected ? Theme.BG_SELECT : (row % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            if (value instanceof FileCell fc) {
                l.setText(fc.name());
                l.setIcon(Theme.fileIcon(fc.docType()));
                l.setIconTextGap(8);
                l.setFont(new Font("Segoe UI", "FOLDER".equals(fc.docType()) ? Font.BOLD : Font.PLAIN, 13));
                l.setForeground("FOLDER".equals(fc.docType())
                        ? new Color(252, 211, 77)
                        : (local ? Theme.TEXT_PRIMARY : Color.WHITE));
            } else {
                l.setText(String.valueOf(value));
                l.setForeground(Theme.TEXT_PRIMARY);
            }
            return l;
        }
    }

    private static class RightMutedRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            JLabel l = new JLabel(v == null ? "" : v.toString());
            l.setOpaque(true);
            l.setHorizontalAlignment(SwingConstants.RIGHT);
            l.setFont(new Font("Consolas", Font.PLAIN, 11));
            l.setForeground(Theme.TEXT_SECONDARY);
            l.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            l.setBorder(new EmptyBorder(0, 6, 0, 10));
            return l;
        }
    }

    private static class MutedRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            JLabel l = new JLabel(v == null ? "" : v.toString());
            l.setOpaque(true);
            l.setFont(new Font("Segoe UI", Font.PLAIN, 12));
            l.setForeground(Theme.TEXT_MUTED);
            l.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            l.setBorder(new EmptyBorder(0, 10, 0, 8));
            return l;
        }
    }

    private static class MonoAccentRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            JLabel l = new JLabel(v == null ? "" : v.toString());
            l.setOpaque(true);
            l.setFont(new Font("Consolas", Font.BOLD, 11));
            l.setForeground(new Color(147, 197, 253));
            l.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            l.setBorder(new EmptyBorder(0, 10, 0, 6));
            return l;
        }
    }

    private static class BoldTextRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            JLabel l = new JLabel(v == null ? "" : v.toString());
            l.setOpaque(true);
            l.setFont(new Font("Segoe UI", Font.BOLD, 12));
            l.setForeground(Theme.TEXT_PRIMARY);
            l.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            l.setBorder(new EmptyBorder(0, 10, 0, 8));
            return l;
        }
    }

    private static class NormalTextRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            JLabel l = new JLabel(v == null ? "" : v.toString());
            l.setOpaque(true);
            l.setFont(new Font("Segoe UI", Font.PLAIN, 12));
            l.setForeground(Theme.TEXT_SECONDARY);
            l.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            l.setBorder(new EmptyBorder(0, 10, 0, 8));
            return l;
        }
    }

    private static class PermPillRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            String perm = v == null ? "" : v.toString();
            JPanel wrap = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
            wrap.setOpaque(true);
            wrap.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            if (!perm.isEmpty()) {
                Color bg, fg;
                switch (perm) {
                    case "OWNER" -> { bg = new Color(6, 78, 59); fg = new Color(110, 231, 183); }
                    case "EDITOR" -> { bg = new Color(30, 58, 138); fg = new Color(147, 197, 253); }
                    default -> { bg = new Color(120, 53, 15); fg = new Color(252, 211, 77); }
                }
                wrap.add(Theme.badge(perm, bg, fg));
            }
            return wrap;
        }
    }

    private static class AuditActionRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            String act = v == null ? "" : v.toString();
            JPanel wrap = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
            wrap.setOpaque(true);
            wrap.setBackground(sel ? Theme.BG_SELECT : (r % 2 == 1 ? Theme.BG_ALT_ROW : Theme.BG_SURFACE));
            Color bg = new Color(30, 41, 59), fg = Theme.TEXT_PRIMARY;
            if (act.contains("LOGIN_OK") || act.contains("INIT")) { bg = new Color(6, 78, 59); fg = new Color(110, 231, 183); }
            else if (act.contains("UPLOAD") || act.contains("DOWNLOAD") || act.contains("CREATE")) { bg = new Color(30, 58, 138); fg = new Color(147, 197, 253); }
            else if (act.contains("ROLLBACK") || act.contains("VER_")) { bg = new Color(120, 53, 15); fg = new Color(252, 211, 77); }
            else if (act.contains("PERM")) { bg = new Color(76, 29, 149); fg = new Color(196, 181, 253); }
            else if (act.contains("DELETE") || act.contains("FAIL")) { bg = new Color(127, 29, 29); fg = new Color(252, 165, 165); }
            wrap.add(Theme.badge(act, bg, fg));
            return wrap;
        }
    }

    // ===== Theme.java (Midnight Slate Design System + Custom Vector Components) =====
    public static final class Theme {
        public static final Color BG_APP = new Color(11, 17, 32);
        public static final Color BG_SIDEBAR = new Color(15, 23, 42);
        public static final Color BG_SURFACE = new Color(19, 28, 46);
        public static final Color BG_ELEVATED = new Color(30, 41, 59);
        public static final Color BG_ALT_ROW = new Color(22, 32, 51);
        public static final Color BG_SELECT = new Color(30, 58, 95);

        public static final Color BORDER = new Color(40, 53, 72);
        public static final Color BORDER_FOCUS = new Color(59, 130, 246);
        public static final Color TEXT_PRIMARY = new Color(241, 245, 249);
        public static final Color TEXT_SECONDARY = new Color(148, 163, 184);
        public static final Color TEXT_MUTED = new Color(100, 116, 139);

        public static final Color ACCENT = new Color(59, 130, 246);
        public static final Color ACCENT_HOVER = new Color(37, 99, 235);
        public static final Color ACCENT_LIGHT = new Color(147, 197, 253);
        public static final Color SUCCESS = new Color(16, 185, 129);
        public static final Color WARNING = new Color(245, 158, 11);
        public static final Color DANGER = new Color(239, 68, 68);
        public static final Color PURPLE = new Color(139, 92, 246);

        public static final Font FONT_UI = new Font("Segoe UI", Font.PLAIN, 13);
        public static final Font FONT_UI_BOLD = new Font("Segoe UI", Font.BOLD, 13);
        public static final Font FONT_SMALL = new Font("Segoe UI", Font.PLAIN, 11);
        public static final Font FONT_SMALL_12 = new Font("Segoe UI", Font.PLAIN, 12);
        public static final Font FONT_MONO = new Font("Consolas", Font.PLAIN, 14);

        private Theme() {}

        public static void applyGlobalLookAndFeel() {
            try {
                UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
            } catch (Exception ignored) {}
            UIManager.put("Table.font", FONT_UI);
            UIManager.put("TableHeader.font", FONT_UI_BOLD);
            UIManager.put("Label.font", FONT_UI);
            UIManager.put("Label.foreground", TEXT_PRIMARY);
            UIManager.put("Button.font", FONT_UI);
            UIManager.put("TextField.font", FONT_UI);
            UIManager.put("ComboBox.font", FONT_UI);
            UIManager.put("ComboBox.background", BG_ELEVATED);
            UIManager.put("ComboBox.foreground", TEXT_PRIMARY);
            UIManager.put("OptionPane.background", BG_SIDEBAR);
            UIManager.put("Panel.background", BG_SIDEBAR);
            UIManager.put("OptionPane.messageForeground", TEXT_PRIMARY);
        }

        public static class RoundedPanel extends JPanel {
            private final int radius;
            private Color fillColor;
            private Color borderColor;

            public RoundedPanel(int radius, Color fillColor, Color borderColor) {
                this.radius = radius;
                this.fillColor = fillColor;
                this.borderColor = borderColor;
                setOpaque(false);
            }

            public void setBorderColor(Color c) { this.borderColor = c; }
            public void setFillColor(Color c) { this.fillColor = c; }

            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(fillColor);
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
                g2.setColor(borderColor);
                g2.setStroke(new BasicStroke(1.2f));
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
                g2.dispose();
                super.paintComponent(g);
            }
        }

        public static class AvatarLabel extends JComponent {
            private final String letter;
            private final Color bg;
            private final int size;

            public AvatarLabel(String letter, Color bg, int size) {
                this.letter = letter;
                this.bg = bg;
                this.size = size;
                setPreferredSize(new Dimension(size, size));
            }

            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(bg);
                g2.fillOval(0, 0, size, size);
                g2.setColor(Color.WHITE);
                g2.setFont(new Font("Segoe UI", Font.BOLD, 13));
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString(letter, (size - fm.stringWidth(letter)) / 2,
                        (size + fm.getAscent() - fm.getDescent()) / 2);
                g2.dispose();
            }
        }

        public static JButton primaryButton(String text) {
            return styledButton(text, ACCENT, ACCENT_HOVER, new Color(29, 78, 216), Color.WHITE, null, 8);
        }

        public static JButton secondaryButton(String text) {
            return styledButton(text, BG_ELEVATED, new Color(51, 65, 85), new Color(30, 41, 59), TEXT_PRIMARY, BORDER, 8);
        }

        public static JButton ghostButton(String text) {
            return styledButton(text, new Color(0, 0, 0, 0), BG_ELEVATED, BG_SURFACE, ACCENT_LIGHT, null, 8);
        }

        public static JButton dangerButton(String text) {
            return styledButton(text, new Color(127, 29, 29), DANGER, new Color(153, 27, 27), new Color(254, 226, 226), new Color(185, 28, 28), 8);
        }

        private static JButton styledButton(String text, Color base, Color hover, Color press,
                                            Color fg, Color borderCol, int radius) {
            JButton b = new JButton(text) {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    Color cur = !isEnabled() ? new Color(30, 41, 59)
                            : getModel().isPressed() ? press
                            : getModel().isRollover() ? hover
                            : getBackground();
                    if (cur.getAlpha() > 0) {
                        g2.setColor(cur);
                        g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
                    }
                    if (borderCol != null) {
                        g2.setColor(borderCol);
                        g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
                    }
                    g2.dispose();
                    super.paintComponent(g);
                }
            };
            b.setFont(FONT_UI_BOLD);
            b.setBackground(base);
            b.setForeground(fg);
            b.setFocusPainted(false);
            b.setOpaque(false);
            b.setContentAreaFilled(false);
            b.setBorderPainted(false);
            b.setBorder(new EmptyBorder(7, 14, 7, 14));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        public static JButton funcKeyButton(String key, String label) {
            JButton b = new JButton() {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    Color bg = getModel().isPressed() ? new Color(30, 58, 138)
                            : getModel().isRollover() ? new Color(51, 65, 85)
                            : BG_ELEVATED;
                    g2.setColor(bg);
                    g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 8, 8);
                    g2.setColor(getModel().isRollover() ? ACCENT : BORDER);
                    g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 8, 8);

                    // Keycap pill
                    g2.setColor(new Color(15, 23, 42));
                    g2.fillRoundRect(6, 5, 26, getHeight() - 11, 5, 5);
                    g2.setFont(new Font("Consolas", Font.BOLD, 11));
                    g2.setColor(new Color(147, 197, 253));
                    FontMetrics kfm = g2.getFontMetrics();
                    g2.drawString(key, 6 + (26 - kfm.stringWidth(key)) / 2,
                            (getHeight() + kfm.getAscent() - kfm.getDescent()) / 2);

                    // Label
                    g2.setFont(new Font("Segoe UI", Font.BOLD, 12));
                    g2.setColor(TEXT_PRIMARY);
                    FontMetrics lfm = g2.getFontMetrics();
                    g2.drawString(label, 38, (getHeight() + lfm.getAscent() - lfm.getDescent()) / 2);
                    g2.dispose();
                }

                @Override
                public Dimension getPreferredSize() {
                    FontMetrics lfm = getFontMetrics(new Font("Segoe UI", Font.BOLD, 12));
                    return new Dimension(48 + lfm.stringWidth(label), 32);
                }
            };
            b.setToolTipText(key + " — " + label);
            b.setFocusPainted(false);
            b.setOpaque(false);
            b.setContentAreaFilled(false);
            b.setBorderPainted(false);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        public static JTextField modernTextField(String text) {
            JTextField f = new JTextField(text);
            styleInput(f);
            return f;
        }

        public static JPasswordField modernPasswordField(String text) {
            JPasswordField f = new JPasswordField(text);
            styleInput(f);
            return f;
        }

        private static void styleInput(JTextField f) {
            f.setBackground(BG_ELEVATED);
            f.setForeground(TEXT_PRIMARY);
            f.setCaretColor(Color.WHITE);
            f.setFont(FONT_UI);
            f.setSelectionColor(new Color(37, 99, 235));
            f.setSelectedTextColor(Color.WHITE);
            Border normal = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(BORDER, 1),
                    new EmptyBorder(4, 10, 4, 10));
            Border focused = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(BORDER_FOCUS, 1),
                    new EmptyBorder(4, 10, 4, 10));
            f.setBorder(normal);
            f.addFocusListener(new FocusAdapter() {
                @Override public void focusGained(FocusEvent e) { f.setBorder(focused); }
                @Override public void focusLost(FocusEvent e) { f.setBorder(normal); }
            });
        }

        public static JLabel badge(String text, Color bg, Color fg) {
            JLabel l = new JLabel(text) {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(getBackground());
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                    g2.dispose();
                    super.paintComponent(g);
                }
            };
            l.setFont(new Font("Segoe UI", Font.BOLD, 10));
            l.setOpaque(false);
            l.setBackground(bg);
            l.setForeground(fg);
            l.setBorder(new EmptyBorder(3, 8, 3, 8));
            return l;
        }

        public static JScrollPane darkScrollPane(Component view) {
            JScrollPane sp = new JScrollPane(view);
            sp.setBorder(null);
            sp.getViewport().setBackground(BG_SURFACE);
            sp.setBackground(BG_SURFACE);
            sp.getVerticalScrollBar().setUI(new DarkScrollBarUI());
            sp.getHorizontalScrollBar().setUI(new DarkScrollBarUI());
            sp.getVerticalScrollBar().setPreferredSize(new Dimension(9, 0));
            sp.getHorizontalScrollBar().setPreferredSize(new Dimension(0, 9));
            return sp;
        }

        private static class DarkScrollBarUI extends BasicScrollBarUI {
            @Override protected void configureScrollBarColors() {
                thumbColor = new Color(51, 65, 85);
                trackColor = BG_SURFACE;
            }
            @Override protected JButton createDecreaseButton(int o) { return zeroBtn(); }
            @Override protected JButton createIncreaseButton(int o) { return zeroBtn(); }
            private JButton zeroBtn() {
                JButton b = new JButton();
                b.setPreferredSize(new Dimension(0, 0));
                return b;
            }
            @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
                if (r.isEmpty() || !scrollbar.isEnabled()) return;
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(isThumbRollover() ? new Color(100, 116, 139) : thumbColor);
                g2.fillRoundRect(r.x + 2, r.y + 2, r.width - 4, r.height - 4, 6, 6);
                g2.dispose();
            }
        }

        public static Icon appLogoIcon(int size) {
            return new Icon() {
                @Override public int getIconWidth() { return size; }
                @Override public int getIconHeight() { return size; }
                @Override public void paintIcon(Component c, Graphics g, int x, int y) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setPaint(new GradientPaint(x, y, new Color(59, 130, 246), x + size, y + size, new Color(16, 185, 129)));
                    g2.fillRoundRect(x, y, size, size, size / 3, size / 3);
                    g2.setColor(Color.WHITE);
                    int p = size / 4;
                    int pw = (size - p * 2 - 2) / 2;
                    int ph = size - p * 2;
                    g2.fillRoundRect(x + p, y + p, pw, ph, 3, 3);
                    g2.setColor(new Color(255, 255, 255, 190));
                    g2.fillRoundRect(x + p + pw + 2, y + p, pw, ph, 3, 3);
                    g2.dispose();
                }
            };
        }

        public static Icon fileIcon(String docType) {
            return new Icon() {
                @Override public int getIconWidth() { return 18; }
                @Override public int getIconHeight() { return 18; }
                @Override public void paintIcon(Component c, Graphics g, int x, int y) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    if ("FOLDER".equals(docType)) {
                        g2.setColor(new Color(245, 158, 11));
                        g2.fillRoundRect(x + 1, y + 3, 7, 4, 2, 2);
                        g2.fillRoundRect(x + 1, y + 5, 16, 11, 3, 3);
                        g2.setColor(new Color(252, 211, 77));
                        g2.fillRoundRect(x + 1, y + 7, 16, 8, 3, 3);
                    } else if ("CODE".equals(docType)) {
                        g2.setColor(new Color(59, 130, 246));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g2.drawLine(x + 7, y + 6, x + 5, y + 9);
                        g2.drawLine(x + 5, y + 9, x + 7, y + 12);
                        g2.drawLine(x + 11, y + 6, x + 13, y + 9);
                        g2.drawLine(x + 13, y + 9, x + 11, y + 12);
                    } else if ("TEXT".equals(docType)) {
                        g2.setColor(new Color(16, 185, 129));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g2.drawLine(x + 5, y + 6, x + 13, y + 6);
                        g2.drawLine(x + 5, y + 9, x + 13, y + 9);
                        g2.drawLine(x + 5, y + 12, x + 10, y + 12);
                    } else if ("WHITEBOARD".equals(docType)) {
                        g2.setColor(new Color(139, 92, 246));
                        g2.fillRoundRect(x + 1, y + 2, 16, 14, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setStroke(new BasicStroke(1.4f));
                        g2.drawOval(x + 4, y + 5, 5, 5);
                        g2.drawRect(x + 10, y + 8, 4, 4);
                    } else if ("WORD".equals(docType)) {
                        g2.setColor(new Color(37, 99, 235));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setFont(new Font("Segoe UI", Font.BOLD, 10));
                        g2.drawString("W", x + 4, y + 13);
                    } else if ("PDF".equals(docType)) {
                        g2.setColor(new Color(220, 38, 38));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setFont(new Font("Segoe UI", Font.BOLD, 6));
                        g2.drawString("PDF", x + 3, y + 12);
                    } else if ("EXCEL".equals(docType)) {
                        g2.setColor(new Color(5, 150, 105));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setFont(new Font("Segoe UI", Font.BOLD, 10));
                        g2.drawString("X", x + 5, y + 13);
                    } else if ("POWERPOINT".equals(docType)) {
                        g2.setColor(new Color(234, 88, 12));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(Color.WHITE);
                        g2.setFont(new Font("Segoe UI", Font.BOLD, 10));
                        g2.drawString("P", x + 5, y + 13);
                    } else {
                        g2.setColor(new Color(100, 116, 139));
                        g2.fillRoundRect(x + 2, y + 1, 14, 16, 3, 3);
                        g2.setColor(new Color(203, 213, 225));
                        g2.fillRect(x + 5, y + 9, 8, 2);
                    }
                    g2.dispose();
                }
            };
        }

        public static Icon navIcon(String kind, Color color) {
            return new Icon() {
                @Override public int getIconWidth() { return 18; }
                @Override public int getIconHeight() { return 18; }
                @Override public void paintIcon(Component c, Graphics g, int x, int y) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(color);
                    g2.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    switch (kind) {
                        case "files" -> {
                            g2.drawRoundRect(x + 1, y + 2, 7, 14, 2, 2);
                            g2.drawRoundRect(x + 10, y + 2, 7, 14, 2, 2);
                        }
                        case "editor" -> {
                            g2.drawLine(x + 6, y + 4, x + 2, y + 9);
                            g2.drawLine(x + 2, y + 9, x + 6, y + 14);
                            g2.drawLine(x + 12, y + 4, x + 16, y + 9);
                            g2.drawLine(x + 16, y + 9, x + 12, y + 14);
                            g2.drawLine(x + 10, y + 3, x + 8, y + 15);
                        }
                        case "wb" -> {
                            g2.drawRoundRect(x + 2, y + 2, 14, 14, 3, 3);
                            g2.draw(new Line2D.Double(x + 5, y + 12, x + 9, y + 6));
                            g2.draw(new Line2D.Double(x + 9, y + 6, x + 13, y + 10));
                        }
                        case "net" -> {
                            g2.draw(new Ellipse2D.Double(x + 2, y + 2, 14, 14));
                            g2.drawLine(x + 2, y + 9, x + 16, y + 9);
                            g2.draw(new Ellipse2D.Double(x + 6, y + 2, 6, 14));
                        }
                    }
                    g2.dispose();
                }
            };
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
        public static String formatTime(long epochMs) { return FMT.format(new Date(epochMs)); }
        public static String shortIsoTime(String iso) {
            if (iso == null || iso.isBlank()) return "";
            return iso.length() >= 16 ? iso.substring(0, 10) + " " + iso.substring(11, 16) : iso;
        }
    }

    // ===== CollabEditorPanel.java (VS Code Dark Inspired) =====
    public static class CollabEditorPanel extends JPanel {
        private static final Pattern JAVA_TOKENS = Pattern.compile(
                "(//[^\\n]*)|(\"([^\"\\\\]|\\\\.)*\")|\\b(package|import|public|private|protected|class|interface|record|enum|extends|implements|static|final|void|return|new|try|catch|finally|throw|throws|if|else|for|while|switch|case|break|continue|boolean|int|long|double|float|byte|char|String|var|true|false|null)\\b|(\\b\\d+\\b)"
        );

        private final Frame owner;
        private final WsClient ws;
        private final UdpPresenceClient udp;
        private final String username;
        private final boolean isAdmin;
        private final String clientId;

        private final JLabel lblDocTitle = new JLabel("Chọn file Text / Code ở mục Quản lý File để bắt đầu cộng tác");
        private final JLabel lblRevBadge = Theme.badge("REV 0", Theme.BG_ELEVATED, Theme.TEXT_SECONDARY);
        private final JLabel lblPermBadge = Theme.badge("-", Theme.BG_ELEVATED, Theme.TEXT_SECONDARY);
        private final JLabel lblOnline = new JLabel("● Đang cộng tác: -");
        private final JLabel lblCursors = new JLabel("UDP Cursors: -");

        private final JTextPane editor = new JTextPane();
        private final JTextArea lineNumbers = new JTextArea("1");
        private final JButton btnSnapshot = Theme.primaryButton("Lưu phiên bản");
        private final JButton btnSaveLocal = Theme.secondaryButton("Lưu về máy...");
        private final JButton btnHistory = Theme.secondaryButton("Lịch sử / Diff");
        private final JButton btnShare = Theme.secondaryButton("Phân quyền");

        // Realtime Chat panel (Pub/Sub per document)
        private final JTextPane chatLog = new JTextPane();
        private final JTextField txtChat = Theme.modernTextField("");
        private final JButton btnChatSend = Theme.primaryButton("Gửi");

        private long currentDocId = -1;
        private String currentDocName = "";
        private String currentDocType = "TEXT";
        private String currentPerm = "VIEWER";
        private long serverRevision = 0;
        private String lastSyncedText = "";
        private boolean applyingRemote = false;

        private record CursorInfo(int caret, int line, int col, String colorHex) {}
        private final LinkedHashMap<String, CursorInfo> remoteCursors = new LinkedHashMap<>();
        private final List<Object> cursorHighlights = new ArrayList<>();
        private final javax.swing.Timer highlightTimer;

        public CollabEditorPanel(Frame owner, WsClient ws, UdpPresenceClient udp, String username, boolean isAdmin) {
            this.owner = owner;
            this.ws = ws;
            this.udp = udp;
            this.username = username;
            this.isAdmin = isAdmin;
            this.clientId = username + "-" + UUID.randomUUID().toString().substring(0, 6);

            highlightTimer = new javax.swing.Timer(120, e -> applySyntaxHighlight());
            highlightTimer.setRepeats(false);

            setLayout(new BorderLayout());
            setOpaque(false);
            buildUi();
            wireEditorEvents();
        }

        private void buildUi() {
            JPanel topBar = new JPanel(new BorderLayout(12, 0));
            topBar.setBackground(new Color(17, 25, 40));
            topBar.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                    new EmptyBorder(10, 14, 10, 14)));

            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            left.setOpaque(false);
            lblDocTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
            lblDocTitle.setForeground(Theme.TEXT_PRIMARY);
            left.add(lblDocTitle);
            left.add(lblRevBadge);
            left.add(lblPermBadge);
            topBar.add(left, BorderLayout.WEST);

            JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
            right.setOpaque(false);
            btnSnapshot.setEnabled(false);
            btnSaveLocal.setEnabled(false);
            btnHistory.setEnabled(false);
            btnShare.setEnabled(false);
            btnShare.setVisible(isAdmin);
            right.add(btnSnapshot);
            right.add(btnSaveLocal);
            right.add(btnHistory);
            right.add(btnShare);
            topBar.add(right, BorderLayout.EAST);
            add(topBar, BorderLayout.NORTH);

            editor.setFont(Theme.FONT_MONO);
            editor.setBackground(Theme.BG_APP);
            editor.setForeground(Theme.TEXT_PRIMARY);
            editor.setCaretColor(Color.WHITE);
            editor.setSelectionColor(new Color(37, 99, 235));
            editor.setSelectedTextColor(Color.WHITE);
            editor.setBorder(new EmptyBorder(10, 14, 10, 14));
            editor.setEnabled(false);

            lineNumbers.setFont(Theme.FONT_MONO);
            lineNumbers.setBackground(Theme.BG_SIDEBAR);
            lineNumbers.setForeground(Theme.TEXT_MUTED);
            lineNumbers.setEditable(false);
            lineNumbers.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 0, 1, Theme.BORDER),
                    new EmptyBorder(10, 12, 10, 10)));

            JScrollPane scroll = Theme.darkScrollPane(editor);
            scroll.setRowHeaderView(lineNumbers);

            // Realtime Chat side panel
            JPanel chatPanel = new JPanel(new BorderLayout());
            chatPanel.setPreferredSize(new Dimension(255, 0));
            chatPanel.setBackground(Theme.BG_SIDEBAR);
            chatPanel.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, Theme.BORDER));
            JLabel chatTitle = new JLabel("CHAT NHÓM (PUB/SUB)");
            chatTitle.setFont(new Font("Segoe UI", Font.BOLD, 11));
            chatTitle.setForeground(Theme.TEXT_SECONDARY);
            chatTitle.setOpaque(true);
            chatTitle.setBackground(new Color(17, 25, 40));
            chatTitle.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                    new EmptyBorder(8, 12, 8, 12)));
            chatPanel.add(chatTitle, BorderLayout.NORTH);

            chatLog.setEditable(false);
            chatLog.setBackground(Theme.BG_SIDEBAR);
            chatLog.setForeground(Theme.TEXT_PRIMARY);
            chatLog.setFont(new Font("Segoe UI", Font.PLAIN, 12));
            chatLog.setBorder(new EmptyBorder(8, 10, 8, 10));
            chatPanel.add(Theme.darkScrollPane(chatLog), BorderLayout.CENTER);

            JPanel chatInputRow = new JPanel(new BorderLayout(6, 0));
            chatInputRow.setBackground(new Color(17, 25, 40));
            chatInputRow.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(7, 8, 7, 8)));
            txtChat.setEnabled(false);
            btnChatSend.setEnabled(false);
            btnChatSend.setBorder(new EmptyBorder(5, 12, 5, 12));
            chatInputRow.add(txtChat, BorderLayout.CENTER);
            chatInputRow.add(btnChatSend, BorderLayout.EAST);
            chatPanel.add(chatInputRow, BorderLayout.SOUTH);

            JPanel centerSplit = new JPanel(new BorderLayout());
            centerSplit.setOpaque(false);
            centerSplit.add(scroll, BorderLayout.CENTER);
            centerSplit.add(chatPanel, BorderLayout.EAST);
            add(centerSplit, BorderLayout.CENTER);

            ActionListener sendChat = ev -> {
                String msg = txtChat.getText().trim();
                if (msg.isEmpty() || currentDocId <= 0) return;
                txtChat.setText("");
                ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_CHAT_SEND, "docId", currentDocId, "text", msg));
            };
            txtChat.addActionListener(sendChat);
            btnChatSend.addActionListener(sendChat);

            JPanel statusBar = new JPanel(new BorderLayout(12, 0));
            statusBar.setBackground(new Color(17, 25, 40));
            statusBar.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(6, 14, 6, 14)));
            lblOnline.setFont(new Font("Segoe UI", Font.BOLD, 11));
            lblOnline.setForeground(Theme.SUCCESS);
            lblCursors.setFont(new Font("Consolas", Font.PLAIN, 11));
            lblCursors.setForeground(new Color(196, 181, 253));
            statusBar.add(lblOnline, BorderLayout.WEST);
            statusBar.add(lblCursors, BorderLayout.EAST);
            add(statusBar, BorderLayout.SOUTH);

            btnSnapshot.addActionListener(e -> saveSnapshot());
            btnSaveLocal.addActionListener(e -> {
                if (currentDocId <= 0) return;
                JFileChooser chooser = new JFileChooser();
                chooser.setSelectedFile(new File(currentDocName.isEmpty() ? "document.txt" : currentDocName));
                if (chooser.showSaveDialog(CollabEditorPanel.this) == JFileChooser.APPROVE_OPTION) {
                    try {
                        Files.writeString(chooser.getSelectedFile().toPath(), lastSyncedText, java.nio.charset.StandardCharsets.UTF_8);
                        JOptionPane.showMessageDialog(CollabEditorPanel.this,
                                "Đã lưu về máy tại:\n" + chooser.getSelectedFile().getAbsolutePath());
                    } catch (IOException ex) {
                        JOptionPane.showMessageDialog(CollabEditorPanel.this, "Lỗi lưu file: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            });
            btnHistory.addActionListener(e -> {
                if (currentDocId > 0) {
                    new VersionHistoryDialog(owner, ws, currentDocId, currentDocName, lastSyncedText, isWritable()).setVisible(true);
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
                if (currentDocId <= 0) return;
                int caret = e.getDot();
                if (udp != null) udp.sendCursor(username, currentDocId, caret);
                String t = editor.getText();
                int pos = Math.max(0, Math.min(caret, t.length()));
                int line = 1, lastNl = -1;
                for (int i = 0; i < pos; i++) {
                    if (t.charAt(i) == '\n') { line++; lastNl = i; }
                }
                int col = pos - lastNl;
                try {
                    ws.sendFireAndForget(JsonUtil.obj("type", Protocol.MSG_CURSOR_MOVE,
                            "docId", currentDocId, "caret", caret, "line", line, "col", col));
                } catch (Exception ignored) {}
            });
        }

        private boolean isWritable() { return "OWNER".equals(currentPerm) || "EDITOR".equals(currentPerm); }
        public long getCurrentDocId() { return currentDocId; }

        public void openDocument(long docId) {
            if (currentDocId > 0 && currentDocId != docId) {
                try {
                    ws.sendFireAndForget(JsonUtil.obj("type", Protocol.MSG_UNSUBSCRIBE, "topic", "doc:" + currentDocId));
                } catch (Exception ignored) {}
            }
            remoteCursors.clear();
            updateCursorsLabel();
            new SwingWorker<Map<String, Object>, Void>() {
                @Override
                protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj("type", Protocol.MSG_SUBSCRIBE, "topic", "doc:" + docId), 6000);
                }
                @Override
                protected void done() {
                    try { loadDocState(get()); } catch (Exception ex) {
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
            if (state.containsKey("permission")) currentPerm = JsonUtil.getString(state, "permission", currentPerm);
            serverRevision = JsonUtil.getLong(state, "revision", serverRevision);
            String content = JsonUtil.getString(state, "content", "");

            lblDocTitle.setIcon(Theme.fileIcon(currentDocType));
            lblDocTitle.setText(currentDocName);
            lblRevBadge.setText("REV " + serverRevision);
            lblRevBadge.setBackground(new Color(30, 58, 138));
            lblRevBadge.setForeground(new Color(147, 197, 253));
            updatePermissionBadge();

            boolean readOnlyPreview = Boolean.TRUE.equals(state.get("readOnlyPreview"));
            boolean writable = isWritable() && !readOnlyPreview;
            editor.setEnabled(true);
            editor.setEditable(writable);
            btnSnapshot.setEnabled(writable);
            btnSaveLocal.setEnabled(true);
            btnHistory.setEnabled(true);
            btnShare.setEnabled(isAdmin);
            btnShare.setVisible(isAdmin);
            txtChat.setEnabled(true);
            btnChatSend.setEnabled(true);
            if ("WORD".equals(currentDocType)) {
                lblPermBadge.setText("WORD • " + currentPerm);
            }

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
            if (state.containsKey("chatHistory")) {
                chatLog.setText("");
                for (Object co : (List<Object>) state.getOrDefault("chatHistory", List.of())) {
                    Map<String, Object> cm = (Map<String, Object>) co;
                    appendChat(JsonUtil.getString(cm, "username", "?"),
                            JsonUtil.getString(cm, "text", ""),
                            JsonUtil.getString(cm, "time", ""),
                            JsonUtil.getString(cm, "color", "#3B82F6"));
                }
            }
            updatePresence((List<Object>) state.getOrDefault("users", List.of()));
        }

        private void updatePermissionBadge() {
            lblPermBadge.setText(currentPerm);
            switch (currentPerm) {
                case "OWNER" -> { lblPermBadge.setBackground(new Color(6, 78, 59)); lblPermBadge.setForeground(new Color(110, 231, 183)); }
                case "EDITOR" -> { lblPermBadge.setBackground(new Color(30, 58, 138)); lblPermBadge.setForeground(new Color(147, 197, 253)); }
                default -> { lblPermBadge.setBackground(new Color(120, 53, 15)); lblPermBadge.setForeground(new Color(252, 211, 77)); }
            }
        }

        private void onLocalTextChanged() {
            if (applyingRemote || currentDocId <= 0 || !isWritable()) return;
            String newText = editor.getText();
            if (newText.equals(lastSyncedText)) return;
            String normNew = newText.replace("\r\n", "\n");
            String normOld = lastSyncedText.replace("\r\n", "\n");
            List<TextOp> ops = OtTransformer.computeOps(normOld, normNew, clientId);
            lastSyncedText = normNew;
            updateLineNumbers();
            highlightTimer.restart();

            for (TextOp op : ops) {
                long baseRev = serverRevision;
                ws.requestAsync(JsonUtil.obj("type", Protocol.MSG_OT_OP,
                        "docId", currentDocId, "baseRevision", baseRev, "op", op.toMap()))
                        .whenComplete((resp, err) -> SwingUtilities.invokeLater(() -> {
                            if (err != null) return;
                            if (Protocol.MSG_OT_ACK.equals(JsonUtil.getString(resp, "type", ""))) {
                                serverRevision = Math.max(serverRevision, JsonUtil.getLong(resp, "revision", serverRevision));
                                lblRevBadge.setText("REV " + serverRevision);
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
                if (!rb.isEmpty()) lblOnline.setText("● " + rb + " đã Rollback tài liệu về rev " + serverRevision);
            } else if (Protocol.MSG_OT_BROADCAST.equals(type)) {
                List<Object> opsRaw = (List<Object>) msg.getOrDefault("ops", List.of());
                long newRev = JsonUtil.getLong(msg, "revision", serverRevision);
                String curText = lastSyncedText;
                int caret = editor.getCaretPosition();
                for (Object o : opsRaw) {
                    TextOp op = TextOp.fromMap((Map<String, Object>) o);
                    curText = op.apply(curText);
                    if (op.type() == TextOp.OpType.INSERT && op.pos() <= caret) caret += op.text().length();
                    else if (op.type() == TextOp.OpType.DELETE && op.pos() < caret) caret = Math.max(op.pos(), caret - op.length());
                }
                serverRevision = Math.max(serverRevision, newRev);
                lblRevBadge.setText("REV " + serverRevision);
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
            } else if (Protocol.MSG_CHAT_MSG.equals(type)) {
                appendChat(JsonUtil.getString(msg, "username", "?"),
                        JsonUtil.getString(msg, "text", ""),
                        JsonUtil.getString(msg, "time", ""),
                        JsonUtil.getString(msg, "color", "#3B82F6"));
            } else if (Protocol.MSG_CURSOR_MOVE.equals(type)) {
                String u = JsonUtil.getString(msg, "username", "");
                if (!u.isEmpty() && !u.equals(username)) {
                    remoteCursors.put(u, new CursorInfo(
                            JsonUtil.getInt(msg, "caret", 0),
                            JsonUtil.getInt(msg, "line", 1),
                            JsonUtil.getInt(msg, "col", 1),
                            JsonUtil.getString(msg, "color", Protocol.userColor(u))));
                    updateCursorsLabel();
                }
            }
        }

        public void handleUdpCursor(Map<String, Object> msg) {
            if (JsonUtil.getLong(msg, "docId", -1) != currentDocId) return;
            String u = JsonUtil.getString(msg, "username", "");
            if (!u.isEmpty() && !u.equals(username)) {
                int caret = JsonUtil.getInt(msg, "caret", 0);
                int line = 1, lastNl = -1;
                int max = Math.min(caret, lastSyncedText.length());
                for (int i = 0; i < max; i++) if (lastSyncedText.charAt(i) == '\n') { line++; lastNl = i; }
                remoteCursors.put(u, new CursorInfo(caret, line, Math.max(1, max - lastNl), Protocol.userColor(u)));
                updateCursorsLabel();
            }
        }

        private void appendChat(String user, String text, String time, String colorHex) {
            StyledDocument d = chatLog.getStyledDocument();
            try {
                SimpleAttributeSet nameStyle = new SimpleAttributeSet();
                StyleConstants.setForeground(nameStyle, Color.decode(colorHex));
                StyleConstants.setBold(nameStyle, true);
                SimpleAttributeSet timeStyle = new SimpleAttributeSet();
                StyleConstants.setForeground(timeStyle, Theme.TEXT_MUTED);
                StyleConstants.setFontSize(timeStyle, 10);
                SimpleAttributeSet bodyStyle = new SimpleAttributeSet();
                StyleConstants.setForeground(bodyStyle, Theme.TEXT_PRIMARY);
                d.insertString(d.getLength(), user + " ", nameStyle);
                d.insertString(d.getLength(), time + "\n", timeStyle);
                d.insertString(d.getLength(), text + "\n\n", bodyStyle);
                chatLog.setCaretPosition(d.getLength());
            } catch (Exception ignored) {}
        }

        private void updatePresence(List<Object> users) {
            lblOnline.setForeground(Theme.SUCCESS);
            lblOnline.setText("● Đang cộng tác (" + users.size() + "): "
                    + String.join(", ", users.stream().map(String::valueOf).toList()));
        }

        private void updateCursorsLabel() {
            Highlighter hl = editor.getHighlighter();
            for (Object tag : cursorHighlights) hl.removeHighlight(tag);
            cursorHighlights.clear();

            if (remoteCursors.isEmpty()) { lblCursors.setText("Con trỏ: -"); return; }
            StringBuilder html = new StringBuilder("<html>");
            int len = editor.getDocument().getLength();
            for (Map.Entry<String, CursorInfo> e : remoteCursors.entrySet()) {
                CursorInfo ci = e.getValue();
                html.append("<span style='color:").append(ci.colorHex()).append("'>●</span> ")
                    .append(e.getKey()).append(" D").append(ci.line()).append(":").append(ci.col()).append("&nbsp;&nbsp;");
                try {
                    Color base = Color.decode(ci.colorHex());
                    Color tint = new Color(base.getRed(), base.getGreen(), base.getBlue(), 70);
                    int p = Math.max(0, Math.min(ci.caret(), Math.max(0, len - 1)));
                    int end = Math.min(len, p + 1);
                    if (end > p) {
                        cursorHighlights.add(hl.addHighlight(p, end, new DefaultHighlighter.DefaultHighlightPainter(tint)));
                    }
                } catch (Exception ignored) {}
            }
            html.append("</html>");
            lblCursors.setText(html.toString());
        }

        private void updateLineNumbers() {
            int lines = 1;
            for (int i = 0; i < lastSyncedText.length(); i++) if (lastSyncedText.charAt(i) == '\n') lines++;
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
            try { text = doc.getText(0, doc.getLength()); } catch (BadLocationException e) { return; }

            SimpleAttributeSet normal = new SimpleAttributeSet();
            StyleConstants.setForeground(normal, Theme.TEXT_PRIMARY);
            SimpleAttributeSet kw = new SimpleAttributeSet();
            StyleConstants.setForeground(kw, new Color(96, 165, 250));
            StyleConstants.setBold(kw, true);
            SimpleAttributeSet str = new SimpleAttributeSet();
            StyleConstants.setForeground(str, new Color(52, 211, 153));
            SimpleAttributeSet comment = new SimpleAttributeSet();
            StyleConstants.setForeground(comment, new Color(100, 116, 139));
            StyleConstants.setItalic(comment, true);
            SimpleAttributeSet num = new SimpleAttributeSet();
            StyleConstants.setForeground(num, new Color(251, 191, 36));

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
                @Override @SuppressWarnings("unchecked")
                protected void done() {
                    try {
                        Map<String, Object> v = (Map<String, Object>) get().get("version");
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

    // ===== WhiteboardPanel.java (Dot-Grid Collaborative Studio) =====
    public static class WhiteboardPanel extends JPanel {
        private final Frame owner;
        private final WsClient ws;
        private final JLabel lblTitle = new JLabel("Chọn file bảng trắng (.wb) ở mục Quản lý File");
        private final JLabel lblPerm = Theme.badge("-", Theme.BG_ELEVATED, Theme.TEXT_SECONDARY);
        private final JLabel lblOnline = new JLabel("● Đang cộng tác: -");
        private final DrawCanvas canvas = new DrawCanvas();
        private final JSpinner spnWidth = new JSpinner(new SpinnerNumberModel(3, 1, 16, 1));
        private final JButton btnClear = Theme.dangerButton("Xóa hết");
        private final JButton btnShare = Theme.secondaryButton("Phân quyền");
        private final boolean isAdmin;

        private long currentDocId = -1;
        private String currentDocName = "";
        private String currentPerm = "VIEWER";
        private String activeTool = "PEN";
        private Color activeColor = new Color(29, 78, 216);
        private final List<Map<String, Object>> elements = new ArrayList<>();
        private final List<JButton> toolBtns = new ArrayList<>();

        public WhiteboardPanel(Frame owner, WsClient ws, boolean isAdmin) {
            this.owner = owner;
            this.ws = ws;
            this.isAdmin = isAdmin;
            setLayout(new BorderLayout());
            setOpaque(false);
            buildUi();
        }

        private void buildUi() {
            JPanel top = new JPanel(new BorderLayout(8, 0));
            top.setBackground(new Color(17, 25, 40));
            top.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                    new EmptyBorder(10, 14, 10, 14)));

            JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            titleRow.setOpaque(false);
            lblTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
            lblTitle.setForeground(Theme.TEXT_PRIMARY);
            titleRow.add(lblTitle);
            titleRow.add(lblPerm);
            top.add(titleRow, BorderLayout.WEST);

            JPanel tools = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
            tools.setOpaque(false);
            for (String tool : List.of("PEN", "LINE", "RECT", "OVAL", "TEXT")) {
                JButton tb = Theme.secondaryButton(tool);
                tb.setFont(new Font("Segoe UI", Font.BOLD, 11));
                tb.setBorder(new EmptyBorder(5, 10, 5, 10));
                tb.putClientProperty("toolName", tool);
                tb.addActionListener(e -> {
                    activeTool = tool;
                    highlightActiveTool();
                });
                toolBtns.add(tb);
                tools.add(tb);
            }
            highlightActiveTool();

            for (Color c : List.of(new Color(29, 78, 216), new Color(5, 150, 105),
                    new Color(220, 38, 38), new Color(217, 119, 6), new Color(15, 23, 42))) {
                JButton sw = new JButton() {
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        g2.setColor(c);
                        g2.fillOval(2, 2, getWidth() - 5, getHeight() - 5);
                        if (activeColor.equals(c)) {
                            g2.setColor(Color.WHITE);
                            g2.setStroke(new BasicStroke(2f));
                            g2.drawOval(1, 1, getWidth() - 3, getHeight() - 3);
                        }
                        g2.dispose();
                    }
                };
                sw.setPreferredSize(new Dimension(24, 24));
                sw.setOpaque(false); sw.setContentAreaFilled(false); sw.setBorderPainted(false);
                sw.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                sw.addActionListener(e -> { activeColor = c; tools.repaint(); });
                tools.add(sw);
            }

            JLabel wLbl = new JLabel("Nét:");
            wLbl.setForeground(Theme.TEXT_SECONDARY);
            wLbl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
            tools.add(wLbl);
            spnWidth.setPreferredSize(new Dimension(48, 26));
            tools.add(spnWidth);
            btnClear.setBorder(new EmptyBorder(5, 10, 5, 10));
            btnShare.setBorder(new EmptyBorder(5, 10, 5, 10));
            btnShare.setVisible(isAdmin);
            tools.add(btnClear);
            tools.add(btnShare);
            top.add(tools, BorderLayout.EAST);
            add(top, BorderLayout.NORTH);

            JPanel canvasWrap = new JPanel(new BorderLayout());
            canvasWrap.setBackground(Theme.BG_APP);
            canvasWrap.setBorder(new EmptyBorder(12, 12, 12, 12));
            canvas.setBackground(new Color(248, 250, 252));
            JScrollPane sp = Theme.darkScrollPane(canvas);
            sp.setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1));
            canvasWrap.add(sp, BorderLayout.CENTER);
            add(canvasWrap, BorderLayout.CENTER);

            JPanel status = new JPanel(new BorderLayout());
            status.setBackground(new Color(17, 25, 40));
            status.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(6, 14, 6, 14)));
            lblOnline.setFont(new Font("Segoe UI", Font.BOLD, 11));
            lblOnline.setForeground(Theme.SUCCESS);
            status.add(lblOnline, BorderLayout.WEST);
            add(status, BorderLayout.SOUTH);

            btnClear.addActionListener(e -> clearAll());
            btnShare.addActionListener(e -> {
                if (currentDocId > 0) new SharePermissionDialog(owner, ws, currentDocId, currentDocName).setVisible(true);
            });
        }

        private void highlightActiveTool() {
            for (JButton b : toolBtns) {
                boolean active = activeTool.equals(b.getClientProperty("toolName"));
                b.setBackground(active ? Theme.ACCENT : Theme.BG_ELEVATED);
                b.setForeground(active ? Color.WHITE : Theme.TEXT_SECONDARY);
                b.repaint();
            }
        }

        private boolean isWritable() { return "OWNER".equals(currentPerm) || "EDITOR".equals(currentPerm); }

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
                    try { loadState(get()); } catch (Exception ex) {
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
            lblTitle.setIcon(Theme.fileIcon("WHITEBOARD"));
            lblTitle.setText("Bảng trắng: " + currentDocName);
            lblPerm.setText(currentPerm);
            if ("OWNER".equals(currentPerm)) { lblPerm.setBackground(new Color(6, 78, 59)); lblPerm.setForeground(new Color(110, 231, 183)); }
            else if ("EDITOR".equals(currentPerm)) { lblPerm.setBackground(new Color(30, 58, 138)); lblPerm.setForeground(new Color(147, 197, 253)); }
            else { lblPerm.setBackground(new Color(120, 53, 15)); lblPerm.setForeground(new Color(252, 211, 77)); }

            btnClear.setEnabled(isWritable());
            btnShare.setEnabled(isAdmin);
            btnShare.setVisible(isAdmin);
            elements.clear();
            for (Object o : (List<Object>) state.getOrDefault("elements", List.of())) elements.add((Map<String, Object>) o);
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
                    String uuid = JsonUtil.getString(el, "elementUuid", "");
                    if (JsonUtil.getBoolean(el, "deleted", false)) {
                        elements.removeIf(e -> uuid.equals(JsonUtil.getString(e, "elementUuid", "")));
                    } else {
                        elements.removeIf(e -> uuid.equals(JsonUtil.getString(e, "elementUuid", "")));
                        elements.add(el);
                    }
                    canvas.repaint();
                }
            } else if (Protocol.MSG_WB_CLEAR.equals(type)) {
                elements.clear(); canvas.repaint();
            }
        }

        private void updatePresence(List<Object> users) {
            lblOnline.setText("● Đang cộng tác (" + users.size() + "): "
                    + String.join(", ", users.stream().map(String::valueOf).toList()));
        }

        private void clearAll() {
            if (currentDocId <= 0 || !isWritable()) return;
            if (JOptionPane.showConfirmDialog(this, "Xóa toàn bộ hình vẽ trên bảng trắng?",
                    "Xác nhận", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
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

        private static String toHex(Color c) { return String.format("#%02X%02X%02X", c.getRed(), c.getGreen(), c.getBlue()); }
        private static Color fromHex(String hex) { try { return Color.decode(hex); } catch (Exception e) { return Theme.ACCENT; } }

        private final class DrawCanvas extends JPanel {
            private int startX, startY, curX, curY;
            private boolean dragging;
            private final List<List<Integer>> penPoints = new ArrayList<>();

            DrawCanvas() {
                setPreferredSize(new Dimension(1200, 680));
                setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
                MouseAdapter adapter = new MouseAdapter() {
                    @Override public void mousePressed(MouseEvent e) {
                        if (currentDocId <= 0 || !isWritable()) return;
                        startX = curX = e.getX(); startY = curY = e.getY();
                        if ("TEXT".equals(activeTool)) {
                            String text = JOptionPane.showInputDialog(WhiteboardPanel.this, "Nhập nội dung chữ:");
                            if (text != null && !text.isBlank()) {
                                sendElement(JsonUtil.obj(
                                        "elementUuid", UUID.randomUUID().toString(),
                                        "shapeType", "TEXT",
                                        "geometryJson", JsonUtil.stringify(JsonUtil.obj("x1", startX, "y1", startY, "text", text)),
                                        "strokeColor", toHex(activeColor),
                                        "strokeWidth", ((Number) spnWidth.getValue()).intValue(),
                                        "deleted", false));
                            }
                            return;
                        }
                        dragging = true;
                        penPoints.clear();
                        penPoints.add(List.of(startX, startY));
                    }
                    @Override public void mouseDragged(MouseEvent e) {
                        if (!dragging) return;
                        curX = e.getX(); curY = e.getY();
                        if ("PEN".equals(activeTool)) penPoints.add(List.of(curX, curY));
                        repaint();
                    }
                    @Override public void mouseReleased(MouseEvent e) {
                        if (!dragging) return;
                        dragging = false;
                        curX = e.getX(); curY = e.getY();
                        String geoJson = "PEN".equals(activeTool)
                                ? JsonUtil.stringify(JsonUtil.obj("pts", new ArrayList<>(penPoints)))
                                : JsonUtil.stringify(JsonUtil.obj("x1", startX, "y1", startY, "x2", curX, "y2", curY));
                        sendElement(JsonUtil.obj(
                                "elementUuid", UUID.randomUUID().toString(),
                                "shapeType", activeTool,
                                "geometryJson", geoJson,
                                "strokeColor", toHex(activeColor),
                                "strokeWidth", ((Number) spnWidth.getValue()).intValue(),
                                "deleted", false));
                        penPoints.clear();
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
                // Crisp Excalidraw-style dot grid
                g2.setColor(new Color(203, 213, 225));
                for (int x = 20; x < getWidth(); x += 24) {
                    for (int y = 20; y < getHeight(); y += 24) {
                        g2.fillOval(x, y, 2, 2);
                    }
                }
                for (Map<String, Object> el : elements) drawElement(g2, el);
                if (dragging) {
                    g2.setColor(activeColor);
                    g2.setStroke(new BasicStroke(((Number) spnWidth.getValue()).intValue(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    switch (activeTool) {
                        case "PEN" -> drawPolyline(g2, penPoints);
                        case "LINE" -> g2.drawLine(startX, startY, curX, curY);
                        case "RECT" -> g2.drawRoundRect(Math.min(startX, curX), Math.min(startY, curY),
                                Math.abs(curX - startX), Math.abs(curY - startY), 8, 8);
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
                            if (p.size() >= 2) pts.add(List.of(((Number) p.get(0)).intValue(), ((Number) p.get(1)).intValue()));
                        }
                        drawPolyline(g2, pts);
                    }
                    case "LINE" -> g2.drawLine(JsonUtil.getInt(geo, "x1", 0), JsonUtil.getInt(geo, "y1", 0),
                            JsonUtil.getInt(geo, "x2", 0), JsonUtil.getInt(geo, "y2", 0));
                    case "RECT" -> {
                        int x1 = JsonUtil.getInt(geo, "x1", 0), y1 = JsonUtil.getInt(geo, "y1", 0);
                        int x2 = JsonUtil.getInt(geo, "x2", 0), y2 = JsonUtil.getInt(geo, "y2", 0);
                        g2.drawRoundRect(Math.min(x1, x2), Math.min(y1, y2), Math.abs(x2 - x1), Math.abs(y2 - y1), 8, 8);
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

    // ===== VersionHistoryDialog.java (Dark Theme Diff Viewer) =====
    public static class VersionHistoryDialog extends JDialog {
        private final WsClient ws;
        private final long docId;
        private final String currentContent;
        private final boolean canWrite;
        private final DefaultTableModel model;
        private final JTable table;
        private final JTextPane diffPane = new JTextPane();
        private final List<Map<String, Object>> versions = new ArrayList<>();
        private final JButton btnRollback = Theme.primaryButton("Khôi phục phiên bản này");

        public VersionHistoryDialog(Frame owner, WsClient ws, long docId, String docName,
                                    String currentContent, boolean canWrite) {
            super(owner, "Lịch sử phiên bản & Diff — " + docName, true);
            this.ws = ws; this.docId = docId;
            this.currentContent = currentContent == null ? "" : currentContent;
            this.canWrite = canWrite;
            setSize(960, 580);
            setLocationRelativeTo(owner);

            model = new DefaultTableModel(new String[]{"Ver", "Rev", "Tác giả", "Ghi chú", "Thời gian", "Kích thước"}, 0) {
                @Override public boolean isCellEditable(int r, int c) { return false; }
            };
            table = new JTable(model);
            table.setRowHeight(28);
            table.setBackground(Theme.BG_SURFACE);
            table.setForeground(Theme.TEXT_PRIMARY);
            table.setSelectionBackground(Theme.BG_SELECT);
            table.setSelectionForeground(Color.WHITE);
            table.setShowGrid(false);
            table.setIntercellSpacing(new Dimension(0, 0));
            table.setFillsViewportHeight(true);
            table.getTableHeader().setPreferredSize(new Dimension(0, 32));
            table.getTableHeader().setDefaultRenderer(new DefaultTableCellRenderer() {
                @Override public Component getTableCellRendererComponent(JTable tbl, Object val, boolean sel, boolean foc, int row, int col) {
                    JLabel l = new JLabel(val == null ? "" : val.toString().toUpperCase());
                    l.setFont(new Font("Segoe UI", Font.BOLD, 10));
                    l.setForeground(Theme.TEXT_SECONDARY);
                    l.setBackground(new Color(17, 25, 40));
                    l.setOpaque(true);
                    l.setBorder(BorderFactory.createCompoundBorder(
                            BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                            new EmptyBorder(0, 10, 0, 8)));
                    return l;
                }
            });
            table.getColumnModel().getColumn(0).setPreferredWidth(50);
            table.getColumnModel().getColumn(1).setPreferredWidth(50);
            table.getColumnModel().getColumn(2).setPreferredWidth(85);
            table.getColumnModel().getColumn(3).setPreferredWidth(230);

            diffPane.setEditable(false);
            diffPane.setFont(Theme.FONT_MONO);
            diffPane.setBackground(Theme.BG_APP);
            diffPane.setForeground(Theme.TEXT_PRIMARY);
            diffPane.setBorder(new EmptyBorder(8, 12, 8, 12));

            JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    Theme.darkScrollPane(table), Theme.darkScrollPane(diffPane));
            split.setDividerLocation(450);
            split.setDividerSize(6);
            split.setBorder(null);

            JPanel bottom = new JPanel(new BorderLayout());
            bottom.setBackground(Theme.BG_SIDEBAR);
            bottom.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.BORDER),
                    new EmptyBorder(10, 14, 10, 14)));
            JLabel legend = new JLabel("Đỏ (-): chỉ có ở bản cũ   •   Xanh (+): thay đổi ở bản hiện tại");
            legend.setFont(Theme.FONT_SMALL_12);
            legend.setForeground(Theme.TEXT_SECONDARY);
            bottom.add(legend, BorderLayout.WEST);

            JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            btns.setOpaque(false);
            btnRollback.setEnabled(false);
            JButton btnClose = Theme.secondaryButton("Đóng");
            btns.add(btnClose); btns.add(btnRollback);
            bottom.add(btns, BorderLayout.EAST);

            JPanel root = new JPanel(new BorderLayout());
            root.setBackground(Theme.BG_APP);
            root.add(split, BorderLayout.CENTER);
            root.add(bottom, BorderLayout.SOUTH);
            setContentPane(root);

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
                @Override protected List<Map<String, Object>> doInBackground() throws Exception {
                    Map<String, Object> resp = ws.request(JsonUtil.obj("type", Protocol.MSG_VER_LIST, "docId", docId), 6000);
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Object o : (List<Object>) resp.getOrDefault("versions", List.of())) out.add((Map<String, Object>) o);
                    return out;
                }
                @Override protected void done() {
                    try {
                        versions.clear(); versions.addAll(get()); model.setRowCount(0);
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
            if (row < 0 || row >= versions.size()) { btnRollback.setEnabled(false); return; }
            btnRollback.setEnabled(canWrite);
            long verId = JsonUtil.getLong(versions.get(row), "versionId", 0);
            new SwingWorker<String, Void>() {
                @Override protected String doInBackground() throws Exception {
                    return JsonUtil.getString(ws.request(JsonUtil.obj("type", Protocol.MSG_VER_GET, "versionId", verId), 6000), "content", "");
                }
                @Override protected void done() {
                    try { renderDiff(get(), currentContent); }
                    catch (Exception ex) { diffPane.setText("Lỗi tải nội dung: " + ex.getMessage()); }
                }
            }.execute();
        }

        private void renderDiff(String oldText, String newText) {
            StyledDocument doc = diffPane.getStyledDocument();
            try {
                doc.remove(0, doc.getLength());
                Style eq = doc.addStyle("eq", null);
                StyleConstants.setForeground(eq, Theme.TEXT_SECONDARY);
                Style add = doc.addStyle("add", null);
                StyleConstants.setForeground(add, new Color(110, 231, 183));
                StyleConstants.setBackground(add, new Color(6, 78, 59));
                Style rem = doc.addStyle("rem", null);
                StyleConstants.setForeground(rem, new Color(252, 165, 165));
                StyleConstants.setBackground(rem, new Color(127, 29, 29));
                for (TextDiff.DiffLine dl : TextDiff.diffLines(oldText, newText)) {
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
            if (JOptionPane.showConfirmDialog(this,
                    "Khôi phục tài liệu về phiên bản v" + verNum + "?\n(Hệ thống tạo snapshot mới nên không mất lịch sử cũ.)",
                    "Xác nhận Rollback", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            new SwingWorker<Void, Void>() {
                @Override protected Void doInBackground() throws Exception {
                    ws.request(JsonUtil.obj("type", Protocol.MSG_VER_ROLLBACK, "docId", docId, "versionId", verId), 6000);
                    return null;
                }
                @Override protected void done() {
                    try {
                        get();
                        JOptionPane.showMessageDialog(VersionHistoryDialog.this,
                                "Đã khôi phục về v" + verNum + " và đồng bộ cho toàn bộ thành viên!");
                        dispose();
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(VersionHistoryDialog.this,
                                "Rollback thất bại: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        }
    }

    // ===== SharePermissionDialog.java (Dark Theme, Non-Clipping BorderLayout) =====
    public static class SharePermissionDialog extends JDialog {
        private final WsClient ws;
        private final long docId;
        private final DefaultTableModel model;
        private final JComboBox<String> cmbUser = new JComboBox<>();
        private final JComboBox<String> cmbPerm = new JComboBox<>(new String[]{"VIEWER", "EDITOR", "OWNER"});
        private final JButton btnSave = Theme.primaryButton("Cập nhật quyền");
        private final List<Map<String, Object>> allUsers = new ArrayList<>();

        public SharePermissionDialog(Frame owner, WsClient ws, long docId, String docName) {
            super(owner, "Phân quyền RBAC — " + docName, true);
            this.ws = ws; this.docId = docId;
            setSize(700, 460);
            setMinimumSize(new Dimension(640, 400));
            setLocationRelativeTo(owner);

            model = new DefaultTableModel(new String[]{"Tài khoản", "Họ tên", "Quyền hiện tại"}, 0) {
                @Override public boolean isCellEditable(int r, int c) { return false; }
            };
            JTable table = new JTable(model);
            table.setRowHeight(30);
            table.setBackground(Theme.BG_SURFACE);
            table.setForeground(Theme.TEXT_PRIMARY);
            table.setSelectionBackground(Theme.BG_SELECT);
            table.setSelectionForeground(Color.WHITE);
            table.setShowGrid(false);
            table.setIntercellSpacing(new Dimension(0, 0));
            table.setFillsViewportHeight(true);
            table.getTableHeader().setPreferredSize(new Dimension(0, 32));
            table.getTableHeader().setDefaultRenderer(new DefaultTableCellRenderer() {
                @Override public Component getTableCellRendererComponent(JTable tbl, Object val, boolean sel, boolean foc, int row, int col) {
                    JLabel l = new JLabel(val == null ? "" : val.toString().toUpperCase());
                    l.setFont(new Font("Segoe UI", Font.BOLD, 10));
                    l.setForeground(Theme.TEXT_SECONDARY);
                    l.setBackground(new Color(17, 25, 40));
                    l.setOpaque(true);
                    l.setBorder(BorderFactory.createCompoundBorder(
                            BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                            new EmptyBorder(0, 10, 0, 8)));
                    return l;
                }
            });
            table.getColumnModel().getColumn(0).setCellRenderer(new BoldTextRenderer());
            table.getColumnModel().getColumn(1).setCellRenderer(new NormalTextRenderer());
            table.getColumnModel().getColumn(2).setCellRenderer(new PermPillRenderer());

            Theme.RoundedPanel tableCard = new Theme.RoundedPanel(10, Theme.BG_SURFACE, Theme.BORDER);
            tableCard.setLayout(new BorderLayout());
            tableCard.add(Theme.darkScrollPane(table), BorderLayout.CENTER);

            Theme.RoundedPanel controls = new Theme.RoundedPanel(10, Theme.BG_SIDEBAR, Theme.BORDER);
            controls.setLayout(new BorderLayout(10, 0));
            controls.setBorder(new EmptyBorder(12, 14, 12, 14));

            JPanel fields = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            fields.setOpaque(false);
            cmbUser.setPreferredSize(new Dimension(200, 32));
            cmbPerm.setPreferredSize(new Dimension(115, 32));
            cmbUser.setBackground(Theme.BG_ELEVATED);
            cmbUser.setForeground(Theme.TEXT_PRIMARY);
            cmbPerm.setBackground(Theme.BG_ELEVATED);
            cmbPerm.setForeground(Theme.TEXT_PRIMARY);
            JLabel l1 = new JLabel("Thành viên:"); l1.setForeground(Theme.TEXT_SECONDARY);
            JLabel l2 = new JLabel("Quyền:"); l2.setForeground(Theme.TEXT_SECONDARY);
            fields.add(l1); fields.add(cmbUser); fields.add(l2); fields.add(cmbPerm);

            JPanel btnWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 2));
            btnWrap.setOpaque(false);
            btnSave.setPreferredSize(new Dimension(145, 34));
            btnWrap.add(btnSave);

            controls.add(fields, BorderLayout.CENTER);
            controls.add(btnWrap, BorderLayout.EAST);

            JPanel root = new JPanel(new BorderLayout(10, 10));
            root.setBackground(Theme.BG_APP);
            root.setBorder(new EmptyBorder(14, 14, 14, 14));
            root.add(tableCard, BorderLayout.CENTER);
            root.add(controls, BorderLayout.SOUTH);
            setContentPane(root);

            btnSave.addActionListener(e -> savePermission());
            loadPermissions();
        }

        @SuppressWarnings("unchecked")
        private void loadPermissions() {
            new SwingWorker<Map<String, Object>, Void>() {
                @Override protected Map<String, Object> doInBackground() throws Exception {
                    return ws.request(JsonUtil.obj("type", Protocol.MSG_PERM_LIST, "docId", docId), 6000);
                }
                @Override protected void done() {
                    try {
                        Map<String, Object> resp = get();
                        boolean canShare = JsonUtil.getBoolean(resp, "canShare", false);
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
                        allUsers.clear(); cmbUser.removeAllItems();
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
                @Override protected Void doInBackground() throws Exception {
                    ws.request(JsonUtil.obj("type", Protocol.MSG_PERM_SET,
                            "docId", docId, "userId", targetUserId, "permCode", permCode), 6000);
                    return null;
                }
                @Override protected void done() {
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
