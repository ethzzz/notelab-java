package com.notelab.controller;

import com.notelab.service.RtcSignalService;
import com.notelab.service.RtcSignalService.SignalException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * C 端 WebRTC P2P 快传信令接口（免登录公开端点，已在 PermGuard.PUBLIC_PREFIXES 登记）。
 *
 * <p>基于 SSE（事件推送）+ HTTP POST（信令上行），复用现有 /api/ 的 nginx 反代与 SSE 通道，
 * 不新增 WebSocket 依赖、不改 nginx 配置、不额外占用服务器进程。
 */
@RestController
@RequestMapping("/api/c/rtc")
public class CRtcController {

    private final RtcSignalService signalService;

    public CRtcController(RtcSignalService signalService) {
        this.signalService = signalService;
    }

    public static class RoomReq {
        public String deviceName;
    }

    public static class SignalReq {
        public String peerId;
        public String type;
        public Object payload;
    }

    public static class LeaveReq {
        public String peerId;
    }

    @PostMapping("/rooms")
    public Map<String, Object> createRoom(@RequestBody(required = false) RoomReq req, HttpServletRequest request) {
        signalService.checkRateLimit(clientIp(request), "room", 30);
        return signalService.createRoom(req == null ? null : req.deviceName);
    }

    @PostMapping("/rooms/{code}/join")
    public Map<String, Object> joinRoom(
            @PathVariable String code,
            @RequestBody(required = false) RoomReq req,
            HttpServletRequest request) {
        signalService.checkRateLimit(clientIp(request), "room", 30);
        return signalService.joinRoom(code, req == null ? null : req.deviceName);
    }

    @GetMapping(value = "/rooms/{code}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(
            @PathVariable String code,
            @RequestParam String peerId,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        return signalService.subscribe(code, peerId);
    }

    @PostMapping("/rooms/{code}/signal")
    public Map<String, Object> signal(
            @PathVariable String code,
            @RequestBody SignalReq req,
            HttpServletRequest request) {
        signalService.checkRateLimit(clientIp(request), "signal", 240);
        signalService.forwardSignal(code, req.peerId, req.type, req.payload);
        return Map.of("ok", true);
    }

    @PostMapping("/rooms/{code}/leave")
    public Map<String, Object> leave(
            @PathVariable String code,
            @RequestBody(required = false) LeaveReq req,
            @RequestParam(required = false) String peerId) {
        String pid = (req != null && req.peerId != null && !req.peerId.isBlank()) ? req.peerId : peerId;
        signalService.leaveRoom(code, pid);
        return Map.of("ok", true);
    }

    @ExceptionHandler(SignalException.class)
    public ResponseEntity<Map<String, Object>> handleSignalError(SignalException ex) {
        return ResponseEntity.status(ex.status).body(Map.of("detail", ex.getMessage()));
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        String real = req.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) return real.trim();
        return req.getRemoteAddr();
    }
}
