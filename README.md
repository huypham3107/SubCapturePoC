# SubCapture PoC

Mục tiêu: kiểm tra Netflix / VieON có để lộ chữ phụ đề qua Accessibility không, và giọng TTS tiếng Việt + ducking hoạt động ra sao.

## Build APK (macOS)
1. Mở thư mục này bằng Android Studio (Open), chờ Gradle sync.
2. Build > Build App Bundle(s) / APK(s) > Build APK(s).
3. APK: `app/build/outputs/apk/debug/app-debug.apk`

Hoặc terminal (đã có Android SDK): `./gradlew assembleDebug`

## Cài lên tablet
- `adb install -r app/build/outputs/apk/debug/app-debug.apk`, hoặc copy APK sang tablet rồi mở.
- Android 13+: lần đầu bật service sẽ báo "Restricted setting". Vào Cài đặt > Ứng dụng > SubCapture PoC > menu ⋮ > "Cho phép cài đặt bị hạn chế", rồi bật lại.
- Cài giọng Tiếng Việt: Cài đặt > Chuyển văn bản thành giọng nói > Google TTS > Cài đặt dữ liệu giọng nói > Tiếng Việt.

## Test
1. Mở app → bật service trong Trợ năng → bấm "Test giọng".
2. Mở Netflix, phát phim, bật phụ đề Tiếng Việt, xem 1–2 phút (cả lúc ẩn/hiện thanh điều khiển).
3. Quay lại app xem log, hoặc "Chia sẻ log" gửi về máy.
   Theo dõi realtime: `adb logcat -s SubCapture`
4. Lặp lại với VieON.

## Đọc kết quả
- Thấy dòng `NEW "<câu thoại>" ... y=<gần đáy màn hình>` khớp với sub trên màn hình → **khả thi**. Ghi lại `cls` và `id` của dòng đó để lọc chính xác.
- Chỉ thấy tên phim, nút bấm, thời gian, không có câu thoại → app không expose phụ đề → hướng Accessibility không đi được trên app đó.
- Bật "Đọc to" và xem log `FOCUS ...`: phim giảm tiếng (duck) hay **tự pause**.
