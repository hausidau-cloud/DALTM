-- ============================================================
-- CollabCommander (CMP180) — CSDL CHUẨN 3NF (Microsoft SQL Server)
-- File gộp duy nhất: Tạo Database + 11 Bảng 3NF + Dữ liệu mẫu
-- Chạy trực tiếp trong SQL Server Management Studio (SSMS)
-- ============================================================
IF DB_ID(N'CollabCommander') IS NULL
    CREATE DATABASE CollabCommander;
GO
USE CollabCommander;
GO

-- 1. Bảng vai trò hệ thống (3NF: tách khỏi users tránh phụ thuộc bắc cầu)
IF OBJECT_ID(N'dbo.roles', N'U') IS NULL
CREATE TABLE dbo.roles (
    role_id   INT IDENTITY(1,1) PRIMARY KEY,
    role_code NVARCHAR(30)  NOT NULL UNIQUE,
    role_name NVARCHAR(100) NOT NULL
);

-- 2. Bảng người dùng
IF OBJECT_ID(N'dbo.users', N'U') IS NULL
CREATE TABLE dbo.users (
    user_id       BIGINT IDENTITY(1,1) PRIMARY KEY,
    username      NVARCHAR(50)  NOT NULL UNIQUE,
    email         NVARCHAR(150) NOT NULL UNIQUE,
    password_hash NVARCHAR(255) NOT NULL,
    full_name     NVARCHAR(120) NOT NULL,
    role_id       INT           NOT NULL,
    is_active     BIT           NOT NULL DEFAULT 1,
    created_at    DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT fk_users_role FOREIGN KEY (role_id) REFERENCES dbo.roles(role_id)
);

-- 3. Bảng phiên đăng nhập (token băm SHA-256)
IF OBJECT_ID(N'dbo.auth_sessions', N'U') IS NULL
CREATE TABLE dbo.auth_sessions (
    token_hash NVARCHAR(64) PRIMARY KEY,
    user_id    BIGINT       NOT NULL,
    client_ip  NVARCHAR(64) NOT NULL,
    expires_at DATETIME2    NOT NULL,
    revoked    BIT          NOT NULL DEFAULT 0,
    created_at DATETIME2    NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT fk_sessions_user FOREIGN KEY (user_id) REFERENCES dbo.users(user_id)
);

-- 4. Bảng không gian làm việc (Workspace)
IF OBJECT_ID(N'dbo.workspaces', N'U') IS NULL
CREATE TABLE dbo.workspaces (
    workspace_id   BIGINT IDENTITY(1,1) PRIMARY KEY,
    name           NVARCHAR(120) NOT NULL,
    owner_id       BIGINT        NOT NULL,
    storage_folder NVARCHAR(150) NOT NULL UNIQUE,
    created_at     DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT fk_workspaces_owner FOREIGN KEY (owner_id) REFERENCES dbo.users(user_id)
);

-- 5. Bảng tài liệu / thư mục (Total Commander + Collab Editor + Whiteboard)
IF OBJECT_ID(N'dbo.documents', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.documents (
        doc_id           BIGINT IDENTITY(1,1) PRIMARY KEY,
        workspace_id     BIGINT        NOT NULL,
        parent_doc_id    BIGINT        NULL,
        doc_name         NVARCHAR(255) NOT NULL,
        doc_type         NVARCHAR(20)  NOT NULL CHECK (doc_type IN ('FOLDER','TEXT','CODE','WHITEBOARD','BINARY')),
        mime_type        NVARCHAR(100) NOT NULL DEFAULT 'application/octet-stream',
        storage_path     NVARCHAR(500) NULL,
        file_size        BIGINT        NOT NULL DEFAULT 0,
        checksum_sha256  NVARCHAR(64)  NULL,
        current_revision BIGINT        NOT NULL DEFAULT 0,
        owner_id         BIGINT        NOT NULL,
        is_deleted       BIT           NOT NULL DEFAULT 0,
        updated_at       DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
        CONSTRAINT fk_docs_workspace FOREIGN KEY (workspace_id)  REFERENCES dbo.workspaces(workspace_id),
        CONSTRAINT fk_docs_parent    FOREIGN KEY (parent_doc_id) REFERENCES dbo.documents(doc_id),
        CONSTRAINT fk_docs_owner     FOREIGN KEY (owner_id)      REFERENCES dbo.users(user_id)
    );
    CREATE INDEX idx_docs_ws_parent ON dbo.documents(workspace_id, parent_doc_id, is_deleted);
END

-- 6. Bảng định nghĩa mức quyền (3NF: tách cờ quyền khỏi document_permissions)
IF OBJECT_ID(N'dbo.permission_levels', N'U') IS NULL
CREATE TABLE dbo.permission_levels (
    perm_level_id INT IDENTITY(1,1) PRIMARY KEY,
    perm_code     NVARCHAR(30) NOT NULL UNIQUE,
    can_read      BIT          NOT NULL,
    can_write     BIT          NOT NULL,
    can_share     BIT          NOT NULL,
    can_delete    BIT          NOT NULL
);

-- 7. Bảng phân quyền tài liệu (PK tổng hợp -> chuẩn 2NF/3NF)
IF OBJECT_ID(N'dbo.document_permissions', N'U') IS NULL
CREATE TABLE dbo.document_permissions (
    doc_id        BIGINT    NOT NULL,
    user_id       BIGINT    NOT NULL,
    perm_level_id INT       NOT NULL,
    granted_by    BIGINT    NOT NULL,
    granted_at    DATETIME2 NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT pk_document_permissions PRIMARY KEY (doc_id, user_id),
    CONSTRAINT fk_dp_doc   FOREIGN KEY (doc_id)        REFERENCES dbo.documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_dp_user  FOREIGN KEY (user_id)       REFERENCES dbo.users(user_id),
    CONSTRAINT fk_dp_level FOREIGN KEY (perm_level_id) REFERENCES dbo.permission_levels(perm_level_id),
    CONSTRAINT fk_dp_grant FOREIGN KEY (granted_by)    REFERENCES dbo.users(user_id)
);

-- 8. Bảng phiên bản snapshot tài liệu
IF OBJECT_ID(N'dbo.document_versions', N'U') IS NULL
CREATE TABLE dbo.document_versions (
    version_id       BIGINT IDENTITY(1,1) PRIMARY KEY,
    doc_id           BIGINT        NOT NULL,
    version_number   INT           NOT NULL,
    revision_number  BIGINT        NOT NULL,
    snapshot_content NVARCHAR(MAX) NOT NULL,
    checksum_sha256  NVARCHAR(64)  NOT NULL,
    commit_message   NVARCHAR(255) NOT NULL,
    created_by       BIGINT        NOT NULL,
    created_at       DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT uk_doc_version UNIQUE (doc_id, version_number),
    CONSTRAINT fk_ver_doc  FOREIGN KEY (doc_id)     REFERENCES dbo.documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_ver_user FOREIGN KEY (created_by) REFERENCES dbo.users(user_id)
);

-- 9. Bảng nhật ký thao tác OT (Operation Log)
IF OBJECT_ID(N'dbo.document_operations', N'U') IS NULL
CREATE TABLE dbo.document_operations (
    op_id           BIGINT IDENTITY(1,1) PRIMARY KEY,
    doc_id          BIGINT        NOT NULL,
    base_version_id BIGINT        NULL,
    server_revision BIGINT        NOT NULL,
    op_type         NVARCHAR(10)  NOT NULL CHECK (op_type IN ('INSERT','DELETE')),
    position_index  INT           NOT NULL,
    payload_text    NVARCHAR(MAX) NULL,
    delete_length   INT           NOT NULL DEFAULT 0,
    user_id         BIGINT        NOT NULL,
    created_at      DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
    CONSTRAINT uk_doc_rev UNIQUE (doc_id, server_revision),
    CONSTRAINT fk_op_doc  FOREIGN KEY (doc_id)          REFERENCES dbo.documents(doc_id) ON DELETE CASCADE,
    CONSTRAINT fk_op_ver  FOREIGN KEY (base_version_id) REFERENCES dbo.document_versions(version_id),
    CONSTRAINT fk_op_user FOREIGN KEY (user_id)         REFERENCES dbo.users(user_id)
);

-- 10. Bảng đối tượng bảng trắng cộng tác (Whiteboard)
IF OBJECT_ID(N'dbo.whiteboard_elements', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.whiteboard_elements (
        element_id    BIGINT IDENTITY(1,1) PRIMARY KEY,
        doc_id        BIGINT        NOT NULL,
        element_uuid  NVARCHAR(64)  NOT NULL UNIQUE,
        shape_type    NVARCHAR(16)  NOT NULL CHECK (shape_type IN ('PEN','LINE','RECT','OVAL','TEXT')),
        geometry_json NVARCHAR(MAX) NOT NULL,
        stroke_color  NVARCHAR(16)  NOT NULL,
        stroke_width  INT           NOT NULL DEFAULT 2,
        is_deleted    BIT           NOT NULL DEFAULT 0,
        created_by    BIGINT        NOT NULL,
        updated_at    DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
        CONSTRAINT fk_wb_doc  FOREIGN KEY (doc_id)     REFERENCES dbo.documents(doc_id) ON DELETE CASCADE,
        CONSTRAINT fk_wb_user FOREIGN KEY (created_by) REFERENCES dbo.users(user_id)
    );
    CREATE INDEX idx_wb_doc ON dbo.whiteboard_elements(doc_id, is_deleted);
END

-- 11. Bảng nhật ký bảo mật & hoạt động (Audit Logs)
IF OBJECT_ID(N'dbo.audit_logs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.audit_logs (
        log_id         BIGINT IDENTITY(1,1) PRIMARY KEY,
        user_id        BIGINT        NULL,
        doc_id         BIGINT        NULL,
        action_code    NVARCHAR(50)  NOT NULL,
        source_ip      NVARCHAR(64)  NOT NULL,
        detail_message NVARCHAR(MAX) NOT NULL,
        created_at     DATETIME2     NOT NULL DEFAULT SYSDATETIME(),
        CONSTRAINT fk_audit_user FOREIGN KEY (user_id) REFERENCES dbo.users(user_id),
        CONSTRAINT fk_audit_doc  FOREIGN KEY (doc_id)  REFERENCES dbo.documents(doc_id) ON DELETE SET NULL
    );
    CREATE INDEX idx_audit_time ON dbo.audit_logs(created_at);
END
GO

-- ============================================================
-- DỮ LIỆU MẪU (Seed Data — mật khẩu đã băm PBKDF2-HMAC-SHA256)
--   admin   / admin123   (OWNER mọi tài liệu)
--   alice   / alice123   (EDITOR)
--   bob     / bob123     (EDITOR)
--   viewer1 / viewer123  (VIEWER)
-- ============================================================
IF NOT EXISTS (SELECT 1 FROM dbo.roles)
BEGIN
    INSERT INTO dbo.roles (role_code, role_name) VALUES
        (N'ADMIN',  N'Quản trị hệ thống'),
        (N'MEMBER', N'Thành viên cộng tác');
END

IF NOT EXISTS (SELECT 1 FROM dbo.permission_levels)
BEGIN
    INSERT INTO dbo.permission_levels (perm_code, can_read, can_write, can_share, can_delete) VALUES
        (N'OWNER',  1, 1, 1, 1),
        (N'EDITOR', 1, 1, 0, 0),
        (N'VIEWER', 1, 0, 0, 0);
END

IF NOT EXISTS (SELECT 1 FROM dbo.users)
BEGIN
    INSERT INTO dbo.users (username, email, password_hash, full_name, role_id) VALUES
        (N'admin',   N'admin@collab.local',   N'pbkdf2$65536$DN6uM69RedRCN/h0uKyS2Q==$Pxw2dZ81vKk35rxebYpo077vQLQt1ec8IyeXmbNNCVQ=', N'Quản trị viên',   1),
        (N'alice',   N'alice@collab.local',   N'pbkdf2$65536$lWo86pnylGXC2X12Pq7UXg==$wavIREtJx4oCNPYYJfLDzsoEn/dlOhHYR+vbnlHS4L8=', N'Nguyễn Thị Alice', 2),
        (N'bob',     N'bob@collab.local',     N'pbkdf2$65536$3+JP5hS4QeixkWhlZwoxJA==$xANuX97qkN2AcUFPhlKw57ysl8SGOSqCb3MQGdEdf9I=', N'Trần Văn Bob',     2),
        (N'viewer1', N'viewer1@collab.local', N'pbkdf2$65536$6XO7Wub43whj7pGjNDVsLg==$9YneFIR4siGNl/b3zrDKzQbdW6CkUQJkxcEMSnGyQCI=', N'Lê Minh Viewer',   2);
END

IF NOT EXISTS (SELECT 1 FROM dbo.workspaces)
BEGIN
    INSERT INTO dbo.workspaces (name, owner_id, storage_folder) VALUES
        (N'Shared Lab CMP180', 1, N'ws_shared_cmp180');
END

IF NOT EXISTS (SELECT 1 FROM dbo.documents)
BEGIN
    INSERT INTO dbo.documents (workspace_id, parent_doc_id, doc_name, doc_type, mime_type, storage_path, current_revision, owner_id) VALUES
        (1, NULL, N'tai-lieu-nhom',   N'FOLDER',     N'inode/directory',          N'ws_shared_cmp180/tai-lieu-nhom',   0, 1),
        (1, NULL, N'MainDemo.java',   N'CODE',       N'text/x-java-source',       N'ws_shared_cmp180/MainDemo.java',   1, 1),
        (1, NULL, N'KeHoachDoAn.txt', N'TEXT',       N'text/plain',               N'ws_shared_cmp180/KeHoachDoAn.txt', 1, 1),
        (1, NULL, N'SoDoKienTruc.wb', N'WHITEBOARD', N'application/x-whiteboard', N'ws_shared_cmp180/SoDoKienTruc.wb', 0, 1);

    -- Cấp quyền mặc định: admin=OWNER, alice=EDITOR, bob=EDITOR, viewer1=VIEWER
    INSERT INTO dbo.document_permissions (doc_id, user_id, perm_level_id, granted_by) VALUES
        (1, 1, 1, 1), (1, 2, 2, 1), (1, 3, 2, 1), (1, 4, 3, 1),
        (2, 1, 1, 1), (2, 2, 2, 1), (2, 3, 2, 1), (2, 4, 3, 1),
        (3, 1, 1, 1), (3, 2, 2, 1), (3, 3, 2, 1), (3, 4, 3, 1),
        (4, 1, 1, 1), (4, 2, 2, 1), (4, 3, 2, 1), (4, 4, 3, 1);

    INSERT INTO dbo.whiteboard_elements (doc_id, element_uuid, shape_type, geometry_json, stroke_color, stroke_width, is_deleted, created_by) VALUES
        (4, N'seed-rect-client', N'RECT', N'{"x1":80,"y1":120,"x2":260,"y2":220}',  N'#1D4ED8', 3, 0, 1),
        (4, N'seed-text-client', N'TEXT', N'{"x1":105,"y1":175,"text":"Total Commander Client"}', N'#0F172A', 2, 0, 1),
        (4, N'seed-rect-server', N'RECT', N'{"x1":400,"y1":120,"x2":590,"y2":220}', N'#047857', 3, 0, 1),
        (4, N'seed-text-server', N'TEXT', N'{"x1":425,"y1":175,"text":"WS + OT + TCP Server"}',   N'#0F172A', 2, 0, 1),
        (4, N'seed-line-link',   N'LINE', N'{"x1":260,"y1":170,"x2":400,"y2":170}', N'#D97706', 3, 0, 1);

    INSERT INTO dbo.audit_logs (user_id, doc_id, action_code, source_ip, detail_message) VALUES
        (1, NULL, N'SYSTEM_INIT', N'127.0.0.1', N'Khởi tạo CSDL chuẩn 3NF CollabCommander trên SQL Server thành công');
END
GO
