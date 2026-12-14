package com.notelab.service;

import com.notelab.common.JsonUtil;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * C 端 WebRTC P2P 快传的纯内存信令服务（SSE + HTTP POST）。
 *
 * <p>职责刻意收窄到「极轻信令撮合」：
 * <ul>
 *   <li>房间号 6 位大写无歧义字母数字（去掉 0/O/1/I/L），每房严格最多 2 人（host + guest）。</li>
 *   <li>房主（host）与访客（guest）角色明确：访客加入后由房主作为 WebRTC initiator 发起 Offer，避免双端同时发 Offer 的 glare 冲突。</li>
 *   <li>每个 peer 拥有有界待投递队列（最多 64 条）：若一方在另一方 EventSource 刚建立前发了信号，上线瞬间按序补发，消除竞态丢包。</li>
 *   <li>不落数据库、不经服务器转发文件数据；空闲 15 分钟自动回收，每 25 秒发 SSE 心跳防止反向代理空闲断开。</li>
 * </ul>
 */
@Service
public class RtcSignalService {

    private static final Logger log = LoggerFactory.getLogger(RtcSignalService.class);

    private static final char[] CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();
    private static final int CODE_LEN = 6;
    private static final int MAX_ROOMS = 200;
    private static final int MAX_PENDING_PER_PEER = 64;
    private static final int MAX_SIGNAL_BYTES = 32 * 1024;
    private static final long ROOM_TTL_MS = TimeUnit.MINUTES.toMillis(15);
    private static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(20);
    private static final Set<String> ALLOWED_SIGNAL_TYPES = Set.of("offer", "answer", "ice", "renegotiate");

    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Room> rooms = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, IpWindow> rateLimits = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;

    public RtcSignalService() {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rtc-signal-housekeeper");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleAtFixedRate(this::sendHeartbeats, 25, 25, TimeUnit.SECONDS);
        this.scheduler.scheduleAtFixedRate(this::cleanupExpired, 60, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        for (Room room : rooms.values()) {
            room.closeAllEmitters();
        }
        rooms.clear();
    }

    /** 业务异常（带 HTTP 状态码，由 Controller 统一转为 JSON 响应） */
    public static class SignalException extends RuntimeException {
        public final int status;

        public SignalException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** 单 IP 固定分钟窗口限流，防止公开端点被刷爆 */
    public void checkRateLimit(String ip, String bucket, int maxPerMinute) {
        String key = (ip == null || ip.isBlank() ? "unknown" : ip) + ":" + bucket;
        long now = System.currentTimeMillis();
        IpWindow w = rateLimits.computeIfAbsent(key, k -> new IpWindow(now));
        synchronized (w) {
            if (now - w.windowStart >= 60_000L) {
                w.windowStart = now;
                w.count = 0;
            }
            w.count++;
            if (w.count > maxPerMinute) {
                throw new SignalException(429, "操作过于频繁，请稍后再试");
            }
        }
    }

    /** 清洗房间码：去空白与连字符、转大写、校验 6 位合法字符 */
    public static String normalizeCode(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[\\s-]+", "").toUpperCase();
        if (cleaned.length() != CODE_LEN) return "";
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return "";
        }
        return cleaned;
    }

    /** 清洗设备显示名 */
    public static String sanitizeName(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.replaceAll("[\\p{Cntrl}]+", " ").trim();
        if (s.isEmpty()) return fallback;
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    /** 创建房间，返回 host 身份信息 */
    public Map<String, Object> createRoom(String deviceName) {
        if (rooms.size() >= MAX_ROOMS) {
            cleanupExpired();
            if (rooms.size() >= MAX_ROOMS) {
                throw new SignalException(503, "当前在线传输房间已达上限，请稍后再试");
            }
        }
        String code = generateUniqueCode();
        long now = System.currentTimeMillis();
        Peer host = new Peer(generatePeerId(), "host", sanitizeName(deviceName, "发起设备"));
        Room room = new Room(code, now);
        room.host = host;
        rooms.put(code, room);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", code);
        res.put("peerId", host.id);
        res.put("role", host.role);
        res.put("deviceName", host.deviceName);
        res.put("expiresAt", now + ROOM_TTL_MS);
        return res;
    }

    /** 加入已有房间，返回 guest 身份与房主信息 */
    public Map<String, Object> joinRoom(String rawCode, String deviceName) {
        String code = normalizeCode(rawCode);
        if (code.isEmpty()) {
            throw new SignalException(400, "房间码格式不正确（应为 6 位字母数字）");
        }
        Room room = rooms.get(code);
        if (room == null || room.isExpired(System.currentTimeMillis())) {
            if (room != null) rooms.remove(code, room);
            throw new SignalException(404, "房间不存在或已过期，请核对取件码");
        }

        Peer guest;
        Peer hostSnapshot;
        synchronized (room) {
            if (room.host == null) {
                throw new SignalException(404, "房主已离开，房间已关闭");
            }
            if (room.guest != null) {
                throw new SignalException(409, "该房间已有两台设备配对，请重新创建房间");
            }
            guest = new Peer(generatePeerId(), "guest", sanitizeName(deviceName, "接收设备"));
            room.guest = guest;
            room.touch();
            hostSnapshot = room.host;
            room.enqueueOrSend(hostSnapshot, buildEvent("peer-joined", Map.of(
                    "peerId", guest.id,
                    "role", guest.role,
                    "deviceName", guest.deviceName
            )));
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", code);
        res.put("peerId", guest.id);
        res.put("role", guest.role);
        res.put("deviceName", guest.deviceName);
        res.put("peerName", hostSnapshot.deviceName);
        res.put("expiresAt", room.lastActiveAt + ROOM_TTL_MS);
        return res;
    }

    /** 绑定 SSE 长连接，立刻下发房间当前状态并 flush 缓存的待投递信令 */
    public SseEmitter subscribe(String rawCode, String peerId) {
        String code = normalizeCode(rawCode);
        if (code.isEmpty() || peerId == null || peerId.isBlank()) {
            throw new SignalException(400, "缺少房间码或设备标识");
        }
        Room room = rooms.get(code);
        if (room == null || room.isExpired(System.currentTimeMillis())) {
            throw new SignalException(404, "房间不存在或已过期");
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        Peer self;
        Peer other;
        List<Map<String, Object>> flushed;

        synchronized (room) {
            self = room.findPeer(peerId);
            if (self == null) {
                throw new SignalException(403, "设备不属于该房间");
            }
            other = room.otherPeer(peerId);
            // 同一 peer 重连时替换旧 emitter
            SseEmitter old = self.emitter;
            self.emitter = emitter;
            if (old != null) {
                try { old.complete(); } catch (Exception ignored) {}
            }
            room.touch();
            flushed = self.drainPending();
        }

        emitter.onCompletion(() -> detachEmitter(code, peerId, emitter));
        emitter.onTimeout(() -> {
            detachEmitter(code, peerId, emitter);
            try { emitter.complete(); } catch (Exception ignored) {}
        });
        emitter.onError(ex -> detachEmitter(code, peerId, emitter));

        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("code", code);
        hello.put("role", self.role);
        if (other != null) {
            hello.put("peerPresent", true);
            hello.put("peerName", other.deviceName);
            hello.put("peerRole", other.role);
        } else {
            hello.put("peerPresent", false);
        }
        sendDirect(emitter, buildEvent("connected", hello));
        for (Map<String, Object> evt : flushed) {
            sendDirect(emitter, evt);
        }
        return emitter;
    }

    /** 转发 WebRTC 信令（offer / answer / ice / renegotiate）给房内另一端 */
    public void forwardSignal(String rawCode, String peerId, String type, Object payload) {
        String code = normalizeCode(rawCode);
        if (code.isEmpty() || peerId == null || peerId.isBlank()) {
            throw new SignalException(400, "缺少房间码或设备标识");
        }
        if (type == null || !ALLOWED_SIGNAL_TYPES.contains(type)) {
            throw new SignalException(400, "不支持的信令类型");
        }
        if (payload == null) {
            throw new SignalException(400, "信令载荷不能为空");
        }
        String serialized = JsonUtil.write(payload);
        if (serialized.length() > MAX_SIGNAL_BYTES) {
            throw new SignalException(413, "信令载荷超过 32KB 限制");
        }

        Room room = rooms.get(code);
        if (room == null || room.isExpired(System.currentTimeMillis())) {
            throw new SignalException(404, "房间不存在或已过期");
        }

        synchronized (room) {
            Peer self = room.findPeer(peerId);
            if (self == null) {
                throw new SignalException(403, "设备不属于该房间");
            }
            Peer target = room.otherPeer(peerId);
            if (target == null) {
                throw new SignalException(409, "对端设备尚未加入或已离开");
            }
            room.touch();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("signalType", type);
            data.put("from", self.id);
            data.put("payload", payload);
            room.enqueueOrSend(target, buildEvent("signal", data));
        }
    }

    /** 主动离开房间：通知对端并清理空房间 */
    public void leaveRoom(String rawCode, String peerId) {
        String code = normalizeCode(rawCode);
        if (code.isEmpty() || peerId == null || peerId.isBlank()) return;
        Room room = rooms.get(code);
        if (room == null) return;

        boolean empty;
        synchronized (room) {
            Peer leaving = room.findPeer(peerId);
            if (leaving == null) return;
            Peer other = room.otherPeer(peerId);
            SseEmitter old = leaving.emitter;
            leaving.emitter = null;
            if (old != null) {
                try { old.complete(); } catch (Exception ignored) {}
            }
            if (room.host == leaving) room.host = null;
            if (room.guest == leaving) room.guest = null;

            if (other != null) {
                room.enqueueOrSend(other, buildEvent("peer-left", Map.of(
                        "role", leaving.role,
                        "deviceName", leaving.deviceName
                )));
                // 若房主离开，访客无法继续等待新房主，顺势释放房间；若访客离开，房主可继续等下一台设备扫码
                empty = (room.host == null);
                if (empty) {
                    room.closeAllEmitters();
                }
            } else {
                empty = true;
            }
        }
        if (empty) {
            rooms.remove(code, room);
        }
    }

    /** 查询活跃房间数（便于测试与观测） */
    public int activeRoomCount() {
        return rooms.size();
    }

    /** 仅用于测试：主动触发过期清理 */
    void cleanupExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Room> entry : rooms.entrySet()) {
            Room room = entry.getValue();
            if (room.isExpired(now)) {
                if (rooms.remove(entry.getKey(), room)) {
                    room.closeAllEmitters();
                }
            }
        }
        // 清理超过 2 分钟未活跃的 IP 计数窗口，防止内存缓慢增长
        rateLimits.entrySet().removeIf(e -> now - e.getValue().windowStart > 120_000L);
    }

    private void sendHeartbeats() {
        for (Room room : rooms.values()) {
            synchronized (room) {
                pingPeer(room.host);
                pingPeer(room.guest);
            }
        }
    }

    private void pingPeer(Peer peer) {
        if (peer == null || peer.emitter == null) return;
        try {
            peer.emitter.send(SseEmitter.event().comment("ping"));
        } catch (IOException | IllegalStateException e) {
            peer.emitter = null;
        }
    }

    private void detachEmitter(String code, String peerId, SseEmitter emitter) {
        Room room = rooms.get(code);
        if (room == null) return;
        synchronized (room) {
            Peer p = room.findPeer(peerId);
            if (p != null && p.emitter == emitter) {
                p.emitter = null;
            }
        }
    }

    private String generateUniqueCode() {
        for (int attempt = 0; attempt < 32; attempt++) {
            char[] buf = new char[CODE_LEN];
            for (int i = 0; i < CODE_LEN; i++) {
                buf[i] = CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)];
            }
            String candidate = new String(buf);
            if (!rooms.containsKey(candidate)) return candidate;
        }
        throw new SignalException(503, "房间号生成繁忙，请重试");
    }

    private String generatePeerId() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(24);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static Map<String, Object> buildEvent(String event, Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        m.put("data", data);
        return m;
    }

    private static boolean sendDirect(SseEmitter emitter, Map<String, Object> evt) {
        try {
            emitter.send(SseEmitter.event()
                    .name(String.valueOf(evt.get("event")))
                    .data(JsonUtil.write(evt.get("data"))));
            return true;
        } catch (IOException | IllegalStateException e) {
            return false;
        }
    }

    private static final class IpWindow {
        long windowStart;
        int count;

        IpWindow(long start) {
            this.windowStart = start;
        }
    }

    private static final class Peer {
        final String id;
        final String role;
        final String deviceName;
        SseEmitter emitter;
        final Deque<Map<String, Object>> pending = new ArrayDeque<>();

        Peer(String id, String role, String deviceName) {
            this.id = id;
            this.role = role;
            this.deviceName = deviceName;
        }

        void enqueue(Map<String, Object> evt) {
            while (pending.size() >= MAX_PENDING_PER_PEER) {
                pending.pollFirst();
            }
            pending.addLast(evt);
        }

        List<Map<String, Object>> drainPending() {
            if (pending.isEmpty()) return List.of();
            List<Map<String, Object>> list = List.copyOf(pending);
            pending.clear();
            return list;
        }
    }

    private static final class Room {
        final String code;
        volatile long lastActiveAt;
        Peer host;
        Peer guest;

        Room(String code, long now) {
            this.code = code;
            this.lastActiveAt = now;
        }

        void touch() {
            this.lastActiveAt = System.currentTimeMillis();
        }

        boolean isExpired(long now) {
            return now - lastActiveAt > ROOM_TTL_MS;
        }

        Peer findPeer(String peerId) {
            if (host != null && host.id.equals(peerId)) return host;
            if (guest != null && guest.id.equals(peerId)) return guest;
            return null;
        }

        Peer otherPeer(String peerId) {
            if (host != null && host.id.equals(peerId)) return guest;
            if (guest != null && guest.id.equals(peerId)) return host;
            return null;
        }

        void enqueueOrSend(Peer target, Map<String, Object> evt) {
            if (target == null) return;
            if (target.emitter != null) {
                if (sendDirect(target.emitter, evt)) return;
                target.emitter = null;
            }
            target.enqueue(evt);
        }

        void closeAllEmitters() {
            closePeer(host);
            closePeer(guest);
        }

        private void closePeer(Peer p) {
            if (p != null && p.emitter != null) {
                try { p.emitter.complete(); } catch (Exception ignored) {}
                p.emitter = null;
            }
        }
    }
}
