package com.collabcommander.server;

import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.server.DataStore.EmbeddedDataStore;
import com.collabcommander.server.DataStore.JdbcDataStore;
import com.collabcommander.server.NetworkServers.*;
import com.collabcommander.server.Services.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import javax.net.ssl.SSLContext;

/**
 * Entry point for CollabCommander Server.
 * Boots all 5 network subsystems:
 *   1. RFC 6455 WebSocket Server (port 8080, ws:// or wss://) — realtime OT, Pub/Sub, Chat, Whiteboard, RBAC
 *   2. Built-in Web HTTP/HTTPS Server (port 8081) — serves Midnight Slate Web Client + Upload/Download API
 *   3. TCP Concurrent File Server (port 9090, plain or TLS) — Total Commander chunked upload/download + SHA-256
 *   4. UDP Presence Server (port 9876) — low-latency cursor & online heartbeat
 *   5. Multicast LAN Announcer (239.255.10.10:9888, TTL=1) — auto-discovery
 */
public class ServerMain {
    private final DataStore store;
    private final Rfc6455WebSocketServer wsServer;
    private final WebHttpServer webServer;
    private final SinglePortProxy singlePortProxy;
    private final FileTransferServer tcpServer;
    private final UdpPresenceServer udpServer;
    private final MulticastAnnouncer multicastAnnouncer;
    private final boolean tlsEnabled;
    private final boolean aesEnabled;
    private final boolean singlePortMode;

    public ServerMain(Properties cfg) {
        String mode = cfg.getProperty("db.mode", "embedded").trim();
        String storageRoot = cfg.getProperty("storage.root", "data/workspace_files").trim();
        if ("jdbc".equalsIgnoreCase(mode)) {
            this.store = new JdbcDataStore(
                    cfg.getProperty("jdbc.driver", "com.mysql.cj.jdbc.Driver"),
                    cfg.getProperty("jdbc.url", "jdbc:mysql://localhost:3306/CollabCommander?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Ho_Chi_Minh&characterEncoding=UTF-8"),
                    cfg.getProperty("jdbc.user", "root"),
                    cfg.getProperty("jdbc.password", ""),
                    storageRoot
            );
        } else {
            this.store = new EmbeddedDataStore(cfg.getProperty("db.embedded.dir", "data/db"), storageRoot);
        }
        this.store.init();

        String publicPortStr = cfg.getProperty("server.public.port", "").trim();
        this.singlePortMode = !publicPortStr.isEmpty()
                || Boolean.parseBoolean(cfg.getProperty("server.single.port", "false").trim());
        int publicPort = publicPortStr.isEmpty()
                ? Integer.parseInt(cfg.getProperty("server.web.port", "8081"))
                : Integer.parseInt(publicPortStr);

        // In cloud single-port mode (Render/Railway), TLS/WSS is terminated at the platform edge.
        this.tlsEnabled = !singlePortMode && Boolean.parseBoolean(cfg.getProperty("tls.enabled", "false").trim());
        this.aesEnabled = Boolean.parseBoolean(cfg.getProperty("security.aes.enabled", "true").trim());
        SSLContext sslContext = null;
        if (tlsEnabled) {
            Path ksPath = Paths.get(cfg.getProperty("tls.keystore", "cert/collab_keystore.p12").trim());
            String ksPass = cfg.getProperty("tls.password", "collab123");
            sslContext = SecurityUtils.loadSslContext(ksPath, ksPass);
        }

        int wsPort = singlePortMode ? 0 : Integer.parseInt(cfg.getProperty("server.ws.port", String.valueOf(Protocol.DEFAULT_WS_PORT)));
        int webPort = singlePortMode ? 0 : Integer.parseInt(cfg.getProperty("server.web.port", "8081"));
        int tcpPort = Integer.parseInt(cfg.getProperty("server.tcp.port", String.valueOf(Protocol.DEFAULT_TCP_PORT)));
        int udpPort = Integer.parseInt(cfg.getProperty("server.udp.port", String.valueOf(Protocol.DEFAULT_UDP_PORT)));
        String mcGroup = cfg.getProperty("server.multicast.group", Protocol.DEFAULT_MULTICAST_GROUP);
        int mcPort = Integer.parseInt(cfg.getProperty("server.multicast.port", String.valueOf(Protocol.DEFAULT_MULTICAST_PORT)));
        int mcTtl = Integer.parseInt(cfg.getProperty("server.multicast.ttl", "1"));
        String webRoot = cfg.getProperty("server.web.root", "web").trim();

        AuthService authService = new AuthService(store);
        RbacService rbacService = new RbacService(store);
        WorkspaceService workspaceService = new WorkspaceService(store, rbacService);
        VersionService versionService = new VersionService(store, workspaceService);
        DocumentSessionManager docManager = new DocumentSessionManager(store, workspaceService, versionService);
        PubSubBroker broker = new PubSubBroker();

        this.wsServer = new Rfc6455WebSocketServer(wsPort, store, authService, rbacService,
                workspaceService, versionService, docManager, broker, sslContext);
        this.webServer = new WebHttpServer(webPort, webRoot, store, authService, rbacService,
                workspaceService, docManager, wsServer, tcpPort, udpPort, mcGroup, mcPort, sslContext, aesEnabled, singlePortMode);
        this.singlePortProxy = singlePortMode ? new SinglePortProxy(publicPort, 0, 0) : null;
        this.tcpServer = new FileTransferServer(tcpPort, store, authService, rbacService,
                workspaceService, docManager, wsServer, sslContext);
        this.udpServer = new UdpPresenceServer(udpPort);
        this.multicastAnnouncer = new MulticastAnnouncer(mcGroup, mcPort, mcTtl, wsPort, tcpPort, udpPort);
    }

    public void start() throws IOException {
        System.out.println("==========================================================");
        System.out.println("  CollabCommander Server (CMP180 - Desktop + Web Realtime)");
        System.out.println("  DataStore : " + store.getModeName());
        System.out.println("  Mode      : " + (singlePortMode ? "CLOUD SINGLE-PORT (HTTP + WSS proxy)" : "LOCAL / LAN MULTI-PORT"));
        System.out.println("  Security  : TLS/SSL=" + (tlsEnabled ? "ON (wss/https/SSL)" : (singlePortMode ? "EDGE TLS (Render/Proxy)" : "OFF (dev)"))
                + " | AES-256-GCM=" + (aesEnabled ? "READY" : "OFF") + " | PBKDF2 + SHA-256");
        System.out.println("  Demo users: admin/admin123 | hieu/hieu123 | cuong/cuong123 | hau/hau123");
        System.out.println("==========================================================");
        wsServer.start();
        webServer.start();
        if (singlePortMode && singlePortProxy != null) {
            SinglePortProxy activeProxy = new SinglePortProxy(singlePortProxy.getLocalPort(), webServer.getLocalPort(), wsServer.getLocalPort());
            this.cloudProxyRef = activeProxy;
            activeProxy.start();
        }
        if (!singlePortMode) {
            tcpServer.start();
            udpServer.start();
            multicastAnnouncer.start();
        }
    }

    private volatile SinglePortProxy cloudProxyRef;

    public void stop() {
        if (!singlePortMode) {
            multicastAnnouncer.stop();
            udpServer.stop();
            tcpServer.stop();
        }
        if (cloudProxyRef != null) cloudProxyRef.stop();
        webServer.stop();
        wsServer.stop();
    }

    public int getWsPort() { return wsServer.getLocalPort(); }
    public int getWebPort() { return cloudProxyRef != null ? cloudProxyRef.getLocalPort() : webServer.getLocalPort(); }
    public int getTcpPort() { return tcpServer.getLocalPort(); }
    public int getUdpPort() { return udpServer.getLocalPort(); }
    public DataStore getStore() { return store; }

    public static Properties loadConfig() {
        Properties p = new Properties();
        Path cfgPath = Paths.get("config/db.properties");
        if (Files.exists(cfgPath)) {
            try (InputStream in = Files.newInputStream(cfgPath)) {
                p.load(in);
            } catch (IOException e) {
                System.err.println("[CFG] Failed to load config/db.properties: " + e.getMessage());
            }
        }
        // Environment variable overrides (Render / Railway / Docker / Cloud)
        overrideEnv(p, "DB_MODE", "db.mode");
        overrideEnv(p, "JDBC_DRIVER", "jdbc.driver");
        overrideEnv(p, "JDBC_URL", "jdbc.url");
        overrideEnv(p, "JDBC_USER", "jdbc.user");
        overrideEnv(p, "JDBC_PASSWORD", "jdbc.password");
        overrideEnv(p, "STORAGE_ROOT", "storage.root");
        overrideEnv(p, "TLS_ENABLED", "tls.enabled");
        overrideEnv(p, "AES_ENABLED", "security.aes.enabled");
        overrideEnv(p, "PORT", "server.public.port");
        overrideEnv(p, "SINGLE_PORT", "server.single.port");
        return p;
    }

    private static void overrideEnv(Properties p, String envKey, String propKey) {
        String val = System.getenv(envKey);
        if (val != null && !val.isBlank()) p.setProperty(propKey, val.trim());
    }

    public static void main(String[] args) throws IOException {
        ServerMain server = new ServerMain(loadConfig());
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown-hook"));
        server.start();
    }
}
