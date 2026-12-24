package com.collabcommander.server;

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
import com.collabcommander.server.Services.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * Entry point for CollabCommander Server.
 * Boots all 4 network subsystems:
 *   1. RFC 6455 WebSocket Server (port 8080) — realtime OT, Pub/Sub, Whiteboard, Auth/RBAC
 *   2. TCP Concurrent File Server (port 9090) — Total Commander chunked upload/download + SHA-256
 *   3. UDP Presence Server (port 9876) — low-latency cursor & online heartbeat
 *   4. Multicast LAN Announcer (239.255.10.10:9888, TTL=1) — auto-discovery
 */
public class ServerMain {
    private final DataStore store;
    private final Rfc6455WebSocketServer wsServer;
    private final FileTransferServer tcpServer;
    private final UdpPresenceServer udpServer;
    private final MulticastAnnouncer multicastAnnouncer;

    public ServerMain(Properties cfg) {
        String mode = cfg.getProperty("db.mode", "embedded").trim();
        String storageRoot = cfg.getProperty("storage.root", "data/workspace_files").trim();
        if ("jdbc".equalsIgnoreCase(mode)) {
            this.store = new JdbcDataStore(
                    cfg.getProperty("jdbc.driver", "com.microsoft.sqlserver.jdbc.SQLServerDriver"),
                    cfg.getProperty("jdbc.url", "jdbc:sqlserver://localhost:1433;databaseName=CollabCommander;encrypt=true;trustServerCertificate=true"),
                    cfg.getProperty("jdbc.user", "sa"),
                    cfg.getProperty("jdbc.password", ""),
                    storageRoot
            );
        } else {
            this.store = new EmbeddedDataStore(cfg.getProperty("db.embedded.dir", "data/db"), storageRoot);
        }
        this.store.init();

        int wsPort = Integer.parseInt(cfg.getProperty("server.ws.port", String.valueOf(Protocol.DEFAULT_WS_PORT)));
        int tcpPort = Integer.parseInt(cfg.getProperty("server.tcp.port", String.valueOf(Protocol.DEFAULT_TCP_PORT)));
        int udpPort = Integer.parseInt(cfg.getProperty("server.udp.port", String.valueOf(Protocol.DEFAULT_UDP_PORT)));
        String mcGroup = cfg.getProperty("server.multicast.group", Protocol.DEFAULT_MULTICAST_GROUP);
        int mcPort = Integer.parseInt(cfg.getProperty("server.multicast.port", String.valueOf(Protocol.DEFAULT_MULTICAST_PORT)));
        int mcTtl = Integer.parseInt(cfg.getProperty("server.multicast.ttl", "1"));

        AuthService authService = new AuthService(store);
        RbacService rbacService = new RbacService(store);
        WorkspaceService workspaceService = new WorkspaceService(store, rbacService);
        VersionService versionService = new VersionService(store, workspaceService);
        DocumentSessionManager docManager = new DocumentSessionManager(store, workspaceService, versionService);
        PubSubBroker broker = new PubSubBroker();

        this.wsServer = new Rfc6455WebSocketServer(wsPort, store, authService, rbacService,
                workspaceService, versionService, docManager, broker);
        this.tcpServer = new FileTransferServer(tcpPort, store, authService, rbacService,
                workspaceService, docManager, wsServer);
        this.udpServer = new UdpPresenceServer(udpPort);
        this.multicastAnnouncer = new MulticastAnnouncer(mcGroup, mcPort, mcTtl, wsPort, tcpPort, udpPort);
    }

    public void start() throws IOException {
        System.out.println("==========================================================");
        System.out.println("  CollabCommander Server (CMP180 - Total Commander + Collab)");
        System.out.println("  DataStore: " + store.getModeName());
        System.out.println("  Demo users: admin/admin123 | alice/alice123 | bob/bob123 | viewer1/viewer123");
        System.out.println("==========================================================");
        wsServer.start();
        tcpServer.start();
        udpServer.start();
        multicastAnnouncer.start();
    }

    public void stop() {
        multicastAnnouncer.stop();
        udpServer.stop();
        tcpServer.stop();
        wsServer.stop();
    }

    public int getWsPort() { return wsServer.getLocalPort(); }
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
        return p;
    }

    public static void main(String[] args) throws IOException {
        ServerMain server = new ServerMain(loadConfig());
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown-hook"));
        server.start();
    }
}
