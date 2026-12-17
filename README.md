# Mi Band 9 macOS Tool (`miband9`)

Bộ công cụ dòng lệnh chạy trên **macOS** giúp bạn:
1. **Tự động tách `authKey` (`encryptKey`) và địa chỉ `MAC`** từ file `.zip` log xuất ra từ app **Mi Fitness**.
2. **Kết nối trực tiếp từ Mac tới Mi Band 9** qua Bluetooth Classic SPP (RFCOMM channel 5, dùng cầu nối native `IOBluetooth` của macOS) theo giao thức **Vela v5** (`A5 A5` framing + HKDF/AES-CCM/AES-CTR).
3. **Cài đặt, liệt kê, gỡ bỏ và cài lại** các mini-app `.rpk` (Xiaomi Vela Quick App).

> **Vì sao dùng RFCOMM SPP (channel 5) thay vì chỉ BLE?**  
> Trên Mi Band 9, kênh BLE (`fe95`) chỉ dùng để quảng bá/ghép đôi và bị vòng đeo tự ngắt ngay sau khi xác thực. Kênh **Bluetooth Classic SPP (RFCOMM ch5)** giữ kết nối ổn định để gửi lệnh và truyền file `.rpk` dung lượng lớn.

---

## Cài đặt

```bash
uv sync
```

*(Lần đầu kết nối, tool sẽ tự biên dịch `native/rfcomm_bridge.swift` bằng `swiftc` có sẵn trên macOS.)*

---

## Cách dùng nhanh

### Bước 1: Xuất log `.zip` từ Mi Fitness & tách key
1. Ghép đôi Mi Band 9 bình thường với app **Mi Fitness** trên điện thoại.
2. Xuất log từ Mi Fitness (hoặc copy thư mục `Android/data/com.xiaomi.wearable/files/log/`).
3. Chạy lệnh sau trên Mac để tách `authKey` và `MAC`, đồng thời lưu vào `~/.miband9/config.json`:

```bash
uv run miband9 extract-key /duong/dan/toi/mifitness_logs.zip --save
```

Nếu bạn đã có sẵn `MAC` và `authKey` (32 ký tự hex), có thể nhập tay:

```bash
uv run miband9 config --mac AA:BB:CC:DD:EE:FF --auth-key 0123456789abcdef0123456789abcdef
```

### Bước 2: Kiểm tra kết nối tới Mi Band 9

```bash
uv run miband9 info
```

### Bước 3: Liệt kê / Cài / Gỡ app `.rpk`

```bash
# Xem thông tin manifest.json bên trong file .rpk
uv run miband9 inspect ./my_app.rpk

# Liệt kê app đang cài trên Mi Band 9
uv run miband9 list

# Cài file .rpk lên đồng hồ (tự đọc package ID từ manifest.json)
uv run miband9 install ./my_app.rpk

# Gỡ app theo package ID
uv run miband9 uninstall com.example.myapp

# Gỡ bản cũ + cài bản mới (tiện khi đang dev app)
uv run miband9 reinstall ./my_app.rpk
```

---

## Chạy test

```bash
uv run pytest
```
