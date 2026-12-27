package com.collabcommander.client;

import com.collabcommander.client.MainCommanderFrame.Theme;
import com.collabcommander.client.NetworkClients.LanDiscoveryClient;
import com.collabcommander.client.NetworkClients.WsClient;
import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Protocol;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.RoundRectangle2D;
import java.util.Map;

/**
 * Modern split-panel Login & Register screen (Midnight Slate + Electric Blue).
 * Left side: Brand showcase + live network topology graphic.
 * Right side: Clean auth card with LAN Multicast discovery and demo chips.
 */
public class LoginFrame extends JFrame {
    private final JTextField txtHost = Theme.modernTextField("127.0.0.1");
    private final JTextField txtWsPort = Theme.modernTextField(String.valueOf(Protocol.DEFAULT_WS_PORT));
    private final JTextField txtTcpPort = Theme.modernTextField(String.valueOf(Protocol.DEFAULT_TCP_PORT));
    private final JTextField txtUdpPort = Theme.modernTextField(String.valueOf(Protocol.DEFAULT_UDP_PORT));

    private final JTextField txtUsername = Theme.modernTextField("alice");
    private final JPasswordField txtPassword = Theme.modernPasswordField("alice123");
    private final JTextField txtEmail = Theme.modernTextField("");
    private final JTextField txtFullName = Theme.modernTextField("");

    private final JLabel lblStatus = new JLabel("Sẵn sàng kết nối tới CollabCommander Server.");
    private final JLabel lblDiscDot = new JLabel("●");
    private final JButton btnLogin = Theme.primaryButton("Đăng nhập");
    private final JButton btnDiscover = Theme.secondaryButton("Tìm Server LAN (Multicast)");
    private JButton btnToggleMode;
    private JLabel lblFormTitle;
    private JLabel lblFormSub;
    private JPanel registerFields;
    private boolean registerMode = false;

    private final java.util.List<JButton> demoChips = new java.util.ArrayList<>();

    public LoginFrame() {
        super("CollabCommander — Đăng nhập (CMP180)");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(900, 620);
        setMinimumSize(new Dimension(840, 580));
        setLocationRelativeTo(null);
        setResizable(false);
        buildUi();
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.BG_APP);

        root.add(buildBrandPanel(), BorderLayout.WEST);
        root.add(buildFormPanel(), BorderLayout.CENTER);
        setContentPane(root);

        // Events
        btnDiscover.addActionListener(e -> runLanDiscovery());
        btnToggleMode.addActionListener(e -> toggleMode());
        btnLogin.addActionListener(e -> doAuth());
        txtPassword.addActionListener(e -> doAuth());
        getRootPane().setDefaultButton(btnLogin);
        highlightActiveDemoChip("alice");
    }

    private JPanel buildBrandPanel() {
        JPanel brand = new JPanel(new BorderLayout(0, 16)) {
            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

                // Smooth midnight gradient
                GradientPaint gp = new GradientPaint(
                        0, 0, new Color(15, 23, 42),
                        getWidth(), getHeight(), new Color(17, 34, 72));
                g2.setPaint(gp);
                g2.fillRect(0, 0, getWidth(), getHeight());

                // Subtle radial blue glow
                g2.setPaint(new RadialGradientPaint(
                        getWidth() * 0.25f, getHeight() * 0.22f, 240f,
                        new float[]{0f, 1f},
                        new Color[]{new Color(59, 130, 246, 55), new Color(59, 130, 246, 0)}));
                g2.fillRect(0, 0, getWidth(), getHeight());

                // Subtle hairline right border
                g2.setColor(Theme.BORDER);
                g2.drawLine(getWidth() - 1, 0, getWidth() - 1, getHeight());
                g2.dispose();
            }
        };
        brand.setPreferredSize(new Dimension(350, 620));
        brand.setBorder(new EmptyBorder(32, 30, 26, 30));

        // Top logo + brand title
        JPanel top = new JPanel();
        top.setOpaque(false);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));

        JPanel logoRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        logoRow.setOpaque(false);
        logoRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel logoIcon = new JLabel(Theme.appLogoIcon(42));
        JPanel nameCol = new JPanel();
        nameCol.setOpaque(false);
        nameCol.setLayout(new BoxLayout(nameCol, BoxLayout.Y_AXIS));
        JLabel appName = new JLabel("CollabCommander");
        appName.setFont(new Font("Segoe UI", Font.BOLD, 21));
        appName.setForeground(Theme.TEXT_PRIMARY);
        JLabel appTag = new JLabel("CMP180  •  LẬP TRÌNH MẠNG JAVA");
        appTag.setFont(new Font("Segoe UI", Font.BOLD, 10));
        appTag.setForeground(new Color(96, 165, 250));
        nameCol.add(appName);
        nameCol.add(appTag);
        logoRow.add(logoIcon);
        logoRow.add(nameCol);

        top.add(logoRow);
        top.add(Box.createVerticalStrut(20));

        JLabel headline = new JLabel("<html><div style='line-height:1.35;'>Quản lý file 2 khung &amp;<br/>cộng tác thời gian thực</div></html>");
        headline.setFont(new Font("Segoe UI", Font.BOLD, 20));
        headline.setForeground(Color.WHITE);
        headline.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(headline);
        top.add(Box.createVerticalStrut(8));

        JLabel desc = new JLabel("<html><div style='color:#94A3B8;line-height:1.45;'>Đồng bộ file TCP tốc độ cao, soạn thảo chung OT, bảng trắng trực tiếp và CSDL SQL Server chuẩn 3NF.</div></html>");
        desc.setFont(Theme.FONT_UI);
        desc.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(desc);

        brand.add(top, BorderLayout.NORTH);

        // Middle custom vector topology graphic
        JPanel graphic = new JPanel() {
            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                int cx = w / 2, cy = h / 2;

                // Connecting lines
                g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND,
                        1f, new float[]{4f, 4f}, 0f));
                g2.setColor(new Color(96, 165, 250, 120));
                int[][] nodes = {
                        {cx - 95, cy - 38},
                        {cx + 95, cy - 38},
                        {cx - 75, cy + 44},
                        {cx + 75, cy + 44}
                };
                for (int[] n : nodes) {
                    g2.draw(new Line2D.Double(cx, cy, n[0], n[1]));
                }

                // Central Server ring
                g2.setStroke(new BasicStroke(1.2f));
                g2.setColor(new Color(59, 130, 246, 70));
                g2.draw(new Ellipse2D.Double(cx - 46, cy - 46, 92, 92));
                g2.setColor(new Color(30, 58, 138, 200));
                g2.fill(new Ellipse2D.Double(cx - 32, cy - 32, 64, 64));
                g2.setColor(new Color(96, 165, 250));
                g2.setStroke(new BasicStroke(2f));
                g2.draw(new Ellipse2D.Double(cx - 32, cy - 32, 64, 64));
                g2.setFont(new Font("Segoe UI", Font.BOLD, 10));
                g2.setColor(Color.WHITE);
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString("SERVER", cx - fm.stringWidth("SERVER") / 2, cy + 4);

                // Satellite nodes
                String[] labels = {"WS", "TCP", "UDP", "MC"};
                Color[] colors = {
                        Theme.SUCCESS,
                        new Color(249, 115, 22),
                        Theme.PURPLE,
                        new Color(236, 72, 153)
                };
                for (int i = 0; i < nodes.length; i++) {
                    int nx = nodes[i][0], ny = nodes[i][1];
                    g2.setColor(new Color(15, 23, 42));
                    g2.fill(new RoundRectangle2D.Double(nx - 24, ny - 14, 48, 28, 12, 12));
                    g2.setColor(colors[i]);
                    g2.setStroke(new BasicStroke(1.6f));
                    g2.draw(new RoundRectangle2D.Double(nx - 24, ny - 14, 48, 28, 12, 12));
                    g2.setFont(new Font("Segoe UI", Font.BOLD, 10));
                    fm = g2.getFontMetrics();
                    g2.drawString(labels[i], nx - fm.stringWidth(labels[i]) / 2, ny + 4);
                }
                g2.dispose();
            }
        };
        graphic.setOpaque(false);
        graphic.setPreferredSize(new Dimension(290, 140));
        brand.add(graphic, BorderLayout.CENTER);

        // Bottom feature checklist
        JPanel feats = new JPanel();
        feats.setOpaque(false);
        feats.setLayout(new BoxLayout(feats, BoxLayout.Y_AXIS));
        feats.add(featureRow(Theme.SUCCESS, "WebSocket RFC 6455 + Pub/Sub + OT"));
        feats.add(Box.createVerticalStrut(7));
        feats.add(featureRow(new Color(249, 115, 22), "TCP Chunk 64KB + Kiểm tra SHA-256"));
        feats.add(Box.createVerticalStrut(7));
        feats.add(featureRow(Theme.PURPLE, "UDP Cursor Presence & Multicast LAN"));
        feats.add(Box.createVerticalStrut(7));
        feats.add(featureRow(Theme.ACCENT, "PBKDF2 Auth • RBAC • SQL Server 3NF"));
        brand.add(feats, BorderLayout.SOUTH);

        return brand;
    }

    private JPanel featureRow(Color dotColor, String text) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel dot = new JLabel("●");
        dot.setFont(new Font("Segoe UI", Font.PLAIN, 10));
        dot.setForeground(dotColor);
        JLabel lbl = new JLabel(text);
        lbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        lbl.setForeground(new Color(203, 213, 225));
        row.add(dot);
        row.add(lbl);
        return row;
    }

    private JPanel buildFormPanel() {
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(Theme.BG_APP);
        wrap.setBorder(new EmptyBorder(26, 36, 22, 36));

        JPanel form = new JPanel();
        form.setOpaque(false);
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));

        lblFormTitle = new JLabel("Đăng nhập hệ thống");
        lblFormTitle.setFont(new Font("Segoe UI", Font.BOLD, 22));
        lblFormTitle.setForeground(Theme.TEXT_PRIMARY);
        lblFormTitle.setAlignmentX(Component.LEFT_ALIGNMENT);

        lblFormSub = new JLabel("Kết nối tới CollabCommander Server để bắt đầu làm việc.");
        lblFormSub.setFont(Theme.FONT_SMALL_12);
        lblFormSub.setForeground(Theme.TEXT_SECONDARY);
        lblFormSub.setAlignmentX(Component.LEFT_ALIGNMENT);

        form.add(lblFormTitle);
        form.add(Box.createVerticalStrut(4));
        form.add(lblFormSub);
        form.add(Box.createVerticalStrut(18));

        // Server config rounded card
        JPanel srvCard = new Theme.RoundedPanel(12, Theme.BG_SURFACE, Theme.BORDER);
        srvCard.setLayout(new BorderLayout(0, 8));
        srvCard.setBorder(new EmptyBorder(12, 14, 12, 14));
        srvCard.setAlignmentX(Component.LEFT_ALIGNMENT);
        srvCard.setMaximumSize(new Dimension(Integer.MAX_VALUE, 118));

        JPanel srvTop = new JPanel(new BorderLayout());
        srvTop.setOpaque(false);
        JLabel srvLbl = new JLabel("KẾT NỐI MÁY CHỦ");
        srvLbl.setFont(new Font("Segoe UI", Font.BOLD, 10));
        srvLbl.setForeground(Theme.TEXT_SECONDARY);
        btnDiscover.setFont(new Font("Segoe UI", Font.BOLD, 11));
        btnDiscover.setBorder(new EmptyBorder(4, 10, 4, 10));
        srvTop.add(srvLbl, BorderLayout.WEST);
        srvTop.add(btnDiscover, BorderLayout.EAST);

        JPanel srvGrid = new JPanel(new GridLayout(2, 4, 8, 4));
        srvGrid.setOpaque(false);
        srvGrid.add(fieldCaption("Host / IP"));
        srvGrid.add(fieldCaption("WS Port"));
        srvGrid.add(fieldCaption("TCP Port"));
        srvGrid.add(fieldCaption("UDP Port"));
        txtHost.setPreferredSize(new Dimension(140, 32));
        txtWsPort.setPreferredSize(new Dimension(70, 32));
        txtTcpPort.setPreferredSize(new Dimension(70, 32));
        txtUdpPort.setPreferredSize(new Dimension(70, 32));
        srvGrid.add(txtHost);
        srvGrid.add(txtWsPort);
        srvGrid.add(txtTcpPort);
        srvGrid.add(txtUdpPort);

        srvCard.add(srvTop, BorderLayout.NORTH);
        srvCard.add(srvGrid, BorderLayout.CENTER);
        form.add(srvCard);
        form.add(Box.createVerticalStrut(16));

        // Credentials fields
        form.add(fieldRow("Tên đăng nhập", txtUsername));
        form.add(Box.createVerticalStrut(10));
        form.add(fieldRow("Mật khẩu", txtPassword));

        registerFields = new JPanel();
        registerFields.setOpaque(false);
        registerFields.setLayout(new BoxLayout(registerFields, BoxLayout.Y_AXIS));
        registerFields.add(Box.createVerticalStrut(10));
        registerFields.add(fieldRow("Email", txtEmail));
        registerFields.add(Box.createVerticalStrut(10));
        registerFields.add(fieldRow("Họ và tên", txtFullName));
        registerFields.setVisible(false);
        registerFields.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(registerFields);

        form.add(Box.createVerticalStrut(14));

        // Demo account chips
        JPanel demoRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        demoRow.setOpaque(false);
        demoRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        demoRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        JLabel demoLbl = fieldCaption("Tài khoản demo:");
        demoRow.add(demoLbl);
        demoRow.add(demoChip("admin", "admin123"));
        demoRow.add(demoChip("alice", "alice123"));
        demoRow.add(demoChip("bob", "bob123"));
        demoRow.add(demoChip("viewer1", "viewer123"));
        form.add(demoRow);

        form.add(Box.createVerticalStrut(18));

        // Action row
        JPanel actions = new JPanel(new BorderLayout(10, 0));
        actions.setOpaque(false);
        actions.setAlignmentX(Component.LEFT_ALIGNMENT);
        actions.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        btnToggleMode = Theme.ghostButton("Tạo tài khoản mới");
        btnLogin.setPreferredSize(new Dimension(175, 40));
        actions.add(btnToggleMode, BorderLayout.WEST);
        actions.add(btnLogin, BorderLayout.EAST);
        form.add(actions);

        wrap.add(form, BorderLayout.CENTER);

        // Status strip at bottom
        JPanel statusStrip = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        statusStrip.setOpaque(false);
        lblDiscDot.setForeground(Theme.TEXT_MUTED);
        lblDiscDot.setFont(new Font("Segoe UI", Font.PLAIN, 10));
        lblStatus.setFont(Theme.FONT_SMALL_12);
        lblStatus.setForeground(Theme.TEXT_SECONDARY);
        statusStrip.add(lblDiscDot);
        statusStrip.add(lblStatus);
        wrap.add(statusStrip, BorderLayout.SOUTH);

        return wrap;
    }

    private void toggleMode() {
        registerMode = !registerMode;
        registerFields.setVisible(registerMode);
        lblFormTitle.setText(registerMode ? "Tạo tài khoản mới" : "Đăng nhập hệ thống");
        lblFormSub.setText(registerMode
                ? "Đăng ký thành viên mới để tham gia không gian cộng tác."
                : "Kết nối tới CollabCommander Server để bắt đầu làm việc.");
        btnLogin.setText(registerMode ? "Đăng ký & Vào" : "Đăng nhập");
        btnToggleMode.setText(registerMode ? "Quay lại đăng nhập" : "Tạo tài khoản mới");
        setSize(900, registerMode ? 690 : 620);
        revalidate();
        repaint();
    }

    private JButton demoChip(String u, String p) {
        JButton b = Theme.secondaryButton(u);
        b.setFont(new Font("Segoe UI", Font.BOLD, 11));
        b.setBorder(new EmptyBorder(4, 10, 4, 10));
        b.putClientProperty("demoUser", u);
        b.addActionListener(e -> {
            txtUsername.setText(u);
            txtPassword.setText(p);
            highlightActiveDemoChip(u);
        });
        demoChips.add(b);
        return b;
    }

    private void highlightActiveDemoChip(String user) {
        for (JButton b : demoChips) {
            boolean active = user.equals(b.getClientProperty("demoUser"));
            b.setBackground(active ? new Color(30, 58, 138) : Theme.BG_ELEVATED);
            b.setForeground(active ? new Color(191, 219, 254) : Theme.TEXT_SECONDARY);
        }
    }

    private JLabel fieldCaption(String text) {
        JLabel l = new JLabel(text);
        l.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        l.setForeground(Theme.TEXT_SECONDARY);
        return l;
    }

    private JPanel fieldRow(String label, JComponent input) {
        JPanel p = new JPanel(new BorderLayout(0, 5));
        p.setOpaque(false);
        JLabel l = new JLabel(label);
        l.setFont(new Font("Segoe UI", Font.BOLD, 12));
        l.setForeground(Theme.TEXT_PRIMARY);
        p.add(l, BorderLayout.NORTH);
        input.setPreferredSize(new Dimension(400, 38));
        input.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        p.add(input, BorderLayout.CENTER);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 62));
        return p;
    }

    private void setStatus(Color dotColor, Color textColor, String text) {
        lblDiscDot.setForeground(dotColor);
        lblStatus.setForeground(textColor);
        lblStatus.setText(text);
    }

    private void runLanDiscovery() {
        btnDiscover.setEnabled(false);
        setStatus(Theme.ACCENT, Theme.ACCENT_LIGHT, "Đang lắng nghe Multicast 239.255.10.10:9888 (tối đa 4s)...");
        new SwingWorker<LanDiscoveryClient.DiscoveredServer, Void>() {
            @Override
            protected LanDiscoveryClient.DiscoveredServer doInBackground() throws Exception {
                return LanDiscoveryClient.discover(4000);
            }

            @Override
            protected void done() {
                btnDiscover.setEnabled(true);
                try {
                    LanDiscoveryClient.DiscoveredServer srv = get();
                    txtHost.setText(srv.host());
                    txtWsPort.setText(String.valueOf(srv.wsPort()));
                    txtTcpPort.setText(String.valueOf(srv.tcpPort()));
                    txtUdpPort.setText(String.valueOf(srv.udpPort()));
                    setStatus(Theme.SUCCESS, Theme.SUCCESS,
                            "Tìm thấy Server: " + srv.hostName() + " (" + srv.host() + ")");
                } catch (Exception ex) {
                    setStatus(Theme.WARNING, Theme.WARNING,
                            "Chưa bắt được gói Multicast trong LAN (dùng 127.0.0.1).");
                }
            }
        }.execute();
    }

    private void doAuth() {
        String host = txtHost.getText().trim();
        int wsPort, tcpPort, udpPort;
        try {
            wsPort = Integer.parseInt(txtWsPort.getText().trim());
            tcpPort = Integer.parseInt(txtTcpPort.getText().trim());
            udpPort = Integer.parseInt(txtUdpPort.getText().trim());
        } catch (NumberFormatException ex) {
            setStatus(Theme.DANGER, Theme.DANGER, "Số cổng (Port) phải là số nguyên hợp lệ.");
            return;
        }
        String username = txtUsername.getText().trim();
        String password = new String(txtPassword.getPassword());
        String email = txtEmail.getText().trim();
        String fullName = txtFullName.getText().trim();

        btnLogin.setEnabled(false);
        setStatus(Theme.ACCENT, Theme.ACCENT_LIGHT, "Đang kết nối WebSocket tới " + host + ":" + wsPort + "...");

        new SwingWorker<AuthSessionData, Void>() {
            @Override
            protected AuthSessionData doInBackground() throws Exception {
                WsClient ws = new WsClient(host, wsPort);
                ws.connect();
                Map<String, Object> req = registerMode
                        ? JsonUtil.obj("type", Protocol.MSG_AUTH_REGISTER,
                                "username", username, "email", email, "fullName", fullName, "password", password)
                        : JsonUtil.obj("type", Protocol.MSG_AUTH_LOGIN,
                                "username", username, "password", password);
                try {
                    Map<String, Object> resp = ws.request(req, 8000);
                    return new AuthSessionData(ws, resp);
                } catch (Exception ex) {
                    ws.close();
                    throw ex;
                }
            }

            @Override
            protected void done() {
                btnLogin.setEnabled(true);
                try {
                    AuthSessionData data = get();
                    dispose();
                    MainCommanderFrame frame = new MainCommanderFrame(
                            data.ws, host, wsPort, tcpPort, udpPort, data.authResp);
                    frame.setVisible(true);
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                    setStatus(Theme.DANGER, Theme.DANGER, "Lỗi: " + cause.getMessage());
                }
            }
        }.execute();
    }

    private record AuthSessionData(WsClient ws, Map<String, Object> authResp) {}
}
