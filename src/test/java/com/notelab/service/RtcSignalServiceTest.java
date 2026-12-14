package com.notelab.service;

import com.notelab.service.RtcSignalService.SignalException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RtcSignalServiceTest {

    private final RtcSignalService service = new RtcSignalService();

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void createJoinSignalLeaveLifecycle() {
        Map<String, Object> created = service.createRoom("Chrome · Desktop");
        String code = String.valueOf(created.get("code"));
        String hostId = String.valueOf(created.get("peerId"));
        assertEquals(6, code.length());
        assertEquals("host", created.get("role"));
        assertEquals(1, service.activeRoomCount());

        // 支持小写与连字符容错
        String formatted = code.substring(0, 3).toLowerCase() + "-" + code.substring(3).toLowerCase();
        Map<String, Object> joined = service.joinRoom(formatted, "Safari · iPhone");
        String guestId = String.valueOf(joined.get("peerId"));
        assertEquals("guest", joined.get("role"));
        assertEquals("Chrome · Desktop", joined.get("peerName"));

        // 第三台设备加入应被 409 拒绝
        SignalException fullEx = assertThrows(SignalException.class, () -> service.joinRoom(code, "Third"));
        assertEquals(409, fullEx.status);

        // 信令在 guest 尚未连 SSE 时允许先入待投递队列，不报错
        assertDoesNotThrow(() -> service.forwardSignal(code, hostId, "offer", Map.of("sdp", "v=0...")));

        // 双方订阅 SSE
        SseEmitter hostEmitter = service.subscribe(code, hostId);
        SseEmitter guestEmitter = service.subscribe(code, guestId);
        assertNotNull(hostEmitter);
        assertNotNull(guestEmitter);

        // 非法类型与超大载荷被拦截
        SignalException badType = assertThrows(SignalException.class,
                () -> service.forwardSignal(code, guestId, "hack", Map.of("x", 1)));
        assertEquals(400, badType.status);

        String huge = "a".repeat(33 * 1024);
        SignalException tooBig = assertThrows(SignalException.class,
                () -> service.forwardSignal(code, guestId, "offer", Map.of("sdp", huge)));
        assertEquals(413, tooBig.status);

        // 访客离开后房间仍为房主保留，新访客可再次加入
        service.leaveRoom(code, guestId);
        assertEquals(1, service.activeRoomCount());
        assertDoesNotThrow(() -> service.joinRoom(code, "Second Guest"));

        // 房主离开后房间自动销毁
        service.leaveRoom(code, hostId);
        assertEquals(0, service.activeRoomCount());
    }

    @Test
    void normalizeCodeAndRateLimit() {
        assertEquals("AB23CD", RtcSignalService.normalizeCode(" ab2-3cd "));
        assertEquals("", RtcSignalService.normalizeCode("123"));
        assertEquals("", RtcSignalService.normalizeCode("AB$%CD"));

        for (int i = 0; i < 3; i++) {
            service.checkRateLimit("10.0.0.1", "test", 3);
        }
        SignalException limited = assertThrows(SignalException.class,
                () -> service.checkRateLimit("10.0.0.1", "test", 3));
        assertEquals(429, limited.status);
    }
}
