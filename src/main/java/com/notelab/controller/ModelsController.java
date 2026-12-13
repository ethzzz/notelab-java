package com.notelab.controller;

import com.notelab.infra.LlmException;
import com.notelab.service.LlmGateway;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 聊天与竞技场使用当前项目被授权的模型别名。 */
@RestController
@RequestMapping("/api")
public class ModelsController {
    @GetMapping("/models")
    public ResponseEntity<Map<String, Object>> models(@RequestParam(required = false) String force,
                                                      HttpServletRequest request) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();

        List<String> ids;
        try {
            ids = "1".equals(force) ? LlmGateway.refreshModels() : LlmGateway.models();
        } catch (LlmException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.messageFull()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("models", ids);
        body.put("details", ids.stream().map(id -> Map.of("id", id, "provider", "model-gateway", "label", id)).toList());
        body.put("default", LlmGateway.DEFAULT_ALIAS);
        if (ids.isEmpty()) body.put("note", "请在 model-gateway 中为 NoteLab 项目授权模型别名");
        return ResponseEntity.ok(body);
    }
}
