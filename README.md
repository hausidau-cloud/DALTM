# CollabCommander (CMP180 — Desktop + Web Realtime)

Ứng dụng **Java (JDK 22) trên NetBeans** — **1 Server phục vụ song song cả Desktop (Java Swing) VÀ Web Browser (HTML/CSS/JS)**, giữ cấu trúc siêu gọn **3 package / 10 file Java chính** (+ 1 file test & thư mục `web/`), **0 dependency bắt buộc**.

## Tính năng nổi bật
- **Bản Web (`http://localhost:8081`)** — mở trực tiếp bằng Chrome/Edge (hoặc gửi link LAN `http://<IP-Server>:8081` cho cả lớp, **không cần cài Java**).
- **Bản Desktop Swing (`ClientMain.java`)** — Total Commander 2 khung (`Local <-> Remote`, `F3`–`F8`, TCP 64KB + SHA-256, UDP cursor, Multicast LAN Auto-Discovery).
- **Đồng bộ xuyên nền tảng thời gian thực:** người dùng **Chrome (Web)** và **Java Swing (Desktop)** cùng gõ sửa 1 file `MainDemo.java` (OT + Pub/Sub), cùng vẽ `SoDoKienTruc.wb`, cùng xem lịch sử/Diff/Rollback, phân quyền RBAC (`OWNER`/`EDITOR`/`VIEWER`) và Audit Log trên cùng **CSDL 11 bảng chuẩn 3NF**.

## Cách chạy nhanh
1. **Chạy Server (1 lần):** Run [ServerMain.java](src/main/java/com/collabcommander/server/ServerMain.java) trên NetBeans (hoặc `run-server.bat`).
   - WebSocket RFC 6455: `ws://0.0.0.0:8080`
   - **Web Client (HTTP):** **`http://localhost:8081`**
   - TCP File Server: `9090`
   - UDP Cursor Server: `9876`
   - Multicast LAN: `239.255.10.10:9888`
2. **Mở Client để test cộng tác:**
   - Mở **Chrome** vào **`http://localhost:8081`** (vd đăng nhập `alice / alice123`).
   - Mở **Java Swing `ClientMain.java`** (hoặc tab Chrome thứ 2, đăng nhập `bob / bob123`).
   - Mở `MainDemo.java` hoặc `SoDoKienTruc.wb` ở cả 2 bên để thấy đồng bộ tức thì!

## Deploy trong mạng LAN / Wi-Fi phòng học
1. 1 máy chạy `ServerMain.java` (cho phép qua Windows Firewall các cổng `8080`, `8081`, `9090`, `9876`, `9888`).
2. Các máy khác cùng Wi-Fi chỉ cần mở trình duyệt vào **`http://<IP-máy-Server>:8081`** *(xem sẵn trong tab **Mạng & Audit**)* — hoặc chạy `ClientMain.java` và bấm **Tìm Server LAN (Multicast)**.

## Tài khoản demo
`admin/admin123` (`OWNER`) • `alice/alice123` (`EDITOR`) • `bob/bob123` (`EDITOR`) • `viewer1/viewer123` (`VIEWER`).

## Cơ sở dữ liệu SQL Server (chuẩn 3NF)
Mở SSMS chạy file duy nhất [CollabCommander_SQLServer.sql](sql/CollabCommander_SQLServer.sql). Để nối trực tiếp vào SQL Server, bỏ comment `mssql-jdbc` trong `pom.xml` rồi đổi `db.mode=jdbc` trong `config/db.properties`.
