# SSE Notification Tester (FE)

Vite + TypeScript thuần, không framework — để logic SSE dễ đọc.

## Chạy

```bash
docker run -d --name sse-redis -p 6379:6379 redis:7-alpine redis-server --requirepass <spring.data.redis.password>
./gradlew bootRun            # backend :8080 (từ thư mục gốc)
cd frontend && npm install && npm run dev   # FE :5173, proxy /auth /notify /debug /sse -> :8080
```

Query params: `?user=user1` · `?mode=shared|solo` · `?watchdog=15000` (ms).

## Cấu trúc

| File | Vai trò |
|---|---|
| `src/sse-client.ts` | Đọc SSE bằng `fetch` (để gửi được `Authorization`), parser đúng spec, **watchdog**, backoff + jitter, gửi `Last-Event-ID` khi reconnect |
| `src/tab-coordinator.ts` | **Nhiều tab dùng chung 1 kết nối**: Web Locks bầu leader, BroadcastChannel relay event, follower steal lock nếu leader im lặng |
| `src/main.ts` | UI + nối dây, dedupe event theo id |

## Kịch bản test

| Kịch bản | Thao tác | Kỳ vọng |
|---|---|---|
| Watchdog | Bấm "Giả lập treo" → gửi vài notification → chờ 15s | Timeline: `watchdog: no data for 15.xs` → reconnect `resumed after id=N` → các notification gửi lúc treo được replay |
| Server đóng stream | "Server ngắt kết nối" | Lý tưởng: FE thấy stream kết thúc ngay. Hiện tại: FE chỉ thoát nhờ watchdog (xem lỗi backend bên dưới) |
| Chia sẻ kết nối | "Mở thêm tab" vài lần | 1 tab LEADER, còn lại FOLLOWER; log backend chỉ `connections now 1/5` |
| Đổi leader | Đóng tab LEADER | Tab khác lên leader, resume bằng `Last-Event-ID` lưu trong localStorage, không mất/không trùng event |
| Giới hạn 5 kết nối | `?mode=solo`, mở 6 tab | Tab thứ 6 nhận HTTP 429, backoff ≥10s |
| Server chết | Tắt backend 30s rồi bật lại | Backoff tăng dần có jitter, leader không bị đổi lung tung, tự kết nối lại |

## Giới hạn đã biết

- "Giả lập treo" chỉ bỏ qua byte ở phía JS — mô phỏng proxy buffer / half-open TCP, không phải mạng chết thật. Muốn test thật: DevTools → Network → Offline.
- Tab ẩn lâu bị trình duyệt throttle timer → watchdog có thể phát hiện chậm hơn 15s.
