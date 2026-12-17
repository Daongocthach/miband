Đặt file .aar của Xiaomi Wearable Interconnect SDK (ví dụ: wearable-sdk-*.aar) vào thư mục này.
File app/build.gradle.kts đã cấu hình sẵn:
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

Sau khi đặt file .aar vào đây, chạy lại:
    ./gradlew assembleDebug

Lớp BandBridge.kt sẽ tự động phát hiện SDK (Wearable.getNodeApi / Wearable.getMessageApi) và kích hoạt kết nối 2 chiều với Mi Band 9.
