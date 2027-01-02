# Hướng dẫn dùng RPC đa thiết bị với app Android và nhiều máy tính

Tài liệu này mô tả cách kết hợp:

- Nhiều điện thoại Android chạy app trong `Worker mode`.
- Một hoặc nhiều máy tính dùng GPU NVIDIA, AMD, Intel hoặc CPU.
- Một máy làm `Master` chạy model và nhận request từ `qnt-cli` / OpenAI API.

Có thể đổi vai trò linh hoạt: Android làm Master + PC làm Worker, hoặc PC làm Master + Android làm Worker, hoặc trộn cả hai.

---

## 1. Kiến trúc tổng quát

### Thành phần

- **Master**: chạy model chính, chia layer cho các thiết bị, tạo token và cung cấp HTTP OpenAI-compatible API cho `qnt-cli`.
- **Worker**: chỉ cung cấp thiết bị tính toán qua giao thức `ggml` RPC, không tự chạy chat và không tự phục vụ `/v1/chat/completions`.

### Luồng

```text
qnt-cli / client HTTP
        |
        v
   Master (Android app hoac llama-server tren PC)
        |
        +--> Android Worker 1 (ggml RPC TCP :8090)
        +--> Android Worker 2 (ggml RPC TCP :8090)
        +--> PC GPU Worker 1 (ggml-rpc-server TCP :50052)
        +--> PC GPU Worker 2 (ggml-rpc-server TCP :50052)
        +--> PC CPU Worker (ggml-rpc-server TCP :50052)
```

Tất cả Worker phải dùng **cùng phiên bản giao thức RPC**, tốt nhất là build từ **cùng source/commit llama.cpp** với Master.

---

## 2. Bảng cổng

| Thành phần | Giao thức | Cổng mặc định | Ghi chú |
|---|---|---:|---|
| Android app Master | HTTP OpenAI-compatible | `0.0.0.0:8090` | `qnt-cli` gọi vào đây |
| Android app Worker | ggml RPC TCP | `0.0.0.0:8090` | Không phải HTTP |
| Android app (mọi mode) | Nhận event trạng thái Worker | `0.0.0.0:8091` | Chỉ endpoint `/worker/event` |
| PC `ggml-rpc-server` | ggml RPC TCP | `50052` | Dùng `-H 0.0.0.0 -p 50052` để mở mạng |
| PC `llama-server` (Master) | HTTP OpenAI-compatible | `8080` hoặc `8090` | `127.0.0.1` chỉ truy cập được trên PC |
| Android app Master | event gửi tới Worker app | `8091` | Chỉ hoạt động khi Master là app Android |

Lưu ý quan trọng:

- Cổng `8091` **không phải** OpenAI API. Không trỏ `qnt-cli` vào `8091`.
- Trên Android, cổng `8090` là HTTP nếu máy đó đang là Master, nhưng là RPC binary nếu máy đó đang là Worker.
- Trên PC, cổng RPC và cổng HTTP có thể khác nhau; `ggml-rpc-server` mặc định dùng `50052`, `llama-server` thường dùng `8080` hoặc `8090`.

---

## 3. Nguyên tắc chung

1. **Cùng protocol RPC**

   Build Master, PC Worker và app Android từ cùng repo/commit. Có thể kiểm tra log khởi động server để xem phiên bản, ví dụ:

   ```text
   Starting RPC server v3.0.0
   ```

2. **Mạng**

   Nên dùng LAN dây, Wi-Fi tốt hoặc USB tethering. RPC truyền dữ liệu khá nhiều và độ trễ ảnh hưởng trực tiếp mỗi token. Tránh dùng WAN/Tailscale chậm cho model lớn nếu muốn tốc độ tốt.

3. **Bảo mật**

   RPC của `llama.cpp` hiện chưa có xác thực và mã hoá. Chỉ chạy trong mạng tin cậy. Không mở cổng RPC ra Internet công cộng.

4. **Load model**

   Master tải file GGUF và gửi tensor/layer cần thiết tới Worker. Worker không cần file model, nhưng phải có đủ RAM/VRAM cho phần layer được chia và phải hỗ trợ kiểu lượng tử hoá (quantization) của model.

5. **Không hot-add Worker**

   Cần thêm/bớt Worker thì phải load lại model trên Master (hoặc khởi động lại app/tiến trình Master). Trên Android Worker, RPC server không có API stop nên muốn dừng hẳn phải tắt hẳn app.

6. **Mỗi token đều đồng bộ toàn bộ thiết bị**

   Tốc độ tổng thể bị giới hạn bởi thiết bị/đường truyền chậm nhất. Kết hợp nhiều máy chủ yếu giúp có thêm VRAM/RAM để chứa model lớn hơn; không phải lúc nào cũng nhanh hơn một GPU mạnh chạy đơn lẻ.

---

## 4. Build và cài app Android

```bash
cd examples/llama.android
./gradlew :app:assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Cài cùng một bản APK lên tất cả điện thoại tham gia cluster để đảm bảo cùng phiên bản RPC.

Bản Android hiện tại dùng CPU backend cho Worker. Nếu muốn nhiều Worker Android kết hợp với PC GPU, vẫn hoạt động bình thường; các điện thoại sẽ góp CPU/RAM.

---

## 5. Kịch bản A: Android Master + nhiều Android Worker

### Bước 1: Chuẩn bị các máy Worker

Trên từng điện thoại Worker:

1. Mở app.
2. Bật `Worker mode (RPC server :8090)`.
3. Ghi lại IP của điện thoại.
4. Giữ app chạy nền ổn định, tránh bị Android kill.

Worker sẽ dừng HTTP server `8090` của app và mở ggml RPC server trên `0.0.0.0:8090`.

### Bước 2: Cấu hình Master

Trên điện thoại Master:

1. Thêm từng Worker bằng nút `+ Add Worker`.
2. Nhập `IP_WORKER:8090` cho từng máy.
3. Bấm `Load model`, chọn file GGUF.
4. Đợi đến khi trạng thái hiện:

   ```text
   Master mode: loaded with RPC [IP_WORKER_1:8090,IP_WORKER_2:8090,...]
   ```

Hiện app tự chia một nửa layer cho các RPC Worker và phần còn lại chạy trên CPU của Master.

### Bước 3: Gọi từ qnt-cli

Trỏ `qnt-cli` vào **IP của Master**, cổng `8090`:

```bash
export AGENT_OPENAI_BASE_URL=http://IP_MASTER:8090/v1
qnt-cli
```

Nếu chạy `qnt-cli` ngay trên điện thoại Master:

```bash
export AGENT_OPENAI_BASE_URL=http://127.0.0.1:8090/v1
```

Kiểm tra nhanh:

```bash
curl http://IP_MASTER:8090/v1/models
```

Phải trả về JSON có model `gguf-model`. Nếu chưa load model mà gọi chat, server trả về lỗi `400 model_not_loaded`.

### Trạng thái trên Worker Android

Khi Master là app Android, Worker sẽ nhận được các event qua cổng `8091`:

- `model_loading`: đang load model.
- `model_loaded`: server load model thành công.
- `model_error`: load lỗi.
- `prompt`: câu hỏi người dùng.
- `answer`: câu trả lời.
- `clear`: đã xoá context.

Worker hiển thị các nội dung này trên màn hình.

---

## 6. Kịch bản B: Android Master + PC GPU/CPU Worker

### Bước 1: Build `ggml-rpc-server` trên PC

Chọn backend phù hợp phần cứng PC.

#### NVIDIA (CUDA)

```bash
cmake -S . -B build-rpc-cuda -DGGML_CUDA=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-rpc-cuda --target ggml-rpc-server -j
```

#### AMD (ROCm/HIP)

```bash
cmake -S . -B build-rpc-hip -DGGML_HIP=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-rpc-hip --target ggml-rpc-server -j
```

Nếu cần chỉ định kiến trúc GPU, xem thêm tài liệu `docs/build.md`, ví dụ `-DGPU_TARGETS=gfx1100`.

#### Intel GPU (SYCL)

Xem hướng dẫn oneAPI trong `docs/backend/SYCL.md`, sau đó bật thêm:

```bash
-DGGML_SYCL=ON -DGGML_RPC=ON
```

#### Cách dễ nhất cho nhiều hãng (Vulkan)

Vulkan hỗ trợ NVIDIA, AMD và Intel GPU trên nhiều hệ điều hành:

```bash
cmake -S . -B build-rpc-vulkan -DGGML_VULKAN=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-rpc-vulkan --target ggml-rpc-server -j
```

Vulkan cần driver GPU và Vulkan loader/headers; xem `docs/build.md`.

### Bước 2: Chạy PC Worker

Ví dụ với CUDA:

```bash
./build-rpc-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c
```

- `-H 0.0.0.0`: mở để máy khác kết nối.
- `-p 50052`: cổng RPC.
- `-c`: bật cache tensor cục bộ, giúp lần load sau nhanh hơn.

Có thể chọn thiết bị cụ thể bằng `-d`:

```bash
# Chỉ dùng GPU đầu tiên
./build-rpc-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -d CUDA0

# Dùng 2 GPU
./build-rpc-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -d CUDA0,CUDA1

# Dùng cả GPU và CPU
./build-rpc-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -d CUDA0,CPU
```

Tên thiết bị sẽ hiện khi server khởi động. Kiểm tra firewall cho phép TCP `50052`.

### Bước 3: Thêm PC vào Android Master

Trong app Master, bấm `+ Add Worker` và nhập:

```text
IP_PC:50052
```

Có thể trộn Android Worker `IP_PHONE:8090` với PC Worker `IP_PC:50052` trong cùng danh sách.

Sau đó load model như bình thường.

Lưu ý:

- App Android hiện chia nửa layer cho nhóm RPC device và nửa còn lại chạy trên CPU điện thoại Master. Vì vậy PC GPU vẫn tăng tốc nhưng điện thoại Master vẫn phải tính một phần.
- Thông báo trạng thái Worker của app sẽ cố gửi tới `IP_PC:8091`; PC không chạy server đó nên request này lỗi và bị bỏ qua, không ảnh hưởng tính toán RPC.

---

## 7. Kịch bản C: PC GPU Master + các điện thoại Android Worker

Đây là cách phù hợp nếu muốn GPU máy tính làm chính và điện thoại chỉ góp thêm CPU/RAM.

### Bước 1: Điện thoại Android

Bật `Worker mode` trên từng điện thoại. Ghi lại IP, ví dụ:

```text
192.168.1.50:8090
192.168.1.51:8090
```

### Bước 2: Build `llama-server` trên PC

PC Master cần backend GPU cục bộ. Backend RPC chỉ cần nếu muốn thêm Worker PC qua `RPC_WORKERS`:

```bash
# NVIDIA
cmake -S . -B build-master-cuda -DGGML_CUDA=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-master-cuda --target llama-server -j

# AMD
cmake -S . -B build-master-hip -DGGML_HIP=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-master-hip --target llama-server -j

# Intel SYCL hoặc Vulkan tương tự như trên
```

Build `build-rpc` hiện tại có thể chỉ bật RPC mà chưa bật backend GPU. Với AMD Radeon chạy Vulkan, tạo build có backend Vulkan:

```bash
cmake -S . -B build-vulkan -DGGML_VULKAN=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-vulkan --target llama-server -j
LD_LIBRARY_PATH=build-vulkan/bin ./build-vulkan/bin/llama-server --list-devices
```

Kết quả cần liệt kê `Vulkan0`. Launcher mặc định tìm `llama-server` trong `PATH`, chọn `Vulkan0`, dùng `-ngl all` và không bật RPC Worker. Các mặc định này giữ toàn bộ layer model trên GPU; nếu model không vừa VRAM, server phải báo lỗi thay vì chuyển layer sang CPU. Model nhỏ và context thấp có thể cần thiết với GPU 4 GiB. Có thể dùng binary vừa build bằng:

```bash
LLAMA_SERVER_BIN=./build-vulkan/bin/llama-server bash run_local_llm.sh
```

App Android hiện build backend RPC/CPU, chưa bật Vulkan/CUDA cho GPU điện thoại. Vì vậy launcher mặc định không gửi tác vụ tính toán tới Android Worker.

### Bước 3: Chạy Master

`run_local_llm.sh` gửi trạng thái load model tới các URL trong `WORKER_STATUS_TARGETS`; trạng thái này không có nghĩa điện thoại tham gia tính toán. Đặt biến này để cấu hình URL đầy đủ, phân cách bằng dấu phẩy:

```bash
WORKER_STATUS_TARGETS=http://IP_PHONE_1:8091/worker/event,http://IP_PHONE_2:8091/worker/event \
  bash run_local_llm.sh
```

Không đặt `RPC_WORKERS` nếu chỉ muốn dùng GPU AMD cục bộ. Mặc định script dùng 2 điện thoại và laptop này `192.168.100.100:8090,192.168.100.197:8090,192.168.100.152:50052`; đặt `RPC_WORKERS=""` để tắt RPC hoàn toàn, hoặc truyền danh sách khác nếu cần. Khi RPC bật, script không truyền `--device Vulkan0` (vì `--device` sẽ loại toàn bộ thiết bị RPC). Thay vào đó script khóa GPU local bằng `GGML_VK_VISIBLE_DEVICES=0` (AMD Vulkan0) và để llama.cpp tự chọn cả GPU AMD lẫn các thiết bị RPC.

Laptop này chạy Worker CPU ở cổng `50052`:

```bash
cd /home/tringuyen/Documents/GitHub/llama.cpp
nohup ./build-rpc/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -t 4 -c \
  > /tmp/llama-rpc-worker.log 2>&1 &
```

Kiểm tra Worker hoạt động:

```bash
ss -ltnp | grep 50052
tail -f /tmp/llama-rpc-worker.log
```

Ví dụ dùng 2 điện thoại và laptop Worker trên Master:

```bash
LLAMA_SERVER_BIN=./build-vulkan/bin/llama-server \
  bash run_local_llm.sh
```

Hoặc truyền danh sách tường minh:

```bash
RPC_WORKERS=192.168.100.100:8090,192.168.100.197:8090,192.168.100.152:50052 \
  LLAMA_SERVER_BIN=./build-vulkan/bin/llama-server \
  bash run_local_llm.sh
```

Nếu đang dùng bản script cũ hơn, có thể chạy tạm bằng cách bỏ `DEVICE` để llama.cpp tự chọn devices:

```bash
DEVICE= RPC_WORKERS=192.168.100.100:8090,192.168.100.197:8090 \
  LLAMA_SERVER_BIN=./build-vulkan/bin/llama-server \
  bash run_local_llm.sh
```

Android Worker hiển thị log ngay trên màn hình khi Master kết nối/ngắt kết nối RPC và khi nhận trạng thái `model_loading`, `model_loaded`, `model_error`. Có thể xem cùng nội dung qua logcat trên từng thiết bị:

```bash
adb logcat -s ai-chat MainActivity | grep -E "Accepted client connection|Client connection closed|Worker log"
```

Dòng `Accepted client connection from <IP>:<port>` xuất hiện ở logcat là bằng chứng socket RPC thực sự được chấp nhận; kết nối của Master thường giữ mở trong lúc model đang load và chạy inference.

Mặc định script bind HTTP API vào `127.0.0.1`, nên chỉ chương trình trên PC truy cập được. Để dùng web chat hoặc OpenAI API từ một thiết bị khác trong LAN, bind vào tất cả interface:

```bash
HOST=0.0.0.0 ./run_local_llm.sh
```

Chỉ mở cổng trên mạng tin cậy. Đặt `LLAMA_API_KEY` hoặc `AGENT_OPENAI_API_KEY` để yêu cầu xác thực khi client gọi API.

Không mở `http://127.0.0.1:8090/v1` để chat trực tiếp. Đây là tiền tố API; dùng giao diện chat tại `http://127.0.0.1:8090/`, hoặc gửi request tới endpoint chat:

```bash
curl http://127.0.0.1:8090/v1/models
curl http://127.0.0.1:8090/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"<model-id-from-v1-models>","messages":[{"role":"user","content":"Xin chào"}]}'
```

Thêm header `Authorization: Bearer <API_KEY>` nếu đã đặt API key.

Nếu chạy `qnt-cli` trên PC Master, dùng API base URL:

```bash
export AGENT_OPENAI_BASE_URL=http://127.0.0.1:8090/v1
```

Nếu client ở điện thoại hoặc máy khác, thay `127.0.0.1` bằng IP LAN của PC.

Điện thoại sẽ hiển thị các trạng thái `model_loading`, `model_loaded` hoặc `model_error`. Thông báo câu hỏi/câu trả lời chưa được chuyển tiếp khi Master là PC `llama-server`.

Ví dụ chạy trực tiếp thay vì dùng script:

```bash
./build-master-cuda/bin/llama-server \
  -m /path/to/model.gguf \
  --rpc 192.168.1.50:8090,192.168.1.51:8090 \
  -ngl 99 \
  --host 0.0.0.0 \
  --port 8080
```

Sau đó gọi `qnt-cli`:

```bash
export AGENT_OPENAI_BASE_URL=http://IP_PC:8080/v1
qnt-cli
```

Nếu chạy `qnt-cli` trên chính PC:

```bash
export AGENT_OPENAI_BASE_URL=http://127.0.0.1:8080/v1
qnt-cli
```

### Phân chia layer với `--tensor-split`

Mặc định `llama-server` chia layer theo dung lượng bộ nhớ khả dụng. Có thể ép tỷ lệ bằng `--tensor-split`.

Thứ tự device lấy theo danh sách trong log khởi động, thường RPC server đứng trước GPU cục bộ. Ví dụ với 1 điện thoại và 1 GPU NVIDIA:

```bash
--rpc 192.168.1.50:8090 --tensor-split 1,9
```

Nếu log hiện thiết bị theo thứ tự `RPC0`, `CUDA0` thì tỷ lệ trên cho khoảng 10% layer sang điện thoại, 90% cho GPU. Luôn xem log `load_tensors: layer ... assigned to device ...` để kiểm tra thực tế.

### Giới hạn trạng thái Worker

Khi Master là `llama-server` trên PC, app Android Worker hiển thị trạng thái load model nếu PC gửi POST JSON tới:

```text
http://IP_PHONE:8091/worker/event
```

`run_local_llm.sh` gửi trạng thái tới các URL trong `WORKER_STATUS_TARGETS`, độc lập với danh sách RPC. PC Master chưa chuyển tiếp câu hỏi và câu trả lời tới Worker. Android Worker ghi các sự kiện này và sự kiện kết nối/ngắt kết nối RPC vào TextView log trên màn hình Worker và vào logcat.

Lưu ý: khi Master là `llama-server`, mục `model_loaded` ở log Android chỉ xác nhận script đã gửi event HTTP tới cổng `8091`. Để xác nhận phần cứng Android thực sự tham gia, cần thấy log `Master RPC connected: <IP>:<port>` trên màn hình Worker (hoặc `Accepted client connection from <IP>:<port>` trong logcat) và log `llama-server` phân layer cho thiết bị RPC tương ứng.

Việc chuyển tiếp trạng thái do script khởi chạy thực hiện, không phải `llama-server`.

---

## 8. Kịch bản D: Nhiều máy tính khác phần cứng (Intel, AMD, NVIDIA)

Mỗi máy tính có thể dùng backend khác nhau. Điều quan trọng là tất cả cùng protocol RPC và cùng nhìn thấy nhau qua mạng.

### Chọn backend theo phần cứng

| Phần cứng | Backend khuyến nghị | CMake flag | Ghi chú |
|---|---|---|---|
| NVIDIA GPU | CUDA | `-DGGML_CUDA=ON` | Thường nhanh nhất trên NVIDIA |
| AMD GPU | ROCm/HIP | `-DGGML_HIP=ON` | Linux/Windows tùy ROCm; có thể cần `GPU_TARGETS` |
| AMD GPU | Vulkan | `-DGGML_VULKAN=ON` | Dễ chạy đa nền tảng hơn |
| Intel Arc/iGPU | SYCL | `-DGGML_SYCL=ON` | Cần oneAPI; xem `docs/backend/SYCL.md` |
| Intel Arc/iGPU | Vulkan | `-DGGML_VULKAN=ON` | Cách thống nhất cho nhiều hãng |
| CPU-only | mặc định | `-DGGML_RPC=ON` | Hoặc ép `-d CPU` |
| Nhiều hãng trộn | Vulkan hoặc build nhiều backend | `-DGGML_VULKAN=ON -DGGML_RPC=ON` | Một binary Vulkan chạy được trên nhiều GPU |

Mọi build Worker đều thêm:

```bash
-DGGML_RPC=ON
```

### Build Worker cho từng PC

Ví dụ cấu trúc thư mục:

```text
PC-NVIDIA  -> build-cuda/bin/ggml-rpc-server   -> port 50052
PC-AMD     -> build-hip/bin/ggml-rpc-server    -> port 50052
PC-INTEL   -> build-sycl/bin/ggml-rpc-server   -> port 50052
PC-VULKAN  -> build-vulkan/bin/ggml-rpc-server -> port 50052
```

Trên mỗi PC:

```bash
# NVIDIA CUDA
cmake -S . -B build-cuda -DGGML_CUDA=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-cuda --target ggml-rpc-server -j
./build-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c

# AMD HIP
cmake -S . -B build-hip -DGGML_HIP=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-hip --target ggml-rpc-server -j
./build-hip/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c

# Intel SYCL
cmake -S . -B build-sycl -DGGML_SYCL=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-sycl --target ggml-rpc-server -j
./build-sycl/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c

# Vulkan đa hãng
cmake -S . -B build-vulkan -DGGML_VULKAN=ON -DGGML_RPC=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-vulkan --target ggml-rpc-server -j
./build-vulkan/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c
```

### Một PC có nhiều GPU hoặc nhiều loại phần cứng

Một `ggml-rpc-server` có thể phục vụ nhiều device trong cùng process nếu build chứa các backend tương ứng:

```bash
# Ví dụ PC có cả NVIDIA và Intel iGPU, build cả CUDA + Vulkan
cmake -S . -B build-multi \
  -DGGML_CUDA=ON \
  -DGGML_VULKAN=ON \
  -DGGML_RPC=ON \
  -DCMAKE_BUILD_TYPE=Release
cmake --build build-multi --target ggml-rpc-server -j
./build-multi/bin/ggml-rpc-server -H 0.0.0.0 -p 50052
```

Server sẽ liệt kê tất cả thiết bị. Có thể giới hạn bằng `-d`, ví dụ:

```bash
./build-multi/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -d CUDA0,Vulkan0
```

Nếu muốn tách mỗi GPU một process riêng, chạy nhiều cổng khác nhau:

```bash
./build-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -d CUDA0
./build-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50053 -d CUDA1
```

Rồi thêm cả hai endpoint vào Master.

### Master dùng nhiều PC khác hãng + Android

Master chỉ cần build `GGML_RPC=ON` và backend cho phần cứng cục bộ của chính nó (nếu có). Master không cần backend của GPU trên các Worker.

Ví dụ Master là PC NVIDIA, Worker gồm 1 PC AMD, 1 PC Intel và 2 điện thoại Android:

```bash
./build-master-cuda/bin/llama-server \
  -m /path/to/model.gguf \
  --rpc 192.168.1.10:50052,192.168.1.11:50052,192.168.1.50:8090,192.168.1.51:8090 \
  -ngl 99 \
  --host 0.0.0.0 \
  --port 8080
```

Có thể chỉ định tỷ lệ layer sau khi xem log device order:

```bash
--tensor-split 6,2,1,1
```

Không bắt buộc dùng `--tensor-split`; nếu bỏ qua, llama.cpp sẽ chia theo bộ nhớ khả dụng của từng device.

Nếu Master là app Android, chỉ cần thêm từng dòng:

```text
IP_PC_NVIDIA:50052
IP_PC_AMD:50052
IP_PC_INTEL:50052
IP_ANDROID:8090
```

Sau đó load model trên app.

### Lưu ý khi trộn phần cứng khác nhau

1. **Kiểu lượng tử hoá phải được mọi backend hỗ trợ**

   Mỗi backend GPU/CPU có thể hỗ trợ tập quantization khác nhau. Nếu một Worker báo lỗi khi nhận layer, hãy thử:

   - Dùng bản GGUF phổ biến như `Q4_0`, `Q4_K_M`, `Q8_0`.
   - Thử build Vulkan cho máy đó.
   - Bỏ flash attention nếu backend gặp lỗi (không thêm `-fa`).

2. **Không phải cứ thêm máy là nhanh hơn**

   Mỗi token phải đồng bộ qua mạng giữa các máy. Một điện thoại CPU chậm có thể làm cả cluster chậm đi. Dùng nhiều máy chủ yếu để:

   - Chứa model lớn hơn tổng VRAM của một GPU.
   - Tận dụng thêm VRAM/RAM của nhiều máy.
   - Chia tải giữa các GPU tương đương nhau.

3. **Chia layer không đều theo tốc độ**

   Mặc định chia theo dung lượng bộ nhớ, không theo tốc độ. Nếu một GPU mạnh hơn nhiều, dùng `--tensor-split` để dồn nhiều layer hơn cho GPU đó.

4. **Không đủ VRAM/RAM**

   Giảm `-ngl` hoặc tăng tỷ lệ cho thiết bị còn trống. Với model lớn, nên chừa headroom cho KV cache và compute buffer.

5. **Không trộn phiên bản**

   Một PC build từ commit khác có thể lỗi handshake hoặc lỗi RPC command. Luôn dùng cùng source tree/commit.

---

## 9. Cache tensor trên Worker

PC Worker có thể bật `-c`:

```bash
./build-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052 -c
```

Cache mặc định nằm ở `$LLAMA_CACHE/rpc` hoặc `~/.cache/llama.cpp/rpc` trên Linux. Khi load lại cùng model, Worker có thể bỏ qua việc nhận lại tensor từ mạng.

App Android hiện chưa bật cache cho RPC Worker.

---

## 10. qnt-cli và OpenAI API

- `qnt-cli` chỉ gọi vào **Master**, không gọi vào Worker RPC.
- Định dạng URL phải có `/v1`, ví dụ:

  ```bash
  export AGENT_OPENAI_BASE_URL=http://IP_MASTER:8090/v1
  ```

  hoặc với PC Master:

  ```bash
  export AGENT_OPENAI_BASE_URL=http://IP_PC:8080/v1
  ```

- Không cần đặt `AGENT_OPENAI_MODEL` nếu server chỉ có một model; `qnt-cli` tự discovery qua `/v1/models`. Có thể đặt rõ:

  ```bash
  export AGENT_OPENAI_MODEL=gguf-model
  ```

- Phải load model trên Master trước khi gửi chat. Nếu chưa load, app Android trả về `400 model_not_loaded`.

- Kiểm tra nhanh endpoint:

  ```bash
  curl http://IP_MASTER:8090/v1/models
  ```

---

## 11. Troubleshooting

### Không kết nối được tới Worker

Kiểm tra:

```bash
# Trên Worker
ss -ltn | grep -E '8090|50052'

# Từ Master hoặc máy khác trong mạng
nc -vz IP_WORKER 50052
nc -vz IP_PHONE 8090
```

Các nguyên nhân thường gặp:

- Sai IP hoặc sai cổng.
- Firewall PC chưa mở cổng `50052`.
- PC Worker chạy mặc định `127.0.0.1:50052` mà quên `-H 0.0.0.0`.
- Android Worker bị tắt app hoặc bị hệ thống kill.
- Điện thoại và PC ở hai mạng khác nhau không route được.

### Lỗi protocol/version RPC

Build lại tất cả thiết bị từ cùng commit. Kiểm tra log `Starting RPC server v...`.

### Load model qua RPC rất chậm

- Model weights phải được truyền sang Worker mỗi lần load nếu không có cache.
- Dùng LAN dây/Wi-Fi nhanh thay vì Tailscale/WAN.
- Bật `-c` trên PC Worker.
- Theo dõi trạng thái trên Master; app Android hiển thị thời gian load và cảnh báo có thể mất nhiều phút.

### `qnt-cli` báo không kết nối được

- Kiểm tra `AGENT_OPENAI_BASE_URL` đang trỏ tới Master, không phải Worker.
- Kiểm tra có `/v1` ở cuối URL.
- Kiểm tra Master đã load model chưa.
- Nếu client chạy trên thiết bị khác, bind `llama-server` vào `0.0.0.0` (hoặc IP LAN của PC), mở firewall cho cổng HTTP và dùng IP PC thay cho `127.0.0.1`.
- Nếu dùng Android Master: xem lại mục 12 về xung đột cổng `8090`.

### Worker Android không hiện câu hỏi/câu trả lời

- Khi Master là app Android: kiểm tra Worker và Master thông nhau ở cổng `8091`.
- Khi Master là PC `llama-server`: `run_local_llm.sh` chỉ gửi trạng thái load model; xác nhận Worker đang chạy và cổng `8091` có thể truy cập được từ PC.

### Lỗi OOM hoặc backend không hỗ trợ operator

- Giảm `-ngl`.
- Giảm số layer gán cho thiết bị yếu bằng `--tensor-split`.
- Thử quant phổ biến hơn.
- Thử backend khác (ví dụ Vulkan thay cho SYCL/HIP nếu gặp lỗi).

### Gỡ rối RPC

Bật log chi tiết:

```bash
GGML_RPC_DEBUG=1 ./build-cuda/bin/ggml-rpc-server -H 0.0.0.0 -p 50052
```

Với client `llama-server` / `llama-cli` có thể thêm `-lv 5` cùng `GGML_RPC_DEBUG=2` theo hướng dẫn trong `tools/rpc/README.md`.

---

## 12. Lưu ý riêng của app Android

### Chuyển Worker -> Master trên cùng máy

App Android không thể stop RPC server đã start. Nếu một máy từng bật `Worker mode` rồi tắt về `Master mode`:

- RPC server vẫn chiếm cổng `8090` cho tới khi tiến trình app bị kill.
- HTTP server cho `qnt-cli` sẽ không khởi động lại được trên cổng `8090`.

Cách xử lý: tắt hẳn app rồi mở lại (hoặc force stop), sau đó kiểm tra log/UI để chắc chắn HTTP server `8090` đã chạy.

### Chia layer mặc định trong app

Hiện app Android Master dùng:

```text
n_gpu_layers = max(1, (n_layer + 1) / 2)
```

Nghĩa là khoảng một nửa số layer được offload cho các RPC device, phần còn lại chạy trên CPU của điện thoại Master. Nếu muốn dồn gần hết layer sang PC GPU hoặc sang nhiều Worker, cần sửa thêm phần chọn tỷ lệ offload trong native code hoặc dùng PC làm Master (`llama-server` với `--rpc`).

### Nhiều Worker Android

- Dùng `+ Add Worker` để thêm từng dòng endpoint.
- Nhập `IP` hoặc `IP:8090`; app tự thêm `:8090` nếu thiếu cổng.
- Có thể xoá từng dòng bằng `Remove`.
- Thay đổi danh sách Worker cần load lại model.
