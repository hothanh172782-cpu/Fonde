# Fonde Terminal

Ứng dụng terminal cho Android kiểu **Termux**: biến điện thoại thành một chiếc
"máy tính" với dòng lệnh thật, chạy trực tiếp trên thiết bị — không cần root,
không cần máy tính.

## Tính năng

- **PTY thật** (`forkpty` qua mã C/JNI) — shell chạy như trên Linux, hỗ trợ
  chương trình tương tác.
- **Giả lập VT100/xterm**: màu 256 + truecolor, cursor, vùng cuộn, màn hình
  phụ (alt screen), bracketed paste.
- **Cuộn lịch sử** 2000 dòng (vuốt lên/xuống), **chụm hai ngón để phóng to/thu
  nhỏ chữ**.
- **Hàng phím phụ** như Termux: `ESC` `CTRL` `ALT` `TAB` `▲▼◀▶` `HOME` `END`
  `|` `/` `-` `DÁN` `⌨`.
- Shell tiếp tục chạy khi xoay màn hình; tự khởi động lại khi tiến trình
  thoát.
- Hỗ trợ bàn phím ngoài (phím tắt Ctrl/Alt hoạt động).

## Cài đặt

1. Vào tab **Releases** của repo này (hoặc tab **Actions** → chọn lần build
   mới nhất → mục *Artifacts*).
2. Tải file `fonde-terminal.apk` về điện thoại.
3. Mở file, cho phép *Cài đặt ứng dụng không rõ nguồn gốc* nếu được hỏi.

Yêu cầu Android 8.0 (API 26) trở lên.

## Ghi chú

- App chạy **shell hệ thống** (`/system/bin/sh`) với các lệnh có sẵn của
  Android: `ls`, `cd`, `cat`, `grep`, `ps`, `top`, `pm`, `am`, `getprop`,
  `logcat`, `toybox`… Thư mục `$HOME` riêng của app có thể ghi được.
- Khác với Termux, app **chưa** kèm hệ thống gói (`apt/pkg`) — đây là nền
  tảng để phát triển tiếp.

## Build từ mã nguồn

```bash
# Cần Android SDK + NDK 26, JDK 17+
gradle assembleDebug
# APK nằm ở app/build/outputs/apk/debug/app-debug.apk
```

CI (GitHub Actions) tự build APK ở mỗi lần push — xem `.github/workflows/build.yml`.

## Kiến trúc

| Thành phần | Vai trò |
|---|---|
| `termpty.c` | Tạo PTY + fork shell (JNI) |
| `TerminalEmulator.kt` | Phân tích escape sequence, trạng thái màn hình |
| `ScreenBuffer.kt` | Lưới ký tự + lịch sử cuộn |
| `TerminalSession.kt` | Luồng đọc/ghi PTY, vòng đời tiến trình |
| `TerminalView.kt` | Vẽ màn hình, nhận phím & cảm ứng |
| `MainActivity.kt` | Giao diện, hàng phím phụ, giữ phiên khi xoay máy |
