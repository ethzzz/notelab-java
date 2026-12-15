package com.notelab.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.AntPathMatcher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 接口级权限门禁：**默认拒绝**（没显式持有权限码就放行？不 —— 一律拦下）。
 *
 * <p>背景：此前 {@code perm_routes} 里的 {@code api:*} 权限码**只登记、不校验** —— 全仓唯一的
 * {@code WebMvcConfigurer} 只配了 CORS，没有拦截器；于是接口能否访问完全取决于「那个 Controller
 * 有没有手写 {@code isSuperAdmin} 判断」。实测同一个 user 角色账号：
 * GET /api/perm/overview → 403（手写了判断），GET /api/c-admin/users → 200（没写）。
 * 本类把这层补齐，让「勾了权限码」这件事**真正有约束力**。
 *
 * <p>判定顺序（见 {@link #denyReason}）：C 端前缀 → 会话基础端点 → 路由表未 loading 兜底 →
 * 路径匹配 → **仅超管（super_only）** → 权限码校验。**越具体者胜**（/api/perm/roles/{code} 优先于 /api/perm/roles）。
 *
 * <p>⚠️ 权限码**按 HTTP 方法拆分**（2026-10-10）：{@link #apiCode} —— 同一个 URL 的 GET 与 POST
 * 是两条独立权限码，管理界面可分别授权。
 *
 * <p>⚠️ 两处刻意的设计取舍：
 * <ol>
 *   <li>**路径匹配漏了就等于拒绝**（默认拒绝的字面含义）。所以新增 Controller 后必须重启，
 *       路由才会进 {@code perm_routes} —— 这与既有机制一致，不是新约束。</li>
 *   <li>**路由表读不到时放行**（fail-open，仅限这一处）。数据库不可用时业务本来就全挂，
 *       再让门禁把存活的请求闸掉只会让故障更难判断；反之若强行拒绝，一次 DB 抖动就全站 403。</li>
 * </ol>
 */
public final class PermGuard {

    private static final Logger log = LoggerFactory.getLogger(PermGuard.class);

    /**
     * C 端接口前缀。C 端是**另一套身份体系**（{@code c_users} 表 + Cookie {@code notelab_c_session}），
     * 与 B 端 {@code notelab_session} 互不互认 —— 所以 C 端接口一律不参与本次 B 端权限隔离，
     * 仍由各自的 Controller 自行判断。
     */
    public static final String C_ENDPOINT_PREFIX = "/api/c/";

    /**
     * 受限前缀：这些接口**只给 super_admin**，对应「用户管理系统」+ 界面配置。
     *
     * <p>⚠️ {@code /api/c-admin} 名字看着像 C 端，实际是 **B 端管理员管理 C 端用户**（对应页面
     * /c-users、/user/invites），别因为它以 c 开头就误放进 C 端豁免。
     *
     * <p>⚠️ 2026-10-09 起这份清单**不再是唯一的防线**：启动时由 {@link com.notelab.service.PermService}
     * 按它回填 {@code perm_routes.super_only}，之后由 {@link #denyReason} 强制拦截、
     * 由 PermController 拒绝授予。此前它只被用于"不自动发码"，而 {@code /api/c-admin}、
     * {@code /api/analytics}、{@code /api/ui-config} 三个前缀的 Controller **自带零超管校验** ——
     * 等于超管在「分配路由」里勾一下就能把这些能力给出去。
     */
    public static final List<String> RESTRICTED_PREFIXES = List.of(
            "/api/perm",        // 角色组 / 权限码 / 成员角色（对应 /perm 页面）
            "/api/c-admin",     // C 端用户管理与邀请码（对应 /c-users 页面）
            "/api/ui-config",   // 界面配置（对应 /ui 页面，可改全站菜单名/图标/背景）
            "/api/admin",       // 运维/开发类管理接口（含接口压测 /api/admin/stress-test），仅 super_admin
            "/api/analytics",   // 数据看板查询（PRD-P0 §6.3）：只有超管能看全站经营数据
            "/api/practice",    // 练习解答（原练习实践 / 博客文章生成）：解答直接对外发布，内容即公开
            "/api/blog"         // 博客管理（文章起草 / 文章记录）：会写博客仓库、触发 AI 起草、看全站内容数据
    );

    /**
     * 仅超管的**页面**路由。
     *
     * <p>为什么需要单独一份：{@link #RESTRICTED_PREFIXES} 判的是 api 路径（都是 {@code /api/} 开头
     * 或等值匹配），页面路径命不中它 —— 于是页面这一侧只剩「默认不发给普通角色」这一道，
     * 而默认权限那段只在「该角色一条权限都没有」时才写，**对已经配置过的角色完全不生效**。
     * 结果是：历史授权留在库里、普通角色照样看得到入口（2026-10-15 加博客管理时实测到这一点）。
     *
     * <p>标上 super_only 之后就会走和 api 完全相同的那条链路：
     * 启动回填 {@code perm_routes.super_only} → 从所有角色收回历史授予 → 权限树里显示 🔒
     * → {@code setRoleRoutes} 拒绝授予。权威仍是这份常量，改这里重启即生效。
     */
    public static final List<String> SUPER_ONLY_PAGES = List.of(
            "/practice",        // 练习解答（原「博客文章生成」）：一条记录直接对外发布
            "/blog-gen",        // 文章起草：写博客仓库 + 触发 AI 起草
            "/blog-articles",   // 文章记录：全站文章的浏览数与改动记录，属经营数据
            "/blog-deploy",     // 部署状态：能触发一次线上构建，等于能改线上内容
            "/llm-usage",       // 模型用量：大模型费用与每日限额（能改限额 = 能决定烧多少钱）
            "/llm-platforms",   // 模型与平台：能改别名/可选清单 = 能换掉所有人用的模型
            "/app-dashboard"    // 运动仪表盘（超管专属：与 nginx /_admin_super_auth 双层门禁对应）
    );

    /** 该页面路径是否仅超管可用 */
    public static boolean isSuperAdminOnlyPage(String pagePath) {
        return pagePath != null && SUPER_ONLY_PAGES.contains(pagePath);
    }

    /**
     * 公开端点前缀：**不参与任何权限校验** —— 匿名、任何 B 端角色、任何 C 端用户组都能访问。
     *
     * <p>目前只有低代码的对外表单（{@code /api/lowcode/public/**}）：它要发给外部用户填，
     * 那些人根本没有 NoteLab 账号。注意这与 {@link #SESSION_ENDPOINTS} 不是一回事 ——
     * 后者是「登录了就能用」，这里是「不登录也要能用」。
     *
     * <p>⚠️ 加进来的端点**必须自带防护**：无会话写入口等于对全网开放，所以
     * {@code LowCodeController} 里配了 IP 节流 + 服务端字段校验，两者缺一不可。
     */
    public static final List<String> PUBLIC_PREFIXES = List.of(
            "/api/lowcode/public",      // 表单对外发布：取定义 / 匿名提交（自带 IP 节流 + 字段校验）
            "/api/learning/public",     // 编程学习：C 端 /learn 未登录可看（只读，无写风险，故不需节流）
            "/api/practice/public",     // 练习实践：博客解答页运行时拉取（只读，且只出已发布内容）
            "/api/blog/public",         // 博客文章浏览数：读者浏览器匿名上报 + 批量读取（自带白名单 + 节流）
            // 草稿预览：博客的 SSR 进程**匿名**来取（它没有 B 端会话），所以只能靠「不可猜的 token + 30 分钟 TTL」
            // 授权 —— 见 BlogPreviewService。⚠️ 加了这一条，POST /api/blog/preview 也不再被门禁拦，
            // 那个接口在 Controller 里自带登录判断（AuthUtil），安全边界没有变。
            "/api/blog/preview",
            // ---- C 端「公开只读内容」（2026-10-21 补）----
            // 这些原本只靠 CPermGuard 的 fail-open 兜着：C 端用户一旦被分进某个用户组并配了权限码，
            // 就会被按组校验，而「给谁看背景图 / 已发布的游戏内容」根本不是一种权限 —— 语义上必须放行。
            "/api/c/config",            // 外壳首屏配置（背景图等），登录前就要用，只读
            "/api/c/spire/content",     // 爬塔已发布内容快照（匿名也要能玩）
            "/api/c/loot/content",      // 摸金已发布内容快照
            "/api/c/game/access",       // 哪些游戏需要登录：游戏页据此决定挂不挂登录墙
            "/api/c/study/catalog",     // C 端学习路线公开目录（匿名/登录均只读）
            "/api/c/study/items",       // C 端学习单节正文公开只读（按需加载 + Redis 缓存）
            "/api/c/rtc"                // C 端 WebRTC P2P 快传信令（免登录可用；自带房间上限 + IP 节流 + 32KB 载荷校验）
    );

    /** 该 api 路径是否是公开端点（精确等于该前缀，或位于其下） */
    public static boolean isPublic(String apiPath) {
        if (apiPath == null) return false;
        for (String p : PUBLIC_PREFIXES) {
            if (apiPath.equals(p) || apiPath.startsWith(p + "/")) return true;
        }
        return false;
    }

    /**
     * 会话基础端点：任何**已登录**用户都必须能访问，否则连登录、钱包、菜单都走不通。
     * 它们自身的安全性由对应 Controller 的 {@code AuthUtil.user(request) == null} 保证（未登录 → 401），
     * 这里不能再叠一层权限码门槛。
     */
    public static final Set<String> SESSION_ENDPOINTS = Set.of(
            "/api/login", "/api/logout", "/api/me", "/api/register",
            "/api/auth/verify", "/api/menu",
            "/api/health/llm",  // 大模型可用性：任何登录用户都要能查，否则前端无法提示"已降级为本地判分"
            "/api/dashboard"    // 仪表盘聚合（对应 /dashboard 落地页）：基础壳数据，按权限码发放会让新角色打开一片空白
    );

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    /** 已登记的 api 路径 pattern（含 {var}），懒加载 + 启动时由 PermService 显式刷新 */
    private static volatile List<String> apiPatterns;
    /** 其中「仅超管」的那些（perm_routes.super_only=1）：**一律不给非超管**，哪怕角色持有该权限码 */
    private static volatile Set<String> superOnlyPatterns = Set.of();
    /** B 端路由数据源（由 Bootstrap 注入，保持 common 包零 dao 依赖） */
    private static volatile Supplier<List<Map<String, Object>>> routeSupplier = List::of;

    private PermGuard() {}

    public static void setRouteSupplier(Supplier<List<Map<String, Object>>> supplier) {
        routeSupplier = supplier == null ? List::of : supplier;
    }

    /** 该 api 路径是否属受限（精确等于该前缀，或位于其下；避免误伤 /api/ui-configuration 这类未来路径） */
    public static boolean isRestricted(String apiPath) {
        if (apiPath == null) return false;
        for (String p : RESTRICTED_PREFIXES) {
            if (apiPath.equals(p) || apiPath.startsWith(p + "/")) return true;
        }
        return false;
    }

    /** 该 path（含 {var} pattern）是否被标记为仅超管 */
    public static boolean isSuperOnly(String pattern) {
        return pattern != null && superOnlyPatterns.contains(pattern);
    }

    /** perm_routes.super_only 的宽类型判定（Integer/Boolean/String 都可能来自不同驱动） */
    public static boolean isTruthyFlag(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v);
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    /** 从 perm_routes 重新加载 api 路径表。读库失败时**保留原值**（不清空），避免抖动把站点闸死。 */
    public static void reload() {
        List<String> loaded = new ArrayList<>();
        Set<String> superOnly = new HashSet<>();
        try {
            // ⚠️ 只加载 side='b'：C 端接口（/api/c/**）归 CPermGuard 管，
            //    混进来虽然被下面的 C_ENDPOINT_PREFIX 豁免挡着、行为不变，
            //    但会让「B 端门禁认识哪些接口」这件事变得含糊（日志里也会数错）。
            for (Map<String, Object> r : routeSupplier.get()) {
                if (!"api".equals(String.valueOf(r.get("kind")))) continue;
                String p = String.valueOf(r.get("path"));
                if (p == null || p.isEmpty()) continue;
                loaded.add(p);
                if (isTruthyFlag(r.get("super_only"))) superOnly.add(p);
            }
        } catch (Exception e) {
            log.warn("加载 perm_routes 失败，接口门禁维持原路由表（不清空）：{}", e);
            return;
        }
        apiPatterns = List.copyOf(loaded);
        superOnlyPatterns = Set.copyOf(superOnly);
        log.info("接口门禁已加载 {} 条 api 路由（其中仅超管 {} 条），受限前缀 {} 个",
                loaded.size(), superOnly.size(), RESTRICTED_PREFIXES.size());
    }

    private static List<String> patterns() {
        List<String> p = apiPatterns;
        if (p == null) {
            synchronized (PermGuard.class) {
                if (apiPatterns == null) reload();
                p = apiPatterns;
            }
            return p == null ? List.of() : p;
        }
        return p;
    }

    /**
     * 判定是否拒绝该请求。
     *
     * @param path       应用内路径（如 /api/c-admin/users）
     * @param method     HTTP 方法（GET/POST/…）。⚠️ 2026-10-10 起权限码**按方法拆分**：
     *                   同一个 URL 的 GET 与 POST 是两条独立权限码，可分别授权
     * @param routeCodes 该角色当前持有的权限码集合（可能含 page:*，这里只看 api:*）
     * @return null 表示放行；非 null 是拒绝原因（写进 403 响应体，便于排障而不是干巴巴一个 403）
     */
    public static String denyReason(String path, String method, Set<String> routeCodes) {
        if (path == null || path.isEmpty()) return "路径为空";
        String clean = normalize(path);

        // C 端体系：不参与 B 端权限隔离
        if (clean.startsWith(C_ENDPOINT_PREFIX)) return null;
        // 公开端点：对外表单要发给没有账号的人，任何身份都不该被门禁拦（安全性由 Controller 自己保证）
        if (isPublic(clean)) return null;
        // 会话基础：任何登录用户都放行
        if (SESSION_ENDPOINTS.contains(clean)) return null;

        List<String> ps = patterns();
        if (ps.isEmpty()) return null;   // 路由表没加载出来：走 fail-open，别把整站闸死

        List<String> hits = new ArrayList<>();
        for (String p : ps) {
            if (MATCHER.match(p, clean)) hits.add(p);
        }
        if (hits.isEmpty()) {
            return "该接口未在权限路由表登记：" + clean;
        }
        // 越具体的 pattern 越优先（/api/perm/roles/{code} 胜过 /api/perm/roles）
        hits.sort(MATCHER.getPatternComparator(clean));
        String best = hits.get(0);
        // 仅超管的接口：**不看权限码**，非超管一律拒绝。
        // 能走到这里的一定不是超管（ApiPermInterceptor 已在上游短路），所以直接拒。
        // 这是兜底：即便有人把 super_only 的码写进 perm_role_routes（历史数据 / 手工 SQL），也照样拦得住。
        if (isSuperOnly(best)) {
            return "该接口仅超级管理员可访问（" + best + "）";
        }
        String code = apiCode(method, best);
        if (routeCodes != null && routeCodes.contains(code)) return null;
        // 没写 method 的 handler（如 Spring 的 /error）登记为 ANY，它对所有方法都适用 ——
        // 少了这条兜底，将来有人加一个 @RequestMapping 不指定方法的接口，就会全员 403 且极难排查。
        if (routeCodes != null && routeCodes.contains(apiCode(ANY_METHOD, best))) return null;
        return "无权访问该接口（缺少权限码 " + code + "）";
    }

    /** 未指定 HTTP 方法的 handler 用的占位方法名（对所有方法都适用） */
    public static final String ANY_METHOD = "ANY";

    /**
     * API 权限码格式：{@code api:<METHOD>:<path>}（如 {@code api:GET:/api/canvas}）。
     *
     * <p>⚠️ 2026-10-10 之前是 {@code api:<path>}，method 拼成 {@code "GET|POST"} 塞在**同一条**路由里 ——
     * 管理界面上只能整条勾，要么全给要么全不给，没法「只允许查、不允许改」。
     * 现在一方法一码，GET 与 POST 是两个可分别授权的条目（含 C 端，两端共用本格式）。
     *
     * <p>格式上是可解析的：方法名不会含 {@code /}，而 path 一定以 {@code /} 开头 —— 所以
     * {@code api:} 之后的第一个 {@code :} 就是方法与路径的分界。{@code PermService} 的口径迁移依赖这一点。
     */
    public static String apiCode(String method, String path) {
        String m = method == null || method.isBlank() ? ANY_METHOD : method.trim().toUpperCase(java.util.Locale.ROOT);
        return "api:" + m + ":" + path;
    }

    /** 旧格式（method 混在同一条里）的 api 码前缀：{@code api:/…}。仅用于口径迁移的识别 */
    public static final String LEGACY_API_PREFIX = "api:/";

    private static String normalize(String path) {
        String p = path.trim();
        // 去尾部斜杠（/api/login/ 与 /api/login 同一回事），但保留根路径
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }
}
