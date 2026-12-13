package com.notelab.controller;

import com.notelab.infra.LlmException;
import com.notelab.service.LlmGateway;
import com.notelab.service.PermService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 管理端只读显示当前项目连接与授权别名。 */
@RestController
@RequestMapping("/api/admin/llm-platforms")
public class LlmPlatformsController {
    @GetMapping
    public ResponseEntity<Map<String, Object>> get(HttpServletRequest request) {
        Map<String, Object> me = AuthUtil.user(request);
        if (me == null) return AuthUtil.unauth();
        if (!PermService.isSuperAdmin(me)) {
            return ResponseEntity.status(403).body(Map.of("error", "需要超级管理员权限"));
        }

        boolean configured = LlmGateway.available();
        String alias = LlmGateway.DEFAULT_ALIAS;
        String translateAlias = LlmGateway.translateAlias();
        try {
            List<String> models = LlmGateway.refreshModels();
            return ResponseEntity.ok(Map.of("configured", configured, "defaultAlias", alias,
                    "translateAlias", translateAlias, "models", models, "error", ""));
        } catch (LlmException e) {
            return ResponseEntity.ok(Map.of("configured", configured, "defaultAlias", alias,
                    "translateAlias", translateAlias, "models", List.of(), "error", e.messageFull()));
        }
    }
}
