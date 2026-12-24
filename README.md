# CollabCommander (CMP180 — Lập Trình Mạng Máy Tính)

Ứng dụng **Java (JDK 22) trên NetBeans** — cấu trúc gọn gàng chỉ **3 package, 10 file nguồn chính** (+ 1 file test), tích hợp đầy đủ:
- **Total Commander 2 khung** (`Local ↔ Remote Shared Workspace`, phím tắt `F3`/`F4`/`F5`/`F6`/`F7`/`F8`, upload/download TCP chunk 64KB + kiểm tra toàn vẹn `SHA-256`).
- **Cộng tác thời gian thực** (Text/Code Editor tô màu cú pháp + Bảng trắng Whiteboard vẽ trực tiếp) qua **WebSocket (RFC 6455)**, **Publish/Subscribe**, **OT (Operational Transformation)** xử lý xung đột đồng thời, **lịch sử phiên bản / Diff / Rollback**, **bảo mật PBKDF2 + Token + RBAC (`OWNER`/`EDITOR`/`VIEWER`)** và **CSDL 11 bảng đạt chuẩn 3NF**.

## Cấu trúc project gọn nhẹ trên NetBeans
```text
Source Packages/
├── com.collabcommander.common
│   ├── CoreUtils.java          # JSON (UTF-8), PBKDF2/SHA-256, 11 Models 3NF, Giao thức WS/TCP
│   └── OtEngine.java           # TextOp, OtTransformer (OT), TextDiff (LCS)
├── com.collabcommander.server
│   ├── ServerMain.java         # ★ Chạy Server (WS 8080, TCP 9090, UDP 9876, Multicast 9888)
│   ├── DataStore.java          # Interface DataStore + EmbeddedDataStore (3NF) + JdbcDataStore
│   ├── Services.java           # Auth, RBAC, Workspace, Version, PubSubBroker, OT Session
│   └── NetworkServers.java     # WebSocket RFC 6455, TCP File, UDP Cursor, Multicast Announcer
└── com.collabcommander.client
    ├── ClientMain.java         # ★ Chạy Client
    ├── NetworkClients.java     # WsClient, TcpFileClient, UdpPresenceClient, LanDiscoveryClient
    ├── LoginFrame.java         # Đăng nhập / Đăng ký + Tìm Server LAN (Multicast)
    └── MainCommanderFrame.java # Total Commander 2 khung + Collab Editor + Whiteboard + Dialogs
Test Packages/
└── com.collabcommander
    └── TestRunner.java         # 8 bài kiểm thử tự động (OT fuzz 1000 lượt + E2E)
```

## Cách chạy trên NetBeans
1. **File → Open Project…** → chọn thư mục `CollabCommander` (nhận diện qua `pom.xml`, JDK 22, không cần tải JAR).
2. Chạy [ServerMain.java](src/main/java/com/collabcommander/server/ServerMain.java) trước (hoặc `run-server.bat`).
3. Mở 2–3 cửa sổ [ClientMain.java](src/main/java/com/collabcommander/client/ClientMain.java) (hoặc chạy `run-client.bat` nhiều lần).

## Tài khoản demo
`admin/admin123` (`OWNER` mọi file) • `alice/alice123` (`EDITOR`) • `bob/bob123` (`EDITOR`) • `viewer1/viewer123` (`VIEWER`).

## Chuyển sang Microsoft SQL Server (tùy chọn)
1. Mở **SSMS**, chạy file duy nhất [CollabCommander_SQLServer.sql](sql/CollabCommander_SQLServer.sql) (tạo đủ 11 bảng chuẩn 3NF + dữ liệu mẫu với mật khẩu đã băm PBKDF2).
2. Bỏ comment `mssql-jdbc` trong `pom.xml`.
3. Đổi `db.mode=jdbc` và điền `jdbc.password` trong `config/db.properties`.
