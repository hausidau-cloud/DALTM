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
import java.util.Map;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

public class LoginFrame extends JFrame {
    private final JTextField txtHost = new JTextField("127.0.0.1");
    private final JTextField txtWsPort = new JTextField(String.valueOf(Protocol.DEFAULT_WS_PORT));
    private final JTextField txtTcpPort = new JTextField(String.valueOf(Protocol.DEFAULT_TCP_PORT));
    private final JTextField txtUdpPort = new JTextField(String.valueOf(Protocol.DEFAULT_UDP_PORT));

    private final JTextField txtUsername = new JTextField("alice");
    private final JPasswordField txtPassword = new JPasswordField("alice123");
    private final JTextField txtEmail = new JTextField();
    private final JTextField txtFullName = new JTextField();
    private final JLabel lblStatus = new JLabel("Sẵn sàng kết nối tới CollabCommander Server.");
    private final JButton btnLogin = Theme.primaryButton("Đăng nhập");
    private final JButton btnDiscover = Theme.secondaryButton("Tìm Server LAN (Multicast)");

    private boolean registerMode = false;
    private JPanel registerFields;
    private JButton btnToggleMode;

    public LoginFrame() {
        super("CollabCommander — Đăng nhập (CMP180)");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(520, 560);
        setLocationRelativeTo(null);
        setResizable(false);
        buildUi();
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.BG_APP);

        // Header banner
        JPanel header = new JPanel(new BorderLayout(0, 4));
        header.setBackground(Theme.BG_HEADER);
        header.setBorder(new EmptyBorder(18, 24, 18, 24));
        JLabel title = new JLabel("CollabCommander");
        title.setFont(new Font("Segoe UI", Font.BOLD, 22));
        title.setForeground(Color.WHITE);
        JLabel sub = new JLabel("Total Commander 2 khung  •  WebSocket + OT  •  Pub/Sub  •  TCP/UDP/Multicast");
        sub.setFont(Theme.FONT_SMALL);
        sub.setForeground(new Color(148, 163, 184));
        header.add(title, BorderLayout.NORTH);
        header.add(sub, BorderLayout.SOUTH);
        root.add(header, BorderLayout.NORTH);

        // Center card
        JPanel card = new JPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(Theme.BG_SURFACE);
        card.setBorder(BorderFactory.createCompoundBorder(
                new EmptyBorder(16, 20, 16, 20),
                BorderFactory.createCompoundBorder(Theme.cardBorder(), new EmptyBorder(16, 18, 16, 18))));

        // Server row
        JPanel srvGrid = new JPanel(new GridLayout(2, 4, 8, 4));
        srvGrid.setOpaque(false);
        srvGrid.add(smallLabel("Server Host/IP"));
        srvGrid.add(smallLabel("WS Port"));
        srvGrid.add(smallLabel("TCP Port"));
        srvGrid.add(smallLabel("UDP Port"));
        srvGrid.add(txtHost);
        srvGrid.add(txtWsPort);
        srvGrid.add(txtTcpPort);
        srvGrid.add(txtUdpPort);
        srvGrid.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(srvGrid);

        JPanel discRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 6));
        discRow.setOpaque(false);
        discRow.add(btnDiscover);
        discRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(discRow);

        card.add(new JSeparator());
        card.add(Box.createVerticalStrut(10));

        // Credentials
        card.add(fieldRow("Tên đăng nhập", txtUsername));
        card.add(Box.createVerticalStrut(8));
        card.add(fieldRow("Mật khẩu", txtPassword));

        registerFields = new JPanel();
        registerFields.setLayout(new BoxLayout(registerFields, BoxLayout.Y_AXIS));
        registerFields.setOpaque(false);
        registerFields.add(Box.createVerticalStrut(8));
        registerFields.add(fieldRow("Email", txtEmail));
        registerFields.add(Box.createVerticalStrut(8));
        registerFields.add(fieldRow("Họ và tên", txtFullName));
        registerFields.setVisible(false);
        registerFields.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(registerFields);

        card.add(Box.createVerticalStrut(12));

        // Quick demo buttons
        JPanel demoRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        demoRow.setOpaque(false);
        demoRow.add(smallLabel("Tài khoản demo:"));
        demoRow.add(demoChip("admin", "admin123"));
        demoRow.add(demoChip("alice", "alice123"));
        demoRow.add(demoChip("bob", "bob123"));
        demoRow.add(demoChip("viewer1", "viewer123"));
        demoRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(demoRow);

        card.add(Box.createVerticalStrut(14));

        // Actions
        JPanel actions = new JPanel(new BorderLayout(8, 0));
        actions.setOpaque(false);
        btnToggleMode = Theme.secondaryButton("Tạo tài khoản mới");
        actions.add(btnToggleMode, BorderLayout.WEST);
        actions.add(btnLogin, BorderLayout.EAST);
        actions.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(actions);

        card.add(Box.createVerticalStrut(10));
        lblStatus.setFont(Theme.FONT_SMALL);
        lblStatus.setForeground(Theme.TEXT_SECONDARY);
        lblStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(lblStatus);

        root.add(card, BorderLayout.CENTER);
        setContentPane(root);

        // Events
        btnDiscover.addActionListener(e -> runLanDiscovery());
        btnToggleMode.addActionListener(e -> {
            registerMode = !registerMode;
            registerFields.setVisible(registerMode);
            btnLogin.setText(registerMode ? "Đăng ký & Vào" : "Đăng nhập");
            btnToggleMode.setText(registerMode ? "Quay lại đăng nhập" : "Tạo tài khoản mới");
            pack();
            setSize(520, registerMode ? 650 : 560);
        });
        btnLogin.addActionListener(e -> doAuth());
        txtPassword.addActionListener(e -> doAuth());
        getRootPane().setDefaultButton(btnLogin);
    }

    private JButton demoChip(String u, String p) {
        JButton b = new JButton(u);
        b.setFont(Theme.FONT_SMALL);
        b.setMargin(new Insets(2, 6, 2, 6));
        b.addActionListener(e -> {
            txtUsername.setText(u);
            txtPassword.setText(p);
        });
        return b;
    }

    private JLabel smallLabel(String text) {
        JLabel l = new JLabel(text);
        l.setFont(Theme.FONT_SMALL);
        l.setForeground(Theme.TEXT_SECONDARY);
        return l;
    }

    private JPanel fieldRow(String label, JComponent input) {
        JPanel p = new JPanel(new BorderLayout(0, 3));
        p.setOpaque(false);
        p.add(smallLabel(label), BorderLayout.NORTH);
        input.setPreferredSize(new Dimension(400, 30));
        p.add(input, BorderLayout.CENTER);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        return p;
    }

    private void runLanDiscovery() {
        btnDiscover.setEnabled(false);
        lblStatus.setForeground(Theme.ACCENT);
        lblStatus.setText("Đang lắng nghe Multicast 239.255.10.10:9888 (tối đa 4 giây)...");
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
                    lblStatus.setForeground(Theme.SUCCESS);
                    lblStatus.setText("Tìm thấy Server: " + srv.hostName() + " (" + srv.host() + ")");
                } catch (Exception ex) {
                    lblStatus.setForeground(Theme.WARNING);
                    lblStatus.setText("Không tìm thấy gói Multicast trong LAN (có thể dùng 127.0.0.1).");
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
            lblStatus.setForeground(Theme.DANGER);
            lblStatus.setText("Số cổng (Port) phải là số nguyên hợp lệ.");
            return;
        }
        String username = txtUsername.getText().trim();
        String password = new String(txtPassword.getPassword());
        String email = txtEmail.getText().trim();
        String fullName = txtFullName.getText().trim();

        btnLogin.setEnabled(false);
        lblStatus.setForeground(Theme.ACCENT);
        lblStatus.setText("Đang kết nối WebSocket tới " + host + ":" + wsPort + "...");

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
                    lblStatus.setForeground(Theme.DANGER);
                    lblStatus.setText("Lỗi: " + cause.getMessage());
                }
            }
        }.execute();
    }

    private record AuthSessionData(WsClient ws, Map<String, Object> authResp) {}
}
