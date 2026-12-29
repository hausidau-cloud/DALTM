-- ============================================================
-- CollabCommander (CMP180) — CSDL CHUẨN 3NF (MySQL 8.0+)
-- File gộp duy nhất: Tạo Database + 11 Bảng 3NF + Dữ liệu mẫu
-- Chạy bằng MySQL Workbench hoặc CLI:
--   mysql -u root -p < sql/CollabCommander_MySQL.sql
-- ============================================================
CREATE DATABASE IF NOT EXISTS CollabCommander
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;
USE CollabCommander;

-- 1. Vai trò hệ thống (3NF: tách khỏi users tránh phụ thuộc bắc cầu)
CREATE TABLE IF NOT EXISTS roles (
    role_id   INT AUTO_INCREMENT PRIMARY KEY,
    role_code VARCHAR(30)  NOT NULL UNIQUE,
    role_name VARCHAR(100) NOT NULL
) ENGINE=InnoDB;

-- 2. Người dùng
CREATE TABLE IF NOT EXISTS users (
    user_id       BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(50)  NOT NULL UNIQUE,
    email         VARCHAR(150) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    full_name     VARCHAR(120) NOT NULL,
    role_id       INT          NOT NULL,
    is_active     TINYINT(1)   NOT NULL DEFAULT 1,
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_users_role FOREIGN KEY (role_id) REFERENCES roles(role_id)
) ENGINE=InnoDB;

-- 3. Phiên đăng nhập (token băm SHA-256)
CREATE TABLE IF NOT EXISTS auth_sessions (
    token_hash VARCHAR(64) PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    client_ip  VARCHAR(64) NOT NULL,
    expires_at DATETIME    NOT NULL,
    revoked    TINYINT(1)  NOT NULL DEFAULT 0,
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_sessions_user FOREIGN KEY (user_id) REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 4. Không gian làm việc (Workspace)
CREATE TABLE IF NOT EXISTS workspaces (
    workspace_id   BIGINT AUTO_INCREMENT PRIMARY KEY,
    name           VARCHAR(120) NOT NULL,
    owner_id       BIGINT       NOT NULL,
    storage_folder VARCHAR(150) NOT NULL UNIQUE,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_workspaces_owner FOREIGN KEY (owner_id) REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 5. Tài liệu / thư mục (Total Commander + Collab Editor + Whiteboard)
CREATE TABLE IF NOT EXISTS documents (
    doc_id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    workspace_id     BIGINT       NOT NULL,
    parent_doc_id    BIGINT       NULL,
    doc_name         VARCHAR(255) NOT NULL,
    doc_type         VARCHAR(20)  NOT NULL CHECK (doc_type IN ('FOLDER','TEXT','CODE','WHITEBOARD','WORD','PDF','EXCEL','POWERPOINT','BINARY')),
    mime_type        VARCHAR(100) NOT NULL DEFAULT 'application/octet-stream',
    storage_path     VARCHAR(500) NULL,
    file_size        BIGINT       NOT NULL DEFAULT 0,
    checksum_sha256  VARCHAR(64)  NULL,
    current_revision BIGINT       NOT NULL DEFAULT 0,
    owner_id         BIGINT       NOT NULL,
    is_deleted       TINYINT(1)   NOT NULL DEFAULT 0,
    updated_at       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_docs_ws_parent (workspace_id, parent_doc_id, is_deleted),
    CONSTRAINT fk_docs_workspace FOREIGN KEY (workspace_id)  REFERENCES workspaces(workspace_id),
    CONSTRAINT fk_docs_parent    FOREIGN KEY (parent_doc_id) REFERENCES documents(doc_id),
    CONSTRAINT fk_docs_owner     FOREIGN KEY (owner_id)      REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 6. Định nghĩa mức quyền (3NF: tách cờ quyền khỏi document_permissions)
CREATE TABLE IF NOT EXISTS permission_levels (
    perm_level_id INT AUTO_INCREMENT PRIMARY KEY,
    perm_code     VARCHAR(30) NOT NULL UNIQUE,
    can_read      TINYINT(1)  NOT NULL,
    can_write     TINYINT(1)  NOT NULL,
    can_share     TINYINT(1)  NOT NULL,
    can_delete    TINYINT(1)  NOT NULL
) ENGINE=InnoDB;

-- 7. Phân quyền tài liệu (PK tổng hợp -> chuẩn 2NF/3NF)
CREATE TABLE IF NOT EXISTS document_permissions (
    doc_id        BIGINT   NOT NULL,
    user_id       BIGINT   NOT NULL,
    perm_level_id INT      NOT NULL,
    granted_by    BIGINT   NOT NULL,
    granted_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (doc_id, user_id),
    CONSTRAINT fk_dp_doc   FOREIGN KEY (doc_id)        REFERENCES documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_dp_user  FOREIGN KEY (user_id)       REFERENCES users(user_id),
    CONSTRAINT fk_dp_level FOREIGN KEY (perm_level_id) REFERENCES permission_levels(perm_level_id),
    CONSTRAINT fk_dp_grant FOREIGN KEY (granted_by)    REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 8. Phiên bản snapshot tài liệu
CREATE TABLE IF NOT EXISTS document_versions (
    version_id       BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id           BIGINT       NOT NULL,
    version_number   INT          NOT NULL,
    revision_number  BIGINT       NOT NULL,
    snapshot_content LONGTEXT     NOT NULL,
    checksum_sha256  VARCHAR(64)  NOT NULL,
    commit_message   VARCHAR(255) NOT NULL,
    created_by       BIGINT       NOT NULL,
    created_at       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_doc_version (doc_id, version_number),
    CONSTRAINT fk_ver_doc  FOREIGN KEY (doc_id)     REFERENCES documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_ver_user FOREIGN KEY (created_by) REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 9. Nhật ký thao tác OT (Operation Log)
CREATE TABLE IF NOT EXISTS document_operations (
    op_id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id          BIGINT      NOT NULL,
    base_version_id BIGINT      NULL,
    server_revision BIGINT      NOT NULL,
    op_type         VARCHAR(10) NOT NULL CHECK (op_type IN ('INSERT','DELETE')),
    position_index  INT         NOT NULL,
    payload_text    LONGTEXT    NULL,
    delete_length   INT         NOT NULL DEFAULT 0,
    user_id         BIGINT      NOT NULL,
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_doc_rev (doc_id, server_revision),
    CONSTRAINT fk_op_doc  FOREIGN KEY (doc_id)          REFERENCES documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_op_ver  FOREIGN KEY (base_version_id) REFERENCES document_versions(version_id) ON DELETE SET NULL,
    CONSTRAINT fk_op_user FOREIGN KEY (user_id)         REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 10. Đối tượng bảng trắng cộng tác (Whiteboard)
CREATE TABLE IF NOT EXISTS whiteboard_elements (
    element_id    BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id        BIGINT      NOT NULL,
    element_uuid  VARCHAR(64) NOT NULL UNIQUE,
    shape_type    VARCHAR(16) NOT NULL CHECK (shape_type IN ('PEN','LINE','RECT','OVAL','TEXT')),
    geometry_json LONGTEXT    NOT NULL,
    stroke_color  VARCHAR(16) NOT NULL,
    stroke_width  INT         NOT NULL DEFAULT 2,
    is_deleted    TINYINT(1)  NOT NULL DEFAULT 0,
    created_by    BIGINT      NOT NULL,
    updated_at    DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_wb_doc (doc_id, is_deleted),
    CONSTRAINT fk_wb_doc  FOREIGN KEY (doc_id)     REFERENCES documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_wb_user FOREIGN KEY (created_by) REFERENCES users(user_id)
) ENGINE=InnoDB;

-- 11. Nhật ký bảo mật & hoạt động (Audit Logs)
CREATE TABLE IF NOT EXISTS audit_logs (
    log_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id        BIGINT      NULL,
    doc_id         BIGINT      NULL,
    action_code    VARCHAR(50) NOT NULL,
    source_ip      VARCHAR(64) NOT NULL,
    detail_message TEXT        NOT NULL,
    created_at     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_audit_time (created_at),
    CONSTRAINT fk_audit_user FOREIGN KEY (user_id) REFERENCES users(user_id),
    CONSTRAINT fk_audit_doc  FOREIGN KEY (doc_id)  REFERENCES documents(doc_id) ON DELETE SET NULL
) ENGINE=InnoDB;

-- ============================================================
-- DỮ LIỆU MẪU (Seed Data — idempotent, mật khẩu băm PBKDF2-HMAC-SHA256)
--   admin / admin123  (ADMIN - OWNER mọi tài liệu, duy nhất chỉnh Phân quyền)
--   hieu  / hieu123   (EDITOR)
--   cuong / cuong123  (EDITOR)
--   hau   / hau123    (VIEWER)
-- ============================================================
INSERT IGNORE INTO roles (role_id, role_code, role_name) VALUES
    (1, 'ADMIN',  'Quản trị hệ thống'),
    (2, 'MEMBER', 'Thành viên cộng tác');

INSERT IGNORE INTO permission_levels (perm_level_id, perm_code, can_read, can_write, can_share, can_delete) VALUES
    (1, 'OWNER',  1, 1, 1, 1),
    (2, 'EDITOR', 1, 1, 0, 0),
    (3, 'VIEWER', 1, 0, 0, 0);

INSERT IGNORE INTO users (user_id, username, email, password_hash, full_name, role_id) VALUES
    (1, 'admin', 'admin@collab.local', 'pbkdf2$65536$DN6uM69RedRCN/h0uKyS2Q==$Pxw2dZ81vKk35rxebYpo077vQLQt1ec8IyeXmbNNCVQ=', 'Quản trị viên', 1),
    (2, 'hieu',  'hieu@collab.local',  'pbkdf2$65536$GtjYHSuybxoSyFJAP4eNGA==$G+ySLDU7ay2hHXsk3NViYKmb7Bvm6ARD4gLHhxTX+fY=', 'Hiệu',          2),
    (3, 'cuong', 'cuong@collab.local', 'pbkdf2$65536$qlscKlY5xtiIYeqXvFQJVQ==$c1Gi1vw8grlYj0fOZkLushlai5vCc3sTbEizMClm3L8=', 'Cường',         2),
    (4, 'hau',   'hau@collab.local',   'pbkdf2$65536$ieQk6VwihFh+oypYtWytjg==$mehS33jmCmzv2H3d37aBg8Es4BI+r3wZu08McTEbw9c=', 'Hậu',           2);

INSERT IGNORE INTO workspaces (workspace_id, name, owner_id, storage_folder) VALUES
    (1, 'Shared Lab CMP180', 1, 'ws_shared_cmp180');

INSERT IGNORE INTO documents (doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, current_revision, owner_id) VALUES
    (1, 1, NULL, 'tai-lieu-nhom',   'FOLDER',     'inode/directory',          'ws_shared_cmp180/tai-lieu-nhom',              0, 1),
    (2, 1, NULL, 'MainDemo.java',   'CODE',       'text/x-java-source',       'ws_shared_cmp180/MainDemo.java',              1, 1),
    (3, 1, NULL, 'KeHoachDoAn.txt', 'TEXT',       'text/plain',               'ws_shared_cmp180/KeHoachDoAn.txt',            1, 1),
    (4, 1, NULL, 'SoDoKienTruc.wb', 'WHITEBOARD', 'application/x-whiteboard', 'ws_shared_cmp180/SoDoKienTruc.wb',            0, 1);

-- Tách riêng doc_id=5 (parent_doc_id=1) để tương thích cả MySQL 8.0 lẫn TiDB Cloud Serverless
INSERT IGNORE INTO documents (doc_id, workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, current_revision, owner_id) VALUES
    (5, 1, 1,    'HuongDan.txt',    'TEXT',       'text/plain',               'ws_shared_cmp180/tai-lieu-nhom/HuongDan.txt', 1, 1);

INSERT IGNORE INTO document_permissions (doc_id, user_id, perm_level_id, granted_by) VALUES
    (1, 1, 1, 1), (1, 2, 2, 1), (1, 3, 2, 1), (1, 4, 3, 1),
    (2, 1, 1, 1), (2, 2, 2, 1), (2, 3, 2, 1), (2, 4, 3, 1),
    (3, 1, 1, 1), (3, 2, 2, 1), (3, 3, 2, 1), (3, 4, 3, 1),
    (4, 1, 1, 1), (4, 2, 2, 1), (4, 3, 2, 1), (4, 4, 3, 1),
    (5, 1, 1, 1), (5, 2, 2, 1), (5, 3, 2, 1), (5, 4, 3, 1);

INSERT IGNORE INTO document_versions (version_id, doc_id, version_number, revision_number, snapshot_content, checksum_sha256, commit_message, created_by) VALUES
    (1, 2, 1, 1,
     'package demo;\n\nimport java.net.*;\nimport java.io.*;\n\n// File mẫu cộng tác thời gian thực - CMP180 Lập trình mạng\npublic class EchoServerDemo {\n    public static void main(String[] args) throws IOException {\n        int port = 2007;\n        try (ServerSocket server = new ServerSocket(port)) {\n            System.out.println("Server đang lắng nghe cổng " + port);\n            while (true) {\n                Socket client = server.accept();\n                new Thread(() -> handleClient(client)).start();\n            }\n        }\n    }\n\n    private static void handleClient(Socket s) {\n        System.out.println("Kết nối từ: " + s.getInetAddress());\n    }\n}\n',
     'seed-v1-maindemo', 'Phiên bản khởi tạo mẫu', 1),
    (2, 3, 1, 1,
     'KẾ HOẠCH ĐỒ ÁN: COLLABCOMMANDER (CMP180)\n==========================================\n1. Quản lý & đồng bộ file 2 khung kiểu Total Commander (Local <-> Server).\n2. Truyền file qua TCP Socket (chunk 64KB, SHA-256, AES-GCM/TLS).\n3. Tự động tìm Server trong LAN bằng Multicast (239.255.10.10:9888).\n4. Trạng thái online & con trỏ màu trực tuyến qua UDP/WS.\n5. Cộng tác văn bản/code thời gian thực qua WebSocket (RFC 6455) + OT + Pub/Sub + Chat.\n6. Quản lý xung đột, lịch sử phiên bản, Diff và Rollback.\n7. Bảo mật PBKDF2 + Token + AES-256-GCM / TLS + RBAC (OWNER / EDITOR / VIEWER).\n8. Cơ sở dữ liệu 11 bảng đạt chuẩn 3NF (MySQL 8.0).\n',
     'seed-v1-kehoach', 'Khởi tạo kế hoạch nhóm', 1);

INSERT IGNORE INTO whiteboard_elements (element_id, doc_id, element_uuid, shape_type, geometry_json, stroke_color, stroke_width, is_deleted, created_by) VALUES
    (1, 4, 'seed-rect-client', 'RECT', '{"x1":60,"y1":120,"x2":270,"y2":220}',  '#1D4ED8', 3, 0, 1),
    (2, 4, 'seed-text-client', 'TEXT', '{"x1":84,"y1":175,"text":"Total Commander Client"}', '#0F172A', 2, 0, 1),
    (3, 4, 'seed-rect-server', 'RECT', '{"x1":400,"y1":120,"x2":610,"y2":220}', '#047857', 3, 0, 1),
    (4, 4, 'seed-text-server', 'TEXT', '{"x1":428,"y1":175,"text":"WS + OT + TCP Server"}',   '#0F172A', 2, 0, 1),
    (5, 4, 'seed-line-link',   'LINE', '{"x1":270,"y1":170,"x2":400,"y2":170}', '#D97706', 3, 0, 1);

INSERT INTO audit_logs (user_id, doc_id, action_code, source_ip, detail_message)
SELECT 1, NULL, 'SYSTEM_INIT', '127.0.0.1', 'Khởi tạo CSDL chuẩn 3NF CollabCommander trên MySQL 8.0 thành công'
WHERE NOT EXISTS (SELECT 1 FROM audit_logs WHERE action_code = 'SYSTEM_INIT');
