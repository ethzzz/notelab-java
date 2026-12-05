package com.notelab.controller;

import com.notelab.common.Passwords;
import com.notelab.common.PermSide;
import com.notelab.dao.CUserDao;
import com.notelab.dao.Db;
import com.notelab.dao.InviteCodeDao;
import com.notelab.service.PermService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * B 端管理 C 用户（B/C 拆分阶段1）：前缀 /api/c-admin。
 * 全部要求 B 端登录（AuthUtil）；路由由 PermService 启动自动登记进 perm_routes。
 * 输出统一 Map 出口（RowUtil 键序，日期 yyyy-MM-dd HH:mm:ss）。
 */
@RestController
@RequestMapping("/api/c-admin")
public class CAdminController {

    private static final Pattern USERNAME_RE = Pattern.compile("[A-Za-z0-9_\\u4e00-\\u9fa5]{2,20}");
    private static final Pattern GROUP_CODE_RE = Pattern.compile("[a-z0-9_]{2,30}");
    private static final Set<String> VALID_STATUS = Set.of("active", "disabled");

    public static class CreateCUserReq { public String username; public String password; public String nickname = ""; public String group_code = "default"; }
    public static class UpdateCUserReq { public String nickname; public String group_code; public String status; }
    public static class PasswordReq { public String password; }
    public static class GroupReq { public String code; public String name; }
    public static class GroupRenameReq { public String name; }
    public static class CreateInviteReq { public Integer max_uses; public Integer count; public String remark = ""; }
    public static class AddMembersReq { public List<Long> user_ids; }
    public static class RoutesReq { public List<String> codes; }

    // ================= C 用户 =================

    /** 列表：q 模糊匹配 username/nickname，group_code 筛选，limit/offset 分页 + total（风格对齐 /api/perm/users） */
    @GetMapping("/users")
    public ResponseEntity<Map<String, Object>> listUsers(@RequestParam(required = false) String q,
                                                         @RequestParam(name = "group_code", required = false) String groupCode,
                                                         @RequestParam(defaultValue = "20") int limit,
                                                         @RequestParam(defaultValue = "0") long offset,
                                                         HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        int l = Math.min(Math.max(limit, 1), 100);
        long off = Math.max(offset, 0);
        long total = CUserDao.countCUsersFiltered(q, groupCode);
        List<Map<String, Object>> items = CUserDao.listCUsersPaged(q, groupCode, l, off);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", total);
        body.put("limit", l);
        body.put("offset", off);
        return ResponseEntity.ok(body);
    }

    @PostMapping("/users")
    public ResponseEntity<Map<String, Object>> createUser(@RequestBody(required = false) CreateCUserReq req,
                                                          HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (req == null || req.username == null || req.password == null) {
            return ResponseEntity.status(400).body(Map.of("error", "用户名和密码不能为空"));
        }
        String username = req.username.trim();
        if (!USERNAME_RE.matcher(username).matches()) {
            return ResponseEntity.status(400).body(Map.of("error", "用户名需为 2-20 位字母/数字/下划线/中文"));
        }
        if (req.password.length() < 6) {
            return ResponseEntity.status(400).body(Map.of("error", "密码至少 6 位"));
        }
        String groupCode = req.group_code == null || req.group_code.isBlank() ? "default" : req.group_code.trim();
        if (CUserDao.getGroup(groupCode) == null) {
            return ResponseEntity.status(400).body(Map.of("error", "用户组不存在"));
        }
        if (CUserDao.getCUserByUsername(username) != null) {
            return ResponseEntity.status(409).body(Map.of("error", "用户名已存在"));
        }
        String nickname = req.nickname == null ? "" : req.nickname.trim();
        long uid;
        try {
            uid = CUserDao.createCUser(username, Passwords.hash(req.password), nickname, groupCode);
        } catch (Db.UniqueViolation e) {
            return ResponseEntity.status(409).body(Map.of("error", "用户名已存在"));
        }
        return ResponseEntity.ok(Map.of("ok", true, "id", uid));
    }

    /** 修改 nickname / group_code / status（字段缺省即不改） */
    @PutMapping("/users/{id}")
    public ResponseEntity<Map<String, Object>> updateUser(@PathVariable long id,
                                                          @RequestBody(required = false) UpdateCUserReq req,
                                                          HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        Map<String, Object> target = CUserDao.getCUserById(id);
        if (target == null) return ResponseEntity.status(404).body(Map.of("error", "用户不存在"));
        String nickname = null;
        String groupCode = null;
        String status = null;
        if (req != null) {
            if (req.nickname != null) nickname = req.nickname.trim();
            if (req.group_code != null && !req.group_code.isBlank()) {
                groupCode = req.group_code.trim();
                if (CUserDao.getGroup(groupCode) == null) {
                    return ResponseEntity.status(400).body(Map.of("error", "用户组不存在"));
                }
            }
            if (req.status != null && !req.status.isBlank()) {
                status = req.status.trim();
                if (!VALID_STATUS.contains(status)) {
                    return ResponseEntity.status(400).body(Map.of("error", "status 仅支持 active / disabled"));
                }
            }
        }
        if (nickname == null && groupCode == null && status == null) {
            return ResponseEntity.status(400).body(Map.of("error", "没有需要修改的字段"));
        }
        CUserDao.updateCUserFields(id, nickname, groupCode, status);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/users/{id}/reset-password")
    public ResponseEntity<Map<String, Object>> resetPassword(@PathVariable long id,
                                                             @RequestBody(required = false) PasswordReq req,
                                                             HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (req == null || req.password == null || req.password.length() < 6) {
            return ResponseEntity.status(400).body(Map.of("error", "密码至少 6 位"));
        }
        Map<String, Object> target = CUserDao.getCUserById(id);
        if (target == null) return ResponseEntity.status(404).body(Map.of("error", "用户不存在"));
        CUserDao.setCUserPassword(id, Passwords.hash(req.password));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @DeleteMapping("/users/{id}")
    public ResponseEntity<Map<String, Object>> deleteUser(@PathVariable long id, HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        Map<String, Object> target = CUserDao.getCUserById(id);
        if (target == null) return ResponseEntity.status(404).body(Map.of("error", "用户不存在"));
        CUserDao.deleteCUser(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ================= 用户组 =================

    @GetMapping("/groups")
    public ResponseEntity<Map<String, Object>> listGroups(HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        List<Map<String, Object>> items = PermService.listCGroupsWithCount();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", items.size());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/groups")
    public ResponseEntity<Map<String, Object>> createGroup(@RequestBody(required = false) GroupReq req,
                                                           HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (req == null || req.code == null || req.name == null) {
            return ResponseEntity.status(400).body(Map.of("error", "用户组编码和名称不能为空"));
        }
        String code = req.code.trim().toLowerCase();
        String name = req.name.trim();
        if (!GROUP_CODE_RE.matcher(code).matches()) {
            return ResponseEntity.status(400).body(Map.of("error", "用户组编码需为 2-30 位小写字母/数字/下划线"));
        }
        if (name.isEmpty() || name.length() > 20) {
            return ResponseEntity.status(400).body(Map.of("error", "用户组名称需为 1-20 字"));
        }
        if (!CUserDao.createGroup(code, name)) {
            return ResponseEntity.status(409).body(Map.of("error", "用户组编码已存在"));
        }
        return ResponseEntity.ok(Map.of("ok", true, "code", code));
    }

    @PutMapping("/groups/{code}")
    public ResponseEntity<Map<String, Object>> renameGroup(@PathVariable String code,
                                                           @RequestBody(required = false) GroupRenameReq req,
                                                           HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (CUserDao.getGroup(code) == null) return ResponseEntity.status(404).body(Map.of("error", "用户组不存在"));
        if (req == null || req.name == null || req.name.trim().isEmpty() || req.name.trim().length() > 20) {
            return ResponseEntity.status(400).body(Map.of("error", "用户组名称需为 1-20 字"));
        }
        CUserDao.updateGroupName(code, req.name.trim());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @DeleteMapping("/groups/{code}")
    public ResponseEntity<Map<String, Object>> deleteGroup(@PathVariable String code, HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if ("default".equals(code)) {
            return ResponseEntity.status(400).body(Map.of("error", "默认组 default 不可删除"));
        }
        if (CUserDao.getGroup(code) == null) return ResponseEntity.status(404).body(Map.of("error", "用户组不存在"));
        long n = CUserDao.countCUsersByGroup(code);
        if (n > 0) {
            return ResponseEntity.status(409).body(Map.of("error", "该用户组下仍有 " + n + " 名成员，不可删除"));
        }
        CUserDao.deleteGroup(code);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /**
     * 批量把用户加入当前用户组（按用户 ID）：
     * - 用户组不存在 → 404
     * - user_ids 空 / 非正整数 / 重复 → 过滤后忽略，重复仅计一次
     * - 不存在的 ID 进入 unknown_ids，不影响其余成员写入
     * - 已是本组成员的用户再写一次属于幂等更新
     * 返回 added（成功数）/ added_ids / unknown_ids（ID 不存在）/ invalid_ids（非正整数或 null）
     */
    @PostMapping("/groups/{code}/members")
    public ResponseEntity<Map<String, Object>> addMembers(@PathVariable String code,
                                                          @RequestBody(required = false) AddMembersReq req,
                                                          HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (CUserDao.getGroup(code) == null) return ResponseEntity.status(404).body(Map.of("error", "用户组不存在"));
        if (req == null || req.user_ids == null || req.user_ids.isEmpty()) {
            return ResponseEntity.status(400).body(Map.of("error", "请至少提供一个用户 ID"));
        }
        Set<Long> seen = new LinkedHashSet<>();
        List<Long> valid = new ArrayList<>();
        List<Long> invalid = new ArrayList<>();
        for (Long id : req.user_ids) {
            if (id == null || id <= 0) { invalid.add(id); continue; }
            if (!seen.add(id)) continue;
            valid.add(id);
        }
        List<Long> existing = CUserDao.listExistingIds(valid);
        Set<Long> existingSet = new HashSet<>(existing);
        List<Long> unknown = valid.stream().filter(v -> !existingSet.contains(v)).collect(Collectors.toList());
        int count = CUserDao.setGroupForUsers(existing, code);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("added", (long) count);
        body.put("added_ids", existing);
        body.put("unknown_ids", unknown);
        body.put("invalid_ids", invalid);
        return ResponseEntity.ok(body);
    }

    // ================= C 端用户组的路由权限（与 B 端角色组完全分离） =================

    /**
     * C 端权限总览：C 端路由清单（{@code side='c'}）+ 各用户组持有的权限码。
     *
     * <p>为什么单独一个接口而不是复用 {@code /api/perm/overview}：那一个是 **B 端**视角
     * （B 端角色 × B 端路由），这里管的是 C 端用户组 × C 端路由 —— 两套身份体系、两张持有表。
     * 混在一个接口里下发，前端又得靠前缀去猜哪些能用，迟早猜错。
     */
    @GetMapping("/perm/overview")
    public ResponseEntity<Map<String, Object>> permOverview(HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map<String, Object> g : PermService.listCGroupsWithCount()) {
            Map<String, Object> row = new LinkedHashMap<>(g);
            row.put("route_codes", PermService.cGroupRouteCodes(String.valueOf(g.get("code"))));
            groups.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("routes", PermService.listRoutes(PermSide.C));
        body.put("groups", groups);
        return ResponseEntity.ok(body);
    }

    /**
     * 给 C 端用户组分配路由（页面 + 接口）。
     *
     * <p>只接受 {@code side='c'} 的码：B 端路由码对 C 端用户没有任何约束力
     * （C 端是 {@code c_users} 体系，走 {@code CPermGuard}），收进来只是脏数据。
     * 与 B 端 {@code PermController#setRoleRoutes} 反向对称 —— 那边拒 C 端码，这边拒 B 端码。
     */
    @PostMapping("/groups/{code}/routes")
    public ResponseEntity<Map<String, Object>> setGroupRoutes(@PathVariable String code,
                                                             @RequestBody(required = false) RoutesReq req,
                                                             HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (CUserDao.getGroup(code) == null) {
            return ResponseEntity.status(404).body(Map.of("error", "用户组不存在"));
        }
        List<String> codes = req == null || req.codes == null ? List.of() : req.codes;
        Set<String> known = new LinkedHashSet<>();
        for (Map<String, Object> r : PermService.listRoutes(PermSide.C)) known.add((String) r.get("code"));
        List<String> valid = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        for (String c : codes) {
            if (c == null) continue;
            if (known.contains(c)) valid.add(c);
            else rejected.add(c);   // B 端码 / 已下线的码：不写库，明确回报
        }
        PermService.setCGroupRoutes(code, valid);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("count", valid.size());
        if (!rejected.isEmpty()) {
            body.put("rejected", rejected);
            body.put("notice", "已忽略 " + rejected.size() + " 条非 C 端权限码（B 端路由请到「角色组管理」分配）");
        }
        return ResponseEntity.ok(body);
    }

    // ================= C 端注册邀请码 =================

    /** 码表：去掉易混淆字符（0/O/1/I/L） */
    private static final char[] CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ".toCharArray();
    private static final SecureRandom RND = new SecureRandom();

    private static String randomCode() {
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) sb.append(CODE_ALPHABET[RND.nextInt(CODE_ALPHABET.length)]);
        return sb.toString();
    }

    /** 列表：q 模糊匹配码/备注，limit/offset 分页 + total */
    @GetMapping("/invite-codes")
    public ResponseEntity<Map<String, Object>> listInviteCodes(@RequestParam(required = false) String q,
                                                               @RequestParam(defaultValue = "20") int limit,
                                                               @RequestParam(defaultValue = "0") long offset,
                                                               HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        int l = Math.min(Math.max(limit, 1), 100);
        long off = Math.max(offset, 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", InviteCodeDao.listPaged(q, l, off));
        body.put("total", InviteCodeDao.countFiltered(q));
        body.put("limit", l);
        body.put("offset", off);
        return ResponseEntity.ok(body);
    }

    /** 生成：max_uses（单码可注册次数，默认 1）、count（批量数量，默认 1，上限 50）、remark */
    @PostMapping("/invite-codes")
    public ResponseEntity<Map<String, Object>> createInviteCodes(@RequestBody(required = false) CreateInviteReq req,
                                                                 HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        int maxUses = req != null && req.max_uses != null ? req.max_uses : 1;
        int count = req != null && req.count != null ? req.count : 1;
        String remark = req != null && req.remark != null ? req.remark.trim() : "";
        if (maxUses < 1 || maxUses > 10000) {
            return ResponseEntity.status(400).body(Map.of("error", "可注册次数需在 1-10000 之间"));
        }
        if (count < 1 || count > 50) {
            return ResponseEntity.status(400).body(Map.of("error", "单次生成数量需在 1-50 之间"));
        }
        if (remark.length() > 100) {
            return ResponseEntity.status(400).body(Map.of("error", "备注最长 100 字"));
        }
        Object idObj = me.get("id");
        Long createdBy = idObj instanceof Number n ? n.longValue() : null;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            // 唯一键碰撞（极低概率）时重摇，最多 5 次；仍失败则中止并返回已生成部分以外的错误
            Map<String, Object> row = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                String code = randomCode();
                if (InviteCodeDao.create(code, maxUses, remark, createdBy)) {
                    row = InviteCodeDao.getByCode(code);
                    break;
                }
            }
            if (row == null) {
                return ResponseEntity.status(500).body(Map.of("error", "邀请码生成失败，请重试"));
            }
            items.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("items", items);
        return ResponseEntity.ok(body);
    }

    /** 作废：已用次数保留，剩余次数立即不可再用 */
    @PostMapping("/invite-codes/{id}/revoke")
    public ResponseEntity<Map<String, Object>> revokeInviteCode(@PathVariable long id, HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (InviteCodeDao.getById(id) == null) return ResponseEntity.status(404).body(Map.of("error", "邀请码不存在"));
        InviteCodeDao.revoke(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }
}
