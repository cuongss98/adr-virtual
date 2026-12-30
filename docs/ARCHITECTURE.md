# VirtualSpace – Kiến trúc, cấu trúc dự án, hướng dẫn GMS/WebView

## Bước 1 – Luồng hoạt động

```mermaid
sequenceDiagram
    participant UI as Compose UI (Host, :main)
    participant V as VAMS (Host)
    participant AMS as system_server AMS
    participant P as Stub process :p3 (Host)
    participant G as Guest app code
    UI->>V: launch(guestPkg, userId)
    V->>V: chọn slot tiến trình rỗng (p0..pN), ghi Instance{pkg,user,slot}
    V->>AMS: startActivity(StubActivity$P3, extra=Intent gốc)
    AMS->>P: fork process :p3 (Host package, hợp lệ với hệ thống)
    P->>P: Application.attachBaseContext -> VirtualCore.init
    P->>P: IORedirect.install(userId) (hook libc), DeviceProfileSpoofer.apply(profile)
    AMS->>P: ClientTransaction(LaunchActivityItem) qua ActivityThread.mH
    P->>P: VAMS hook mH: lấy Intent gốc, thay ActivityInfo/LoadedApk bằng của Guest
    P->>G: Instrumentation tạo Activity của Guest
    G->>P: getPackageName()/getDataDir()/open("/data/user/0/guest/...")
    P-->>G: Package gốc (PM proxy) / đường dẫn bị chuyển hướng (io_redirect)
```

Đánh lừa Guest ở 3 tầng:
| Tầng | Cách | Kết quả |
|---|---|---|
| Java API | Proxy `IPackageManager`, `IActivityManager`, ContextImpl.mPackageInfo | `packageName`, `uid`, `dataDir` = của Guest |
| Native | Inline hook `openat/stat/access/...` (ShadowHook) | `/data/user/0/<guest>/x` -> `/data/user/0/<host>/virtual/user_<id>/<guest>/x` |
| Hệ thống | Mỗi instance chạy trong 1 stub process riêng | Spoof `Build`, WebView suffix theo process |

## Bước 2 – Cấu trúc dự án

```
VirtualSpace/
├─ settings.gradle.kts / build.gradle.kts
├─ app/
│  ├─ build.gradle.kts            (prefab + cmake + shadowhook)
│  └─ src/main/
│     ├─ AndroidManifest.xml      (khai báo StubActivity P0..PN, mỗi cái android:process=":pN")
│     ├─ cpp/
│     │  ├─ CMakeLists.txt
│     │  └─ io_redirect.cpp
│     └─ java/com/vspace/
│        ├─ ui/MainActivity.kt, AppListScreen.kt   (Compose)
│        ├─ core/VirtualCore.kt, InstanceRegistry.kt, GuestInstaller.kt
│        ├─ vams/VAMS.kt
│        ├─ vams/StubActivity.kt
│        ├─ native/IORedirect.kt
│        ├─ spoof/DeviceProfile.kt, DeviceProfileSpoofer.kt
│        └─ automation/AutomationReceiver.kt
```

## Bước 4 – GMS / CH Play và lỗi thường gặp

**Cảnh báo thực tế (đọc trước):**
- Đây là khung lõi, không phải sản phẩm hoàn chỉnh. Các sandbox thương mại cần hàng chục nghìn dòng (xử lý ContentProvider, Service, Receiver, Notification, JobScheduler, Binder cho từng service hệ thống, ClassLoader/Resources/so của Guest).
- Google Play Store/GMS trong sandbox **sẽ không qua Play Integrity** và Play Store thường từ chối đăng nhập/tải; Facebook/TikTok/Instagram có thể phát hiện môi trường ảo và khoá tài khoản. Hãy tự kiểm tra Điều khoản dịch vụ của từng nền tảng; tôi không hướng dẫn cách vượt cơ chế phát hiện của họ.

**Nạp GMS (cách khả thi nhất):**
1. Không cài GMS vào sandbox nếu máy đã có GMS thật: cho Guest dùng GMS của máy thật (Guest gọi `com.google.android.gms` qua Binder bình thường; PM proxy cho phép `getPackageInfo("com.google.android.gms")` trả về bản thật). FCM nhờ vậy chạy được nếu Host chuyển tiếp `com.google.android.c2dm.intent.RECEIVE` sang process Guest (cần Receiver proxy trong Host đăng ký action đó và gửi lại tới instance theo `guestPkg`).
2. Cài GMS riêng vào sandbox (`com.google.android.gms`, `com.google.android.gsf`, `com.android.vending`) chỉ nên làm cho mục đích thử nghiệm: APK phải khớp ABI/DPI/phiên bản, ký bởi Google; cần hook `AccountManagerService` để cung cấp tài khoản ảo, và nhiều thứ vẫn hỏng (Play Integrity, SafetyNet).
3. Tải app: dùng APK hợp pháp bạn sở hữu (hoặc APKMirror bản chính thức, đúng chữ ký) rồi `GuestInstaller.install(apkPath, userId)`; split APK phải được gộp (bundletool/APKEditor) trước.

**WebView:**
- Gọi `WebView.setDataDirectorySuffix("u<userId>_<pkg>")` **trước** khi tạo WebView đầu tiên trong process (đặt ở `Application.attachBaseContext` của stub process). Chỉ gọi được một lần/process, gọi muộn => `IllegalStateException`. Vì mỗi instance nằm trong process riêng nên không đụng nhau.
- Crash "Using WebView from more than one process at once with the same data directory" => thiếu suffix hoặc 2 instance dùng chung process.
- Đăng nhập qua Chrome Custom Tabs/Facebook SSO: Custom Tabs chạy ở process Chrome thật, cookie nằm ngoài sandbox, callback intent về package gốc có thể không tới Guest. Giải pháp: ép Guest dùng WebView (hook `CustomTabsClient.bindCustomTabsService` trả false).

**Lỗi hay gặp:**
| Triệu chứng | Nguyên nhân | Cách xử lý |
|---|---|---|
| TikTok/FB crash ngay khi mở | `.so` Guest không nạp được / ABI sai | Chạy Host 64-bit khi Guest 64-bit; copy `lib/<abi>` vào `virtual/user_x/pkg/lib` |
| Bị đá đăng nhập | Hai instance dùng chung thư mục/Keystore alias | Kiểm tra io_redirect đã áp dụng trước khi Guest mở file; thêm prefix alias Keystore theo user |
| `SecurityException: Unknown package` | PM/AM proxy trả package Guest cho system_server | Chỉ giả package ở phía client, dùng package Host khi gọi Binder sang system_server |
| Màn hình đen/đứng | Theme Guest cần `Resources` riêng | Tạo `AssetManager.addAssetPath(guestApk)` và gán vào LoadedApk |
| Không nhận push | Không có chuyển tiếp C2DM | Xem mục GMS bước 1 |
