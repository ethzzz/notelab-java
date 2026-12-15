package com.notelab.dao;

import java.util.Map;

/**
 * 建表层：表结构与行为和 Python 版 db.py 完全一致（建表语句逐条照抄 db.py）。
 * 只增不改：新表/补列一律 CREATE TABLE IF NOT EXISTS / ALTER 前探测。
 * 由 Db.init() 在连接池就绪后委托调用。
 */
final class DbSchema {

    private DbSchema() {}

    static void initSchema() {
        for (String s : SCHEMA) Db.exec(s);
        for (String s : ENGLISH_SCHEMA) Db.exec(s);
        migrateSchema();
        translateSchema();
        analyticsSchema();
        loginAuditSchema();
        communitySchema();
        communityNotificationSchema();
        communityReactionSchema();
        studyRoadmapSchema();
    }

    /**
     * C 端社区（PRD-P9 M1）：cm_boards / cm_posts / cm_comments。
     *
     * <p>⚠️ **不建 cm_users** —— 社区的用户就是 {@code c_users}，本模块只在内容表里存
     * {@code author_id}（= c_users.id）。这是与 PRD-L1 那个独立练兵项目最大的区别。
     *
     * <p>⚠️ **三张表都不加外键**：{@code c_users} 是认证表，挂 FK 后删用户会级联删内容
     * （评论区会断楼），而且社区内容需要留证。作者被删/被禁用时保留内容、显示为「已注销」，
     * 由应用层处理 —— 这比数据库级联更难写错。
     *
     * <p>⚠️ **软删是唯一删除方式**（{@code status='deleted'}）：楼层上下文不能断，
     * 且举报处理需要留证。查询侧必须显式带 {@code status}，别再写裸 SELECT *。
     */
    private static void communitySchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_boards (
                id          INT AUTO_INCREMENT PRIMARY KEY,
                slug        VARCHAR(50)  NOT NULL UNIQUE,
                name        VARCHAR(50)  NOT NULL,
                description VARCHAR(200) NOT NULL DEFAULT '',
                icon        VARCHAR(20)  NOT NULL DEFAULT '',
                sort_no     INT          NOT NULL DEFAULT 0,
                status      VARCHAR(16)  NOT NULL DEFAULT 'active',
                created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_posts (
                id             INT AUTO_INCREMENT PRIMARY KEY,
                board_id       INT           NOT NULL,
                author_id      INT           NOT NULL,
                title          VARCHAR(120)  NOT NULL,
                content_md     MEDIUMTEXT    NOT NULL,
                content_text   MEDIUMTEXT    NOT NULL,
                link_type      VARCHAR(16)   NOT NULL DEFAULT 'none',
                link_key       VARCHAR(200)  NOT NULL DEFAULT '',
                status         VARCHAR(16)   NOT NULL DEFAULT 'normal',
                is_pinned      TINYINT       NOT NULL DEFAULT 0,
                is_featured    TINYINT       NOT NULL DEFAULT 0,
                view_count     INT           NOT NULL DEFAULT 0,
                comment_count  INT           NOT NULL DEFAULT 0,
                like_count     INT           NOT NULL DEFAULT 0,
                last_reply_at  DATETIME      NULL,
                last_reply_uid INT           NOT NULL DEFAULT 0,
                created_at     DATETIME      DEFAULT CURRENT_TIMESTAMP,
                updated_at     DATETIME      DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_board_created (board_id, created_at),
                KEY idx_created (created_at),
                KEY idx_last_reply (last_reply_at),
                KEY idx_author (author_id),
                KEY idx_link (link_type, link_key)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_comments (
                id           INT AUTO_INCREMENT PRIMARY KEY,
                post_id      INT          NOT NULL,
                author_id    INT          NOT NULL,
                parent_id    INT          NOT NULL DEFAULT 0,
                content_md   MEDIUMTEXT   NOT NULL,
                content_text MEDIUMTEXT   NOT NULL,
                status       VARCHAR(16)  NOT NULL DEFAULT 'normal',
                like_count   INT          NOT NULL DEFAULT 0,
                created_at   DATETIME     DEFAULT CURRENT_TIMESTAMP,
                KEY idx_post_created (post_id, created_at),
                KEY idx_author (author_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        seedCommunityBoards();
        // 编辑留痕（2026-10-24）：社区允许作者改自己的帖子/回复，但页面上要显示「已编辑」。
        // ⚠️ 不能复用 updated_at 判断：点赞/回复计数会 UPDATE 同一行，ON UPDATE 会把它一起刷新，
        //    结果「有人点了赞」看起来也像「作者改过内容」。所以单独一列，只在真正编辑时写。
        if (!hasColumn("cm_posts", "edited_at")) {
            Db.exec("ALTER TABLE cm_posts ADD COLUMN edited_at DATETIME NULL");
        }
        if (!hasColumn("cm_comments", "edited_at")) {
            Db.exec("ALTER TABLE cm_comments ADD COLUMN edited_at DATETIME NULL");
        }
    }

    /**
     * 社区互动（PRD-P9 M2b）：cm_reactions 点赞/收藏合一 + cm_user_profile 身份扩展。
     *
     * <p>⚠️ {@code cm_reactions} 的**主键就是幂等键**（user_id, target_type, target_id, kind）：
     * 重复点赞会撞主键，天然去重，不需要"先查后写"也不需要额外唯一索引。
     *
     * <p>⚠️ **不建 cm_users 副本**：用户仍是 c_users，这里只放社区特有的附加信息。
     * 也**不存** post_count / like_received 之类的聚合列 —— 5 个用户的规模下实时 COUNT 足够快，
     * 冗余计数只会引入漂移（真要缓存，等主题数破万再说，见 PRD-P9 §4.9）。
     */
    private static void communityReactionSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_reactions (
                user_id     INT         NOT NULL,
                target_type VARCHAR(16) NOT NULL,
                target_id   INT         NOT NULL,
                kind        VARCHAR(16) NOT NULL,
                created_at  DATETIME    DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (user_id, target_type, target_id, kind),
                KEY idx_target (target_type, target_id, kind),
                KEY idx_user_kind (user_id, kind)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_user_profile (
                user_id    INT          PRIMARY KEY,
                bio        VARCHAR(200) NOT NULL DEFAULT '',
                avatar_url VARCHAR(300) NOT NULL DEFAULT '',
                muted_until DATETIME    NULL,
                updated_at DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 举报（PRD-P9 M4）：一人对同一目标只能报一次（唯一键），避免刷举报把队列打满
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_reports (
                id          INT AUTO_INCREMENT PRIMARY KEY,
                target_type VARCHAR(16)  NOT NULL,
                target_id   INT          NOT NULL,
                reporter_id INT          NOT NULL,
                reason      VARCHAR(32)  NOT NULL,
                detail      VARCHAR(500) NOT NULL DEFAULT '',
                status      VARCHAR(16)  NOT NULL DEFAULT 'pending',
                handled_by  INT          NOT NULL DEFAULT 0,
                handled_at  DATETIME     NULL,
                created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
                KEY idx_status (status, created_at),
                UNIQUE KEY uk_reporter (reporter_id, target_type, target_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    /**
     * 社区通知（PRD-P9 M3）：cm_notifications。
     *
     * <p>⚠️ {@code excerpt} 是**冗余快照**，不是从 cm_comments 关联出来的：
     * 通知要长期可读，而被引用的回复可能被删（软删后内容不再展示）。
     * 存一份 80 字摘要，通知列表就不必 JOIN 评论表，也不会因为原帖被删而变成空白。
     *
     * <p>⚠️ 没有外键：用户/帖子/回复任一被删，通知仍应保留（否则"有人回复过你"的事实会凭空消失）。
     */
    private static void communityNotificationSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS cm_notifications (
                id         INT AUTO_INCREMENT PRIMARY KEY,
                user_id    INT          NOT NULL,
                kind       VARCHAR(20)  NOT NULL,
                actor_id   INT          NOT NULL DEFAULT 0,
                post_id    INT          NOT NULL DEFAULT 0,
                comment_id INT          NOT NULL DEFAULT 0,
                excerpt    VARCHAR(200) NOT NULL DEFAULT '',
                is_read    TINYINT      NOT NULL DEFAULT 0,
                created_at DATETIME     DEFAULT CURRENT_TIMESTAMP,
                KEY idx_user_unread (user_id, is_read, created_at),
                KEY idx_user_created (user_id, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    /**
     * 板块 seed（幂等）：只在该表为空时写入，重启不会重复插入、也不会覆盖人工改过的名字。
     *
     * <p>为什么 M1 用常量板块而不是立刻做后台管理：三个板块足够跑通链路，
     * 而后台板块管理要多一轮「跨仓登记（MenuTree/PageRoutes/RouteGroups）」，
     * 与「先让社区能用」的目标不成比例。M4 再进后台（PRD-P9 §10.1 Q4）。
     */
    private static void seedCommunityBoards() {
        Map<String, Object> row = Db.queryOne("SELECT COUNT(*) AS n FROM cm_boards");
        long n = row == null ? 0 : ((Number) row.get("n")).longValue();
        if (n > 0) return;
        Object[][] boards = {
                {"general", "综合讨论", "想到什么聊什么", "💬", 10},
                {"games", "游戏", "爬塔 / 摸金 / 地牢 / 跑团", "🎮", 20},
                {"dev", "开发", "代码、部署、踩坑记录", "🛠️", 30},
        };
        for (Object[] b : boards) {
            Db.exec("INSERT INTO cm_boards (slug,name,description,icon,sort_no) VALUES (?,?,?,?,?)", b);
        }
    }

    /**
     * 全站数据闭环（PRD-P0）单表：analytics_events。
     *
     * <p>只增不改：CREATE TABLE IF NOT EXISTS，重启幂等。
     *
     * <p>⚠️ **冗余 day 列不是偷懒，是索引必需品**：所有看板查询都按天聚合，写了冗余列才能
     * {@code WHERE day=? } 命中 {@code idx_day_event}；若图省事写 {@code DATE(ts)=?}，函数套在列上
     * 会让 ts 索引直接失效（4GB 机器上就是全表扫）。
     *
     * <p>⚠️ {@code session_id}/{@code anon_id} 用 CHAR(16) 且 NOT NULL：客户端事件一定带；
     * 服务端旁路事件（登录/发布等）没有会话上下文时写空串 ""，**不是 NULL** ——
     * 这样 DAU 的 {@code COALESCE(user_id, anon_id)} 不会把服务端事件误当游客，
     * 且这些事件本来就带 user_id。
     */
    private static void analyticsSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS analytics_events (
                id          BIGINT AUTO_INCREMENT PRIMARY KEY,
                ts          DATETIME(3)  NOT NULL,
                day         DATE         NOT NULL,
                app         VARCHAR(8)   NOT NULL,
                event       VARCHAR(64)  NOT NULL,
                session_id  CHAR(16)     NOT NULL,
                anon_id     CHAR(16)     NOT NULL,
                user_id     BIGINT       NULL,
                path        VARCHAR(255) NULL,
                props       VARCHAR(2000) NULL,
                ip_hash     CHAR(16)     NULL,
                ua          VARCHAR(255) NULL,
                KEY idx_day_event (day, event),
                KEY idx_anon_day (anon_id, day),
                KEY idx_user (user_id, day),
                KEY idx_session (session_id, ts)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    /**
     * 登录审计单表：login_audit。
     *
     * <p>与 {@code analytics_events}（见 {@link #analyticsSchema()}）**刻意不复用同一张表**，
     * 尽管两者都有登录记录 —— 它们服务的目标恰好相反：
     * <ul>
     *   <li>{@code analytics_events} 是**业务指标**：只记成功登录（DAU/留存用），IP 只存**加盐哈希**
     *       （隐私优先、故意不可逆），明细保留 90 天；</li>
     *   <li>{@code login_audit} 是**安全取证**：**全部结果都记**（失败尝试才是攻击信号），IP 存**明文**
     *       （取证要对得上人），保留 365 天。</li>
     * </ul>
     * 把这两套口径塞进一张表，必然要牺牲其中一边。宁可两张表，各自把一边做对。
     *
     * <p>⚠️ {@code day} 是**索引必需**的冗余列：页面按天筛，写 {@code WHERE day=?} 才命中
     * {@code idx_day_result}；若图省事写 {@code DATE(ts)=?}，函数套在列上会让 ts 索引失效。
     *
     * <p>⚠️ {@code username} 存的是**用户输入的原样**，不是查到的账号 —— 攻击者尝试过的用户名列表
     * 本身就是情报（能区分「定向打某个账号」与「广撒网撞库」）。所以账号不存在时也要落这一行。
     *
     * <p>⚠️ 本表**不存密码、不存 token**。任何情况下都不要加。
     */
    private static void loginAuditSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS login_audit (
                id        BIGINT AUTO_INCREMENT PRIMARY KEY,
                ts        DATETIME(3)   NOT NULL,
                day       DATE          NOT NULL,
                app       VARCHAR(4)    NOT NULL,
                username  VARCHAR(64)   NOT NULL,
                user_id   BIGINT        NULL,
                result    VARCHAR(24)   NOT NULL,
                ip        VARCHAR(45)   NOT NULL,
                ua        VARCHAR(255)  NULL,
                KEY idx_day_result (day, result),
                KEY idx_ip_ts (ip, ts),
                KEY idx_username_ts (username, ts)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    /**
     * 每日英语翻译练习三张新表（en_tr_groups / en_tr_sentences / en_tr_submissions）。
     * 纯只增：CREATE TABLE IF NOT EXISTS，重启幂等，不改/删任何现有表。
     * submissions 的 uk_user_sentence_date 唯一键是「同人同日同句只留一条」去重覆盖的基础。
     */
    private static void translateSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS en_tr_groups (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                title VARCHAR(120) NOT NULL,
                status VARCHAR(20) NOT NULL DEFAULT 'draft',
                activated_date DATE NULL,
                source VARCHAR(20) NOT NULL DEFAULT 'manual',
                scenario VARCHAR(60) DEFAULT '',
                note VARCHAR(255) DEFAULT '',
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_status (status),
                KEY idx_actdate (activated_date)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS en_tr_sentences (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                group_id BIGINT NOT NULL,
                tier TINYINT NOT NULL,
                sort_order INT NOT NULL DEFAULT 0,
                zh_text VARCHAR(255) NOT NULL,
                ref_en VARCHAR(500) NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                KEY idx_group (group_id, tier, sort_order),
                CONSTRAINT fk_entr_s_group FOREIGN KEY (group_id) REFERENCES en_tr_groups(id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS en_tr_submissions (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                c_user_id INT NOT NULL,
                sentence_id BIGINT NOT NULL,
                group_id BIGINT NOT NULL,
                submit_date DATE NOT NULL,
                en_text TEXT NOT NULL,
                accurate TINYINT NULL,
                score INT NULL,
                corrected VARCHAR(500) NULL,
                explanation TEXT NULL,
                errors_json TEXT NULL,
                model VARCHAR(60) DEFAULT '',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uk_user_sentence_date (c_user_id, sentence_id, submit_date),
                KEY idx_user_date (c_user_id, submit_date)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    /** 对应 db.py migrate_schema：users.email 补列 + ui_config 表（只增不改）。 */
    private static void migrateSchema() {
        Map<String, Object> col = Db.queryOne("SHOW COLUMNS FROM users LIKE 'email'");
        if (col == null) {
            Db.exec("ALTER TABLE users ADD COLUMN email VARCHAR(100) NULL UNIQUE");
        }
        Db.exec("""
            CREATE TABLE IF NOT EXISTS ui_config (
                id INT PRIMARY KEY,
                config MEDIUMTEXT NOT NULL,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- RBAC: users.role 补列 + 权限路由/角色/角色-路由 三张新表（只增不改） ----
        Map<String, Object> roleCol = Db.queryOne("SHOW COLUMNS FROM users LIKE 'role'");
        if (roleCol == null) {
            Db.exec("ALTER TABLE users ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'user'");
        }
        // ---- 会话版本（2026-10-21）：让「改密码」能立刻踢掉旧会话 ----
        // 之前 token 只有 uid.exp，改密码后旧 token 仍能用满 30 天（无撤销手段）。
        // 现在 token 里带版本号，与库中 session_version 比对；改密码时 +1 即作废之前所有 token。
        // ⚠️ 默认 0，且**旧 token（无版本号）按 0 处理** —— 所以这次上线不会把任何在线用户踢下线，
        //    只有「他改过密码」或「管理员重置了他的密码」之后，旧会话才失效。
        if (Db.queryOne("SHOW COLUMNS FROM users LIKE 'session_version'") == null) {
            Db.exec("ALTER TABLE users ADD COLUMN session_version INT NOT NULL DEFAULT 0");
        }
        if (Db.queryOne("SHOW COLUMNS FROM c_users LIKE 'session_version'") == null) {
            Db.exec("ALTER TABLE c_users ADD COLUMN session_version INT NOT NULL DEFAULT 0");
        }
        Db.exec("""
            CREATE TABLE IF NOT EXISTS perm_routes (
                code VARCHAR(120) PRIMARY KEY,
                path VARCHAR(200) NOT NULL,
                method VARCHAR(30) NOT NULL DEFAULT '',
                kind VARCHAR(20) NOT NULL DEFAULT 'api',
                name VARCHAR(120) NOT NULL DEFAULT '',
                builtin TINYINT NOT NULL DEFAULT 1,
                super_only TINYINT NOT NULL DEFAULT 0,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS perm_roles (
                code VARCHAR(50) PRIMARY KEY,
                name VARCHAR(50) NOT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS perm_role_routes (
                role_code VARCHAR(50) NOT NULL,
                route_code VARCHAR(120) NOT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (role_code, route_code)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS trpg_scenarios (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                user_id BIGINT NOT NULL,
                title VARCHAR(120) NOT NULL,
                genre VARCHAR(60) DEFAULT '',
                summary VARCHAR(500) DEFAULT '',
                config_json MEDIUMTEXT,
                scenario_json MEDIUMTEXT,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_trpg_s_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS trpg_gen_tasks (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                user_id BIGINT NOT NULL,
                state VARCHAR(20) NOT NULL DEFAULT 'running',
                config_json MEDIUMTEXT,
                scenario_id BIGINT NULL,
                error VARCHAR(500) DEFAULT '',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_trpg_t_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS trpg_playthroughs (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                scenario_id BIGINT NOT NULL,
                user_id BIGINT NOT NULL,
                current_node VARCHAR(80) NOT NULL,
                state VARCHAR(20) DEFAULT 'playing',
                ending_title VARCHAR(160) DEFAULT '',
                steps INT DEFAULT 0,
                history_json MEDIUMTEXT,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_trpg_p_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // external = 外部账号（给不注册账号的外部人用）：账号与密码一律由超管建/重置，默认只给「仪表盘」。
        // 语义细节见 PermService.ROLE_EXTERNAL。
        Db.exec("INSERT IGNORE INTO perm_roles (code,name) VALUES ('super_admin','超级管理员'),('user','普通用户'),('external','外部账号')");
        // ---- AI 工具库：tools 表（只增不改） ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS tools (
                id INT AUTO_INCREMENT PRIMARY KEY,
                name VARCHAR(100) NOT NULL,
                icon VARCHAR(20) NOT NULL DEFAULT '🔧',
                category VARCHAR(50) NOT NULL DEFAULT '自定义',
                type VARCHAR(30) NOT NULL DEFAULT 'api',
                description TEXT,
                endpoint VARCHAR(500) NOT NULL DEFAULT '',
                config MEDIUMTEXT,
                enabled TINYINT NOT NULL DEFAULT 1,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        seedToolsIfEmpty();
        // ---- B/C 拆分阶段1：C 端用户体系（c_users / c_user_groups，只增不改） ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_users (
                id INT AUTO_INCREMENT PRIMARY KEY,
                username VARCHAR(50) NOT NULL UNIQUE,
                password_hash VARCHAR(255) NOT NULL,
                nickname VARCHAR(50) NOT NULL DEFAULT '',
                group_code VARCHAR(50) NOT NULL DEFAULT 'default',
                status VARCHAR(20) NOT NULL DEFAULT 'active',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_user_groups (
                code VARCHAR(50) PRIMARY KEY,
                name VARCHAR(50) NOT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // C 端用户组的路由持有（与 B 端 perm_role_routes 同构，但**独立一张表**）。
        // 为什么不分端共用 perm_role_routes：B 端角色（perm_roles）与 C 端用户组（c_user_groups）
        // 是两套编码空间，共用一张持有表后「给 B 端角色勾了 C 端接口」这种错配在数据库层面无法区分，
        // 只能靠应用逻辑拦 —— 与其靠约定，不如让错配根本写不进去。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_group_routes (
                group_code VARCHAR(50) NOT NULL,
                route_code VARCHAR(120) NOT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (group_code, route_code)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("INSERT IGNORE INTO c_user_groups (code,name) VALUES ('default','默认组')");
        // 爬塔角色授权（spire.charAccess）：VIP 组种子——INSERT IGNORE 幂等，已存在则不动（不改现有组名）
        Db.exec("INSERT IGNORE INTO c_user_groups (code,name) VALUES ('vip','VIP用户')");
        // ---- 低代码平台：表单运行时的提交记录（只增不改） ----
        // 为什么不用 ui_config 存：设计稿（forms/flows/models/pages）是**配置**，体量有限、整包覆盖写合适；
        // 而运行时提交会随时间无限增长，塞进单行 ui_config 会把整份配置一起拖大，
        // 且「删一条提交」不该碰设计稿。故设计走 ui_config.lowcode 键、运行数据走这张表。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS lowcode_records (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                form_id VARCHAR(64) NOT NULL,
                form_name VARCHAR(128) NOT NULL DEFAULT '',
                data MEDIUMTEXT,
                created_by BIGINT,
                created_by_name VARCHAR(64) NOT NULL DEFAULT '',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                KEY idx_form (form_id),
                KEY idx_created (created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 表单对外发布（2026-10-11）：提交来源 —— 'admin' 后台内部试填 / 'public' 公开链接提交。
        // 为什么需要：同一张表单两种入口的提交混在一张表里，B 端看记录时必须能区分
        // 「同事在后台点的提交」与「外部用户填的」，否则无法判断这条数据能不能信。
        if (!hasColumn("lowcode_records", "source")) {
            Db.exec("ALTER TABLE lowcode_records ADD COLUMN source VARCHAR(8) NOT NULL DEFAULT 'admin'");
        }
        // 匿名提交的 IP 哈希（2026-10-12）：只存 HmacSHA256 前 16 位，与 analytics 同口径（见 EventRecorder.ipHash）。
        // 为什么需要：公开提交端点**没有会话**，节流与「每人限填一次」只能靠 IP 落库判定。
        // 存哈希不存明文是隐私底线 —— 表单内容可能是报名信息，配上一份 IP 明文就是一份可定位的画像。
        if (!hasColumn("lowcode_records", "ip_hash")) {
            Db.exec("ALTER TABLE lowcode_records ADD COLUMN ip_hash CHAR(16) NULL");
        }
        // 节流/判重都要按 (表单, IP哈希, 时间窗) 查，缺索引就是每次提交全表扫 —— 公开端点又是匿名可打的，
        // 没有索引等于把「扫全表」变成一个谁都能触发的慢查询入口。
        if (!hasIndex("lowcode_records", "idx_throttle")) {
            Db.exec("ALTER TABLE lowcode_records ADD KEY idx_throttle (form_id, ip_hash, created_at)");
        }
        // ---- C 端注册邀请码（只增不改）：max_uses 为可注册次数上限，超出不可再用 ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS invite_codes (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                code VARCHAR(32) NOT NULL UNIQUE,
                max_uses INT NOT NULL DEFAULT 1,
                used_count INT NOT NULL DEFAULT 0,
                revoked TINYINT NOT NULL DEFAULT 0,
                remark VARCHAR(255) NOT NULL DEFAULT '',
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- B 端文档编辑：正文就是 .docx 原始字节，编辑器（SuperDoc）直接读写，不再做 HTML 往返 ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS documents (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                title VARCHAR(200) NOT NULL,
                content_docx LONGBLOB NOT NULL,
                size_bytes BIGINT NOT NULL DEFAULT 0,
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 老库补列：先加可空列（老行没有 DOCX），新写入一定会带值
        if (!hasColumn("documents", "content_docx")) {
            Db.exec("ALTER TABLE documents ADD COLUMN content_docx LONGBLOB NULL AFTER title");
        }
        // content_html 是旧的富文本列：先放开 NOT NULL，避免新写入被旧约束卡住；
        // 仅当表内确实没有数据时才删除该列 —— 有历史正文的库宁可留一列空字段，也不静默丢内容。
        if (hasColumn("documents", "content_html")) {
            Db.exec("ALTER TABLE documents MODIFY content_html LONGTEXT NULL");
            Map<String, Object> n = Db.queryOne("SELECT COUNT(*) AS n FROM documents");
            long rows = n == null ? 0 : ((Number) n.get("n")).longValue();
            if (rows == 0) Db.exec("ALTER TABLE documents DROP COLUMN content_html");
        }
        // ---- B 端笔记（只增不改）：Markdown 正文存 content_md，Notion 式笔记列表/编辑/查看 ----
        // doc_type 区分**文档类型**（note 普通笔记 / prd 产品需求文档）：两者字段、编辑器、接口完全一样，
        // 只是「在不同页面里、各看各的」。默认 'note' ⟹ 老数据自动归入笔记，无需回填。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS notes (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                doc_type VARCHAR(16) NOT NULL DEFAULT 'note',
                title VARCHAR(200) NOT NULL,
                content_md LONGTEXT NOT NULL,
                size_bytes BIGINT NOT NULL DEFAULT 0,
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_notes_type (doc_type, id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // doc_type 是后加的列：老库靠这两句补上（MySQL 没有 ADD COLUMN IF NOT EXISTS，先查再 ALTER，重启幂等）
        if (!hasColumn("notes", "doc_type")) {
            Db.exec("ALTER TABLE notes ADD COLUMN doc_type VARCHAR(16) NOT NULL DEFAULT 'note'");
        }
        // ⚠️ 索引必须单独守护：上面的 ALTER 只补列不补索引，而 CREATE TABLE IF NOT EXISTS 对已存在的表是空操作，
        //    老库因此会永远少这条索引（列表页按 doc_type 过滤会退化成全表扫）。
        if (!hasIndex("notes", "idx_notes_type")) {
            Db.exec("ALTER TABLE notes ADD KEY idx_notes_type (doc_type, id)");
        }
        // ---- B 端协作画布（只增不改）：只存元数据，画布内容由协作服务(notelab-b/collab)的 SQLite 持有。
        //      room_id 为 16 位 hex 随机串，前端用它拼协作 ws 地址与页面参数；不复用、不顺序分配。
        //      engine 决定这个画布由哪套引擎渲染（tldraw | excalidraw）：两套实现的文档格式不通用，
        //      所以引擎是**画布级**属性、建好即固定（要换引擎就新建一个画布）。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS canvas_doc (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                room_id CHAR(16) NOT NULL,
                title VARCHAR(200) NOT NULL,
                engine VARCHAR(16) NOT NULL DEFAULT 'tldraw',
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uk_canvas_room (room_id),
                KEY idx_canvas_updated (updated_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // engine 是后加的列：老库靠这一句补上（MySQL 没有 ADD COLUMN IF NOT EXISTS，先查再 ALTER，重启幂等）
        if (!hasColumn("canvas_doc", "engine")) {
            Db.exec("ALTER TABLE canvas_doc ADD COLUMN engine VARCHAR(16) NOT NULL DEFAULT 'tldraw'");
        }
        // ---- 协作画布协作者（画布级 ACL，2026-10-10）----
        // 方案 C：画布**列表对全部 B 端账户可见**，但「能打开 / 能改 / 能删」按画布逐块授权。
        // 创建者隐式持有 owner（不落本表），本表只存被邀请的协作者。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS canvas_collaborator (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                room_id CHAR(16) NOT NULL,
                user_id BIGINT NOT NULL,
                permission VARCHAR(8) NOT NULL DEFAULT 'view',
                invited_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                UNIQUE KEY uk_canvas_collab (room_id, user_id),
                KEY idx_canvas_collab_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- C 端游戏存档（只增不改）：按 user_id + game_code 唯一，data_json 存各游戏自有结构 ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_game_save (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                user_id BIGINT NOT NULL,
                game_code VARCHAR(32) NOT NULL,
                data_json MEDIUMTEXT NOT NULL,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uk_user_game (user_id, game_code),
                KEY idx_game (game_code)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- 练习实践（2026-10-14，只增不改）：记录每条练习题的解答（Markdown 正文） ----
        // 为什么不进 ui_config：这是**运行数据**（随记录条数无限增长），且「删一条」不该重写整份配置 ——
        // 与 lowcode_records 同一个判据（见 LowCodeController 类注释的「两套存储，别混」）。
        // type 存的是语言码（js/ts/java/…），多选筛选直接走 IN + idx_practice_type。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS practice_record (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                title VARCHAR(200) NOT NULL,
                type VARCHAR(32) NOT NULL DEFAULT '',
                content LONGTEXT,
                created_by BIGINT NULL,
                created_by_name VARCHAR(64) NOT NULL DEFAULT '',
                updated_by BIGINT NULL,
                updated_by_name VARCHAR(64) NOT NULL DEFAULT '',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY idx_practice_type (type),
                KEY idx_practice_updated (updated_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- 练习实践 · 编辑器插图（2026-10-14，只增不改）----
        // 图为什么不放文件系统：放盘要额外改 nginx location + 部署脚本保证目录存在 + 备份时单独处理，
        // 三处都会忘；落库则 mysqldump（cron 0 3 那条）天然一起备份，也不需要动公网入口。
        // 正文里只留短 URL（/api/practice/images/{id}），避免把 base64 塞进 Markdown ——
        // textarea 里一个几十万字符的 data URL 会让编辑器直接卡住。
        // ⚠️ 只增不删：删记录**不**级联删图（同一张图可能被多条记录引用），孤儿图暂不回收。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS practice_image (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                mime VARCHAR(64) NOT NULL DEFAULT 'image/png',
                size_bytes INT NOT NULL DEFAULT 0,
                data MEDIUMBLOB NOT NULL,
                created_by BIGINT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // ---- 练习实践 · 发布到博客所需的字段（2026-10-14）----
        // 对齐博客仓 src/content/solutions 的 frontmatter（见 astro-blog-fuwari/docs/solutions-convention.md）：
        // module/chapter/order_no/slug_name 四项拼出**文件名与 URL**，缺一项就归到聚合页的「独立分组」。
        // ⚠️ module 与已有的 type **不是一个东西**：type 是语言码（js/ts/java），
        //    module 是学习路线模块前缀（algo/typescript/js/react/…）；同一门语言可能横跨多个模块。
        // ⚠️ 列名用 order_no 而不是 order —— order 是 SQL 保留字，写进 INSERT 就得处处加反引号。
        if (!hasColumn("practice_record", "module")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN module VARCHAR(32) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("practice_record", "chapter")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN chapter VARCHAR(8) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("practice_record", "order_no")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN order_no INT NOT NULL DEFAULT 0");
        }
        if (!hasColumn("practice_record", "slug_name")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN slug_name VARCHAR(120) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("practice_record", "difficulty")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN difficulty VARCHAR(8) NOT NULL DEFAULT '中等'");
        }
        if (!hasColumn("practice_record", "tags")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN tags VARCHAR(255) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("practice_record", "description")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN description VARCHAR(500) NOT NULL DEFAULT ''");
        }
        // 发布态：发布过什么、什么时候发的、对应哪次 commit。
        // 没有这三列就无法回答「这条改完再点发布，是覆盖原来的还是又发一篇」——重复发布正是要防的事。
        if (!hasColumn("practice_record", "published_at")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN published_at DATETIME NULL");
        }
        if (!hasColumn("practice_record", "published_slug")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN published_slug VARCHAR(200) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("practice_record", "published_commit")) {
            Db.exec("ALTER TABLE practice_record ADD COLUMN published_commit VARCHAR(64) NOT NULL DEFAULT ''");
        }
        // ---- 练习实践 · 插图的「公开名」（2026-10-15）----
        // 改接口驱动后，插图不再导出到博客 public/，而是由 Java 直出。直出就需要一个**公开可枚举的键**：
        // 用自增 id 当键会让任何人顺着 /public/images/1,2,3… 把**未发布**记录的图也拉走
        // （图存的是库里的成品，未发布的草稿也在同一张表）。
        // 所以只有**发布动作**才会给它写上 public_name（形如 <slug>-1.png），
        // 公开接口只按 public_name 查 —— 没发布过的图 public_name 是空串，永远查不到。
        // ⚠️ 只增不删：改 slug 重新发布时旧名会留下来（旧链接不失效），这是刻意的。
        if (!hasColumn("practice_image", "public_name")) {
            Db.exec("ALTER TABLE practice_image ADD COLUMN public_name VARCHAR(200) NOT NULL DEFAULT ''");
        }
        if (!hasIndex("practice_image", "idx_pub_name")) {
            Db.exec("ALTER TABLE practice_image ADD KEY idx_pub_name (public_name)");
        }
        // ---- B/C 拆分阶段2：TRPG 数据归属补列（只增不改；MySQL 无 ADD COLUMN IF NOT EXISTS，先查 information_schema 再 ALTER，重启幂等） ----
        if (!hasColumn("trpg_playthroughs", "scope")) {
            Db.exec("ALTER TABLE trpg_playthroughs ADD COLUMN scope CHAR(1) NOT NULL DEFAULT 'b'");
        }
        // ---- 权限：受限接口（仅超管）从散落常量变成数据（2026-10-09）----
        // 背景：RESTRICTED_PREFIXES 此前只被 syncUserApiPerms 用来「不自动发码」，
        // PermGuard 不校验它、setRoleRoutes 也不拦它 —— 于是超管在「分配路由」里给自建角色
        // 勾上 api:/api/c-admin/users，那个角色真的能读写 C 端用户管理（那几个 Controller 自带零校验）。
        // 落成列之后：启动回填 → 树里显示锁标记且禁勾 → setRoleRoutes 拒绝授予 → denyReason 兜底拦截。
        if (!hasColumn("perm_routes", "super_only")) {
            Db.exec("ALTER TABLE perm_routes ADD COLUMN super_only TINYINT NOT NULL DEFAULT 0");
        }
        // ---- B/C 权限分流（2026-10-09）：路由归属哪一端 ----
        // 背景：perm_routes 是 B/C 混装的（启动时把所有 SpringMVC 路由都 upsert 进来，
        // 包括 /api/c/auth、/api/c/game 这些 C 端接口），于是 B 端「角色组管理 → 分配路由」里
        // 也能勾到 C 端接口 —— 但 C 端是另一套身份体系（c_users），勾了也约束不到任何人，
        // 只是把分配树弄脏、让管理员分不清哪些是自己该管的。
        // side='b'（默认，存量行全是 B 端）/ 'c'（/api/c/**，判定见 common/PermSide）。
        // ⚠️ 存量 /api/c/** 行的 side 会在下次启动时被 upsert 纠正为 'c'，不需要手工刷数据。
        if (!hasColumn("perm_routes", "side")) {
            Db.exec("ALTER TABLE perm_routes ADD COLUMN side CHAR(1) NOT NULL DEFAULT 'b'");
        }
        if (!hasIndex("trpg_playthroughs", "idx_trpg_p_scope_user")) {
            Db.exec("ALTER TABLE trpg_playthroughs ADD KEY idx_trpg_p_scope_user (scope, user_id)");
        }
        if (!hasColumn("trpg_scenarios", "published")) {
            Db.exec("ALTER TABLE trpg_scenarios ADD COLUMN published TINYINT NOT NULL DEFAULT 0");
        }
        // ---- 架构守护台 ArchGuard：跨仓依赖扫描快照（只增不改，供 M3 可视化页面画趋势） ----
        Db.exec("""
            CREATE TABLE IF NOT EXISTS arch_scan_runs (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                node_count INT NOT NULL DEFAULT 0,
                edge_count INT NOT NULL DEFAULT 0,
                cycle_count INT NOT NULL DEFAULT 0,
                violation_count INT NOT NULL DEFAULT 0,
                error_count INT NOT NULL DEFAULT 0,
                warn_count INT NOT NULL DEFAULT 0,
                build_ms INT NOT NULL DEFAULT 0,
                created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                KEY idx_arch_run_created (created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS arch_scan_cycles (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                run_id BIGINT NOT NULL,
                member_seq INT NOT NULL,
                member VARCHAR(255) NOT NULL,
                KEY idx_arch_cycle_run (run_id, member)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS arch_scan_violations (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                run_id BIGINT NOT NULL,
                rule_id VARCHAR(64) NOT NULL,
                level VARCHAR(16) NOT NULL,
                from_module VARCHAR(255) NOT NULL,
                to_module VARCHAR(255) NOT NULL,
                KEY idx_arch_vio_run (run_id),
                KEY idx_arch_vio_rule (rule_id, level)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");

        // ---- 博客文章统计（2026-10-15）----
        // 为什么要两张表：浏览数按访客去重，而「谁看过」没法压进一个计数里 ——
        // 得把 (slug, visitor_id) 记下来：在表里就是老访客、不在就是新访客。
        // ⚠️ 去重表随「文章数 × 访客数」增长（202 篇 × N 人），这是去重口径的固有代价；
        //    现在是几十 KB 的量级，不值得为它提前上布隆过滤器。
        // ⚠️ visitor_id 是**前端 localStorage 里的随机串**，不是身份标识、不关联任何账号 ——
        //    它只用来「同一个人别重复计数」。用户清掉存储就再算一个新访客：宁可多算，不误判同一人。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS blog_article_stat (
                slug VARCHAR(200) PRIMARY KEY,
                views BIGINT NOT NULL DEFAULT 0,
                last_view_at DATETIME NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS blog_article_visitor (
                slug VARCHAR(200) NOT NULL,
                visitor_id VARCHAR(64) NOT NULL,
                first_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (slug, visitor_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 文章的改动记录（admin「文章记录」页展示）。
        // ⚠️ 只记**经过后台系统**的改动：博客仓里的 md 同样可以直接编辑/提交（现在就是这么维护的），
        //    那些不会进这张表。这是「后台记录」这个口径的必然结果，页面上要写明 ——
        //    想要全覆盖得改读 git log。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS blog_article_log (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                slug VARCHAR(200) NOT NULL,
                action VARCHAR(16) NOT NULL,
                title VARCHAR(200) NOT NULL DEFAULT '',
                detail VARCHAR(500) NOT NULL DEFAULT '',
                created_by BIGINT NULL,
                created_by_name VARCHAR(64) NOT NULL DEFAULT '',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                KEY idx_blog_log_slug (slug, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");

        // ---- 博客部署任务（2026-10-16，P2）----
        // admin 发布后触发的**服务器本地构建**（ops/deploy-ssr.sh，实测构建 80 秒）。
        // 为什么落库而不是只放内存：① 构建要 1–2 分钟，刷新页面/换个人看都要看到同一个进度；
        // ② 失败原因（脚本尾部输出）必须留痕，否则「点了没反应」无从排查；
        // ③ JVM 重启会让内存里的 job 消失而库里那行还在 —— 启动时清残（见 BlogDeployDao.abortStaleJobs）。
        Db.exec("""
            CREATE TABLE IF NOT EXISTS blog_deploy_job (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                trigger_by BIGINT NULL,
                trigger_by_name VARCHAR(64) NOT NULL DEFAULT '',
                trigger_kind VARCHAR(16) NOT NULL DEFAULT 'manual',
                commit_hash VARCHAR(64) NOT NULL DEFAULT '',
                verify_path VARCHAR(300) NOT NULL DEFAULT '',
                status VARCHAR(16) NOT NULL DEFAULT 'queued',
                exit_code INT NULL,
                probe_code INT NULL,
                duration_ms BIGINT NULL,
                log_tail TEXT NULL,
                queued_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                started_at DATETIME NULL,
                finished_at DATETIME NULL,
                KEY idx_blog_deploy_status (status, id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 任务类型（2026-10-16 加）：deploy = 构建发布；reindex = 只重建站内搜索索引
        // （题解是运行时渲染，构建产物里没有它们，得单独抓 SSR HTML 再喂 pagefind）。
        // 分开记的理由见 BlogDeployDao.countActiveDeploys：「部署期间不许改文章」不该被索引任务挡住。
        if (!hasColumn("blog_deploy_job", "job_kind")) {
            Db.exec("ALTER TABLE blog_deploy_job ADD COLUMN job_kind VARCHAR(16) NOT NULL DEFAULT 'deploy'");
        }
    }

    /** 列存在守护（information_schema）：存在返回 true */
    private static boolean hasColumn(String table, String column) {
        return Db.queryOne("SELECT 1 AS x FROM information_schema.columns "
                + "WHERE table_schema=DATABASE() AND table_name=? AND column_name=?", table, column) != null;
    }

    /** 索引存在守护（information_schema）：存在返回 true */
    private static boolean hasIndex(String table, String index) {
        return Db.queryOne("SELECT 1 AS x FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=?", table, index) != null;
    }

    // 建表语句与 /root/notelab/db.py 的 SCHEMA / ENGLISH_SCHEMA 逐条一致（仅 CREATE TABLE IF NOT EXISTS）。
    private static final String[] SCHEMA = {
            """
            CREATE TABLE IF NOT EXISTS users (
                id INT AUTO_INCREMENT PRIMARY KEY,
                username VARCHAR(50) NOT NULL UNIQUE,
                password_hash VARCHAR(255) NOT NULL,
                email VARCHAR(100) NULL UNIQUE,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
            """
            CREATE TABLE IF NOT EXISTS conversations (
                id INT AUTO_INCREMENT PRIMARY KEY,
                user_id INT NOT NULL,
                title VARCHAR(200) NOT NULL DEFAULT '新对话',
                model VARCHAR(100) NOT NULL DEFAULT 'deepseek-chat',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                INDEX idx_user (user_id),
                CONSTRAINT fk_conv_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
            """
            CREATE TABLE IF NOT EXISTS messages (
                id INT AUTO_INCREMENT PRIMARY KEY,
                conversation_id INT NOT NULL,
                role VARCHAR(20) NOT NULL,
                content MEDIUMTEXT NOT NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_conv (conversation_id),
                CONSTRAINT fk_msg_conv FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
            // 大模型用量账本（2026-10-20 接 DeepSeek 时加）：provider 只给"余额"、没有按天用量接口，
            // 所以「每天最多用多少」这个限额只能靠自己的账本算。每次调用后把响应里的 usage 落一行。
            // ⚠️ 只存 key 掩码（sk-972f7…1c97），不存明文 —— 否则这张表本身就是密钥泄露源。
            """
            CREATE TABLE IF NOT EXISTS llm_usage (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                at DATETIME(3) NOT NULL,
                model VARCHAR(64) NOT NULL DEFAULT '',
                key_mask VARCHAR(24) NOT NULL DEFAULT '',
                ok TINYINT NOT NULL DEFAULT 1,
                http_code INT NULL,
                prompt_tokens INT NOT NULL DEFAULT 0,
                completion_tokens INT NOT NULL DEFAULT 0,
                total_tokens INT NOT NULL DEFAULT 0,
                stream TINYINT NOT NULL DEFAULT 0,
                INDEX idx_llm_usage_at (at),
                INDEX idx_llm_usage_at_model (at, model)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
    };

    private static final String[] ENGLISH_SCHEMA = {
            """
            CREATE TABLE IF NOT EXISTS english_conversations (
                id INT AUTO_INCREMENT PRIMARY KEY,
                user_id INT NOT NULL,
                title VARCHAR(200) NOT NULL DEFAULT '新对话',
                scenario VARCHAR(50) NOT NULL DEFAULT 'free',
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                INDEX idx_en_user (user_id),
                CONSTRAINT fk_en_conv_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
            """
            CREATE TABLE IF NOT EXISTS english_messages (
                id INT AUTO_INCREMENT PRIMARY KEY,
                conversation_id INT NOT NULL,
                role VARCHAR(20) NOT NULL,
                content MEDIUMTEXT NOT NULL,
                correction MEDIUMTEXT NULL,
                error_note VARCHAR(500) NULL,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_en_conv (conversation_id),
                CONSTRAINT fk_en_msg_conv FOREIGN KEY (conversation_id) REFERENCES english_conversations(id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
    };

    /** 首次建表后种子示例工具（仅表为空时写入，幂等） */
    private static void seedToolsIfEmpty() {
        Map<String, Object> row = Db.queryOne("SELECT COUNT(*) AS n FROM tools");
        long n = row == null ? 0 : ((Number) row.get("n")).longValue();
        if (n > 0) return;
        Db.exec("INSERT INTO tools (name,icon,category,type,description,endpoint,config,enabled) VALUES (?,?,?,?,?,?,?,?)",
                "语音合成 TTS", "🔊", "语音", "api",
                "微软 edge-tts 神经音色朗读，NoteLab 英语页 /api/tts 已实际接入；可扩更多音色与语种",
                "/api/tts", "{\"provider\":\"edge-tts\",\"voice\":\"en-US-AriaNeural\"}", 1);
        Db.exec("INSERT INTO tools (name,icon,category,type,description,endpoint,config,enabled) VALUES (?,?,?,?,?,?,?,?)",
                "图像生成", "🎨", "生成", "api",
                "文本生成图像（DashScope 文生图服务示例条目，接入需在配置中补充 API 密钥引用）",
                "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis",
                "{\"model\":\"wanx2.1-t2i-turbo\",\"size\":\"1024*1024\"}", 0);
        Db.exec("INSERT INTO tools (name,icon,category,type,description,endpoint,config,enabled) VALUES (?,?,?,?,?,?,?,?)",
                "联网搜索", "🌐", "搜索", "api",
                "为对话提供实时联网检索能力（示例条目，可对接博查/Bing 等搜索 API）",
                "", "{\"provider\":\"bocha\",\"top_k\":5}", 0);
        Db.exec("INSERT INTO tools (name,icon,category,type,description,endpoint,config,enabled) VALUES (?,?,?,?,?,?,?,?)",
                "MCP 文件服务", "🔌", "MCP", "mcp",
                "Model Context Protocol 工具示例：本地文件系统读写（stdio 方式），供支持 MCP 的客户端挂载",
                "stdio://filesystem", "{\"command\":\"npx\",\"args\":[\"-y\",\"@modelcontextprotocol/server-filesystem\",\"/root/notelab-java/data\"]}", 0);
    }

    /**
     * 学习路线进度中心（study_modules / study_items / c_study_progress）。
     *
     * <p>B 端 /admin/study-modules 配置模块与章节；C 端 /learn 展示并提供游客(localStorage)
     * 与登录用户(MySQL + Redis)双轨进度追踪，登录后静默按并集合并。
     */
    private static void studyRoadmapSchema() {
        Db.exec("""
            CREATE TABLE IF NOT EXISTS study_modules (
                id           BIGINT AUTO_INCREMENT PRIMARY KEY,
                code         VARCHAR(64)  NOT NULL UNIQUE,
                title        VARCHAR(120) NOT NULL,
                group_name   VARCHAR(60)  NOT NULL DEFAULT '后端与运维',
                icon         VARCHAR(24)  NOT NULL DEFAULT '🧭',
                accent_color VARCHAR(24)  NOT NULL DEFAULT '#3b82f6',
                description  VARCHAR(500) NOT NULL DEFAULT '',
                overview_url VARCHAR(300) NOT NULL DEFAULT '',
                sort_order   INT          NOT NULL DEFAULT 0,
                enabled      TINYINT      NOT NULL DEFAULT 1,
                created_at   DATETIME     DEFAULT CURRENT_TIMESTAMP,
                updated_at   DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS study_items (
                id          BIGINT AUTO_INCREMENT PRIMARY KEY,
                module_id   BIGINT       NOT NULL,
                stage_name  VARCHAR(100) NOT NULL DEFAULT '基础阶段',
                item_key    VARCHAR(120) NOT NULL,
                title       VARCHAR(200) NOT NULL,
                article_url VARCHAR(400) NOT NULL DEFAULT '',
                est_minutes INT          NOT NULL DEFAULT 25,
                sort_order  INT          NOT NULL DEFAULT 0,
                enabled     TINYINT      NOT NULL DEFAULT 1,
                created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
                updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uk_module_item_key (module_id, item_key),
                KEY idx_module_sort (module_id, sort_order, id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_study_progress (
                id         BIGINT AUTO_INCREMENT PRIMARY KEY,
                c_user_id  BIGINT       NOT NULL,
                module_id  BIGINT       NOT NULL,
                item_id    BIGINT       NOT NULL,
                status     TINYINT      NOT NULL DEFAULT 0,
                note       VARCHAR(500) NOT NULL DEFAULT '',
                updated_at DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uk_user_item (c_user_id, item_id),
                KEY idx_user_module (c_user_id, module_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        Db.exec("""
            CREATE TABLE IF NOT EXISTS c_lang_progress (
                c_user_id     BIGINT     PRIMARY KEY,
                progress_json MEDIUMTEXT NOT NULL,
                updated_at    DATETIME   DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        // 统一内容模型补列（支持系统路线 + 编程语言统一管理，按节存正文/示例/随堂题）
        if (!hasColumn("study_modules", "module_kind")) {
            Db.exec("ALTER TABLE study_modules ADD COLUMN module_kind VARCHAR(20) NOT NULL DEFAULT 'roadmap'");
        }
        if (!hasColumn("study_modules", "runner")) {
            Db.exec("ALTER TABLE study_modules ADD COLUMN runner VARCHAR(32) NOT NULL DEFAULT 'none'");
        }
        if (!hasColumn("study_items", "source_type")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN source_type VARCHAR(20) NOT NULL DEFAULT 'admin'");
        }
        if (!hasColumn("study_items", "source_ref")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN source_ref VARCHAR(200) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("study_items", "content_md")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN content_md MEDIUMTEXT NULL");
        }
        if (!hasColumn("study_items", "code_sample")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN code_sample MEDIUMTEXT NULL");
        }
        if (!hasColumn("study_items", "code_lang")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN code_lang VARCHAR(32) NOT NULL DEFAULT ''");
        }
        if (!hasColumn("study_items", "quiz_json")) {
            Db.exec("ALTER TABLE study_items ADD COLUMN quiz_json MEDIUMTEXT NULL");
        }
        seedStudyRoadmapsIfEmpty();
    }

    private static void seedStudyRoadmapsIfEmpty() {
        Map<String, Object> row = Db.queryOne("SELECT COUNT(*) AS n FROM study_modules");
        long n = row == null ? 0 : ((Number) row.get("n")).longValue();
        if (n > 0) return;

        // 1. Go 强引导实战教程（17 篇完整同步博客 Go 学习路线）
        long goId = StudyRoadmapDao.createModule(
                "golang", "Go 从零到独立开发服务", "后端与运维", "🐹", "#00add8",
                "强引导实战教程：从 go mod、值语义、并发模型、pprof、标准库 HTTP 到鉴权缓存、毕业项目与独立挑战。",
                "/blog/golang-roadmap/", 10, true);
        String[][] goItems = {
                {"总览", "golang-00", "00 · 总览：Go 这条路怎么走", "/blog/posts/golang-roadmap-00-overview/", "15"},
                {"阶段一 · 地基与值语义", "golang-01", "01 · 环境与工具链：从 go mod 开始就走在队形里", "/blog/posts/golang-roadmap-01-toolchain/", "30"},
                {"阶段一 · 地基与值语义", "golang-02", "02 · 类型系统与值语义：Go 真正让人栽跟头的地方", "/blog/posts/golang-roadmap-02-value-semantics/", "35"},
                {"阶段一 · 地基与值语义", "golang-03", "03 · 接口与组合：没有 implements，面向对象换了个样子", "/blog/posts/golang-roadmap-03-interfaces-composition/", "35"},
                {"阶段一 · 地基与值语义", "golang-04", "04 · 错误处理：error 是值，不是异常", "/blog/posts/golang-roadmap-04-errors/", "30"},
                {"阶段二 · 并发编程", "golang-05", "05 · 并发（上）：goroutine 与 channel，先学会不泄漏", "/blog/posts/golang-roadmap-05-concurrency-goroutine/", "40"},
                {"阶段二 · 并发编程", "golang-06", "06 · 并发（下）：sync 与 context，把“能跑”变成“靠谱”", "/blog/posts/golang-roadmap-06-concurrency-sync-context/", "40"},
                {"阶段三 · 性能与 HTTP 服务", "golang-07", "07 · 内存与性能：先有数字，再谈优化", "/blog/posts/golang-roadmap-07-performance-pprof/", "35"},
                {"阶段三 · 性能与 HTTP 服务", "golang-08", "08 · 标准库实战：net/http、encoding/json、log/slog、flag", "/blog/posts/golang-roadmap-08-stdlib-http-json-log/", "35"},
                {"阶段三 · 性能与 HTTP 服务", "golang-09", "09 · 写一个 Web 服务：路由、中间件、统一错误、优雅关闭", "/blog/posts/golang-roadmap-09-web-service/", "45"},
                {"阶段四 · 生产级后端能力", "golang-10", "10 · 数据层：database/sql 的正确姿势", "/blog/posts/golang-roadmap-10-database/", "40"},
                {"阶段四 · 生产级后端能力", "golang-11", "11 · 测试与工程质量：table-driven、httptest、-race 与 CI", "/blog/posts/golang-roadmap-11-testing/", "35"},
                {"阶段四 · 生产级后端能力", "golang-14", "14 · 认证、鉴权与 API 安全：密码哈希、Token 中间件、RBAC 与限流", "/blog/posts/golang-roadmap-14-auth-security/", "45"},
                {"阶段四 · 生产级后端能力", "golang-15", "15 · 缓存、并发治理与容器部署：Redis、singleflight、errgroup 与 distroless", "/blog/posts/golang-roadmap-15-cache-concurrency-deploy/", "45"},
                {"阶段五 · 交付、演进与独立挑战", "golang-12", "12 · 毕业项目：用标准库写一个能上线的任务 API", "/blog/posts/golang-roadmap-12-project-task-api/", "90"},
                {"阶段五 · 交付、演进与独立挑战", "golang-13", "13 · 泛型与约束：Go 1.18+ 的类型参数", "/blog/posts/golang-roadmap-13-generics/", "35"},
                {"阶段五 · 交付、演进与独立挑战", "golang-16", "16 · 独立项目挑战：从零设计并交付短链与访问统计服务", "/blog/posts/golang-roadmap-16-independent-project/", "120"},
        };
        for (int i = 0; i < goItems.length; i++) {
            StudyRoadmapDao.createItem(goId, goItems[i][0], goItems[i][1], goItems[i][2], goItems[i][3],
                    Integer.parseInt(goItems[i][4]), (i + 1) * 10, true);
        }

        // 2. Docker 容器化部署路线（开箱示例，可在 Admin 自由增删改）
        long dockerId = StudyRoadmapDao.createModule(
                "docker", "Docker 与容器化部署", "后端与运维", "🐳", "#2496ed",
                "从镜像分层、数据卷、网络到 Compose 与生产排障，把前后端服务稳妥装进容器。",
                "/blog/docker-roadmap/", 20, true);
        String[][] dockerItems = {
                {"容器地基", "docker-00", "00 · 总览：容器化学习地图", "/blog/posts/docker-roadmap-00-overview/", "15"},
                {"容器地基", "docker-01", "01 · 第一个容器与生命周期", "/blog/posts/docker-roadmap-01-first-container/", "25"},
                {"容器地基", "docker-02", "02 · Dockerfile 与分层缓存优化", "/blog/posts/docker-roadmap-02-dockerfile-and-layers/", "35"},
                {"编排与上线", "docker-03", "03 · 数据持久化与容器网络", "/blog/posts/docker-roadmap-03-data-and-network/", "35"},
                {"编排与上线", "docker-04", "04 · Docker Compose 多服务编排", "/blog/posts/docker-roadmap-04-compose/", "40"},
                {"编排与上线", "docker-06", "06 · 生产部署、排障与安全基线", "/blog/posts/docker-roadmap-06-production-deploy/", "45"},
        };
        for (int i = 0; i < dockerItems.length; i++) {
            StudyRoadmapDao.createItem(dockerId, dockerItems[i][0], dockerItems[i][1], dockerItems[i][2], dockerItems[i][3],
                    Integer.parseInt(dockerItems[i][4]), (i + 1) * 10, true);
        }
    }
}
