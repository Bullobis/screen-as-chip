# 把屏幕当芯片：一次可复现的“屏幕存储 + 屏幕运算”实验

[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

**这是什么**：一个把“手机屏幕当芯片用——每个 LED 像素 = 1 bit 存储 / 运算”从头到尾跑通并留下可复现数据的开源项目：物理概念核对 → 真实帧缓冲逐位回环 → 相机通道建模 → 屏幕闭环加法器 → 手机录像接收 → 可直接安装的 Android App（`ScreenChip`，含 Camera2 相机扫屏解码）。

- **直接下载 APK**：[`dist/ScreenChip-v1.7.apk`](dist/ScreenChip-v1.7.apk)（约 74 KB，Android 7.0+，自签调试证书，纯离线，仅「接收」页需相机权限）——v1.2 视频导出/导入解析（§8.8）；v1.3 **选文件自动 DEFLATE 压缩 + 自动降格**（§8.9）；v1.4 导出视频**发布到系统相册**（§8.8 末）；v1.5 **解析还原出的文件发布到相册/下载 + 分享按钮**（§8.10）；v1.6 **文字页也能导出**（MP4 存相册 / note.txt 存下载，§8.11）；v1.7 **全部体验优化**：解析失败诊断、本机自检、从图片解析、记住设置、导出重复次数+分享、解析提速、相机变焦/锁定/震动（§8.12）
- **复现全部实验**：见 [§12 复现](#12-复现)；**构建 APK**：见 [§8.5](#85-apk-里到底装了什么--怎么构建)
- **许可**：[MIT](LICENSE)

> English abstract: Can a phone screen act as a chip? This repo answers it with reproducible experiments — per-pixel 1-bit framing over 1–12 px cells, a real X11 framebuffer round-trip, a 12 MP phone-camera channel model with lens blur/noise/JPEG, a screen-as-the-only-state cellular-automaton adder, and **ScreenChip**, a zero-dependency Android app (file/text/compute + in-app Camera2 scan-to-decode). Honest finding: the framebuffer is the storage and the screen is a 200 Mbit/s-per-refresh parallel bus; with a 12 MP camera the practical cell is 4–8 px, while 1 px/bit needs a 50 MP capture and near-macro framing.


一句话结论：**屏幕可以当存储用，但它存的不是像素，是帧缓冲；它算的不是逻辑，是空间并行。** 真正锁在面板里的电量只够撑 16.7 ms（一帧），所以它只能当“一块 200 Mbit 的并行光输出口”，而不是存储器或 CPU。下面每个数字都是在这台机器上真的点亮像素、再截屏读回来测的。

---

## 0. 先把三个概念对齐

| 你的说法 | 物理上是什么 | 结论 |
|---|---|---|
| 每个 LED 是一个晶体管 | 每个像素背后**确实有一个薄膜晶体管（TFT）**，但它是**开关**，不是存储单元；真正存电荷的是旁边的**存储电容 Cs** | 半个对 |
| 像素能存住 0/1 | TFT 关断后 Cs 靠漏电保持在 1 pA 以下，只保证**存满一帧 16.7 ms**；下一帧必须重写 | 能存，但只有 16.7 ms |
| 屏幕存了东西 | 真正长期存着的是 GPU 的**帧缓冲 DRAM**，屏幕只是每 16.7 ms 把 DRAM 的内容刷一遍 | 存储在内存里，屏幕是显示器 |

第二轮把这些落到一条带“便宜手机”的完整链路上：12.2 MP 手机相机模型（实验四）、屏幕是唯一状态的闭环加法器（实验五）、1080p 手机录像接收端与可扫演示页（实验六），以及“几百万像素到底够不够”的量化回答（第 7 节）。第三轮把它做成能直接装进手机的 Android App：**`dist/ScreenChip-v1.0.apk`**（33 KB，自动识别并适配本机屏幕像素，协议 v2 帧自描述几何，实验七，第 8 节）。

所以“屏幕存储”的准确描述是：**帧缓冲 = 存储介质，屏幕 = 每帧 200 Mbit 的并行走廊**。这个走廊本身是有工程价值的，代价是必须持续刷新、断电即失、且只能“写”不能“读”（要读必须加一只眼睛——相机）。

---

## 1. 实验一：把文件写进屏幕，逐位读回来（真实 X 帧缓冲）

做法不是“内存里自己画图再自己比对”，而是：编码成像素图 → 用 ImageMagick `display -window root` 真的写进 X 服务器的根窗口 → 用 `import -window root` 截回合成后的帧缓冲 → 解码 → 比对 SHA256/CRC32。全程过一个真实的显示服务栈。

| 分辨率 | 每像素 | 单帧载荷 | 误码率 | CRC | 像素级不一致 |
|---|---|---|---|---|---|
| 1920×1080 | 1 bit | 247.3 KiB | 0 | 通过 | 0 / 2,073,600 |
| 3840×2160 | 1 bit | 1000.8 KiB | 0 | 通过 | 0 / 8,294,400 |
| 1920×1080 | 2 bit | 494.6 KiB | 0 | 通过 | 0 |
| 1920×1080 | 4 bit | 989.2 KiB | 0 | 通过 | 0 |
| 1920×1080 | 8 bit | 1978.4 KiB | 0 | 通过 | 0 |
| 1920×1080 | RGB 24 bit | 3 × 195.3 KiB | 0 | 三通道全过 | 0 |

**零误码是必然的，不是本事**：截屏走的是同一条 DRAM 总线，等于自己读自己。它证明的只有一件事——像素编码/解码链路是通的。要测真实的“存储介质”上限，中间必须插一只相机。

另外实测了一个人类可读的用例：把 216 字节的中文写进 1080p 一帧，读回来 SHA256 完全一致（`src/demo_file_roundtrip.py`）。

从真实截屏里抠出 16×16 个像素，就是 32 字节，每个格子 1 bit——这就是“屏幕存储”最底层的颗粒度：

![像素](results/fig_pixels.png)

![容量](results/fig_capacity.png)

---

## 2. 实验二：中间插一只相机，容量塌两个数量级

现实通道：屏幕 → 自由空间 → 镜头离焦（σ px）→ 传感器欠采样（2 相机像素/屏幕像素）→ 噪声 / JPEG → 网格复原 → 判决。扫描“格子边长 × 每格比特数 × 离焦量”，得符号错误率 SER。

![通道](results/fig_channel.png)

读法很简单，而且和物理直觉完全一致：

- **格子必须比模糊大一个量级**。1 bit/格要活下来，格子边长 ≳ 3–4σ；2 bit/格要 ≳ 8σ。
- 像素级（1 px/格）在相机下**必然死**：σ=1.5 px 时 1 px 棋盘格的调制传递函数几乎为 0，SER 36%。
- 容量换鲁棒性换来换去，最好的可用工作点只有几十 KB：

| 离焦 σ | 最佳可用工作点（SER<0.1%） | 单帧有效容量 |
|---|---|---|
| 0.5 px | 2 px/格 × 1 bit | 61.8 KiB |
| 1.0 px | 3 px/格 × 1 bit | 27.4 KiB |
| 1.5 px | 6 px/格 × 1 bit | 6.8 KiB |
| 2.5 px | 8 px/格 × 1 bit | 3.9 KiB |

对比一下：同一块 1080p 屏幕，数字自环能装 1978 KiB，加一只相机后掉到 6.8 KiB —— **约 1/290**。这不是实现问题，是光学分辨率的面积惩罚（格子边长每翻一倍，容量除以 4）。

外部工作也印证这个量级：MIT 的 LCD→单反链路做到了 1 像素 1 比特、每帧 4.96 Mbit、BER 10%，但符号尺寸取 4 px 时才在 1 m 处零错误（`dspace.mit.edu/.../paper.pdf`）；商用二维码式屏幕通信（RGB 动态 QR + 手机）约 450 kbit/s（IEEE 6458082）；环境光型屏-相机链路 SunBox 只有 2–10 kbps。

---

## 3. 实验三：让屏幕自己算加法

像素格 = 元胞，刷新帧 = 时钟节拍，做一台 **32 位行波进位加法器**：进位波每帧向右爬一格，已定稿的和逐列点亮。**每一帧都真的上屏、真的截回来、再从像素里读回状态**，和理论状态逐格比对。

- 32 个节拍，33 帧，**每帧“读回状态 vs 理论状态”不一致的格子数 = 0**。
- 屏幕读回的结果 `4831969279`，与 Python 整数加法完全一致（`3031864982 + 1800104297`）。

![加法器](results/adder.gif)

这就是“像素当元胞、刷新当钟”的完整闭环：屏幕确实是这台机器的**唯一状态载体**（没有别的地方存中间结果），只是它的状态每 16.7 ms 就被重写一次。

代价也要说清楚：32 位加法用了 32 帧。按 60 Hz 算，这台“屏幕加法器”的吞吐是 **1.9 次加法/秒**。若把整块 4K 屏铺满 38 px 宽的列，只能放下 101 位加法器，速度还是 1.9 次/秒。

**真正接近“屏幕当算力”的数字是这样来的**：如果每个像素真有自己的逻辑门，一帧 8.3M 像素 × 24 bit = 199 Mbit 的并行操作，在 60 Hz 下相当于 11.9 Tbit-op/s。这台“显示器”到面板的链路带宽本来就是 4K@60 24bit = **11.94 Gbit/s ≈ 1.49 GB/s**。所以屏幕的天赋是**空间并行**，不是时序逻辑。

---

## 4. 实验四：便宜手机当读卡器（12.2 MP 的物理相机模型）

手机那 4032×3024 = **12.2 M 像素**，是 1080p 屏（2.07 M 像素）的 5.9 倍。在 450–600 mm 距离上，整块屏占掉约 7~9 M 个相机像素，每个屏幕像素被 1.6~2.1 个相机像素覆盖。所以问题变成：屏幕上的 1 bit 格子拍照后还能不能认出来？这一节用 `phonecam.py` 做光线投影模拟（不是真拿手机拍，机器上没有摄像头）：27" 屏 597.7×336.2 mm（0.311 mm/px）、26 mm 等效焦距（f=3026 px）、高斯离焦 σ=1.4 相机像素、cos⁴ 暗角、亮度不均匀、传感器噪声 σ=2.5、JPEG 质量 88，拍一张 4032×3024 的“照片”，再定位四角 → 透视拉正 → 逐格采样解码。

![手机通道](results/fig_phone.png)

横轴格子边长、纵轴手机离屏距离；格子里是 SER 和整帧 CRC 是否通过（`results/phone.json`）：

| 距离 | 1 bit/格 可用最小格子 | 2 bit/格 可用最小格子 | 对应单帧容量（1 bit / 2 bit） |
|---|---|---|---|
| 450 mm | 4 px | 6 px（SER 0.002%） | 13.00 KiB / 11.48 KiB |
| 500 mm | 4 px | 6 px（SER 0.255%） | 13.00 KiB / 11.48 KiB |
| 600 mm | 4 px | 6 px（SER 0.036%） | 13.00 KiB / 11.48 KiB |
| 800 mm | 6 px | 8 px | 5.74 KiB / 6.50 KiB |
| 1100 mm | 6 px | 12 px | 5.74 KiB / 2.86 KiB |

- **3 px 格在所有距离都失败**（SER 1.1%–19.7%）；4 px 格（1 bit）在 450–600 mm 零错误，到 800 mm SER 0.232% 整帧 CRC 就过不去。距离每拉远一格，照在屏幕像素上的相机像素就按比例缩小：500 mm 时 1 屏幕像素 = 1.88 相机像素（4 px 格 = 7.5 相机像素），1100 mm 时只剩 0.86（4 px 格 = 3.4 相机像素）。
- 所以 `4 px/格 × 1 bit` 的工作窗口是 **约 65 cm 以内**；想隔 1 米以上读，要么把格子放到 6 px，要么 2 bit/格 用 12 px 格。
- **倾斜**（650 mm、4 px、1 bit）：yaw 8°、15° 可解（SER 0），22° 失败；roll 8°、16° 可解；yaw 10° + roll 8°、yaw 12° + roll 8° + pitch 4° 均可解。透视拉正吸收了大部分斜视，先失效的是远端格子变小、角点定位变糊。

![数据通路](results/fig_phone_pipeline.png)

**Reed-Solomon 纠错**（`reedsolo`，每块 255 字节里 223 字节数据 + 32 字节校验，32/255 = 12.5% 的校验开销）。1080p 整屏一共 52 块，扣掉帧头后每帧有效载荷 `k_data = 11,596 字节`（52 块 × 255 = 13,260 字节码字，缩水 12.5%）：

| 距离 | SER | 原生整帧 CRC | RS 纠正 | RS 后整帧 |
|---|---|---|---|---|
| 450 / 500 / 600 mm | 0 | ✓ | 0 字节 | ✓ |
| 800 mm | 0.250% | ✗ | 241 字节 | ✓ |

端到端文件：把 `README.md + fig_channel.png`（142,808 字节）切成 13 帧，在 500 mm 处逐帧“拍照→解码→RS→拼回”，SHA256 完全一致（`8ca1b2786c32d286`）。

---

## 5. 实验五：闭环加法器——屏幕是唯一的状态存储

实验三里状态在 Python 变量里、屏幕只做校验。这里把中间状态全部删掉，改成一条纯像素闭环：**上一帧从屏幕像素读回的状态 → 下一步运算 → 画成新一帧 → 真的上屏（Xvfb :77）→ 真的截屏 → 再解码**，帧与帧之间不传任何内存变量。

- 24 位加法器，45 列元胞 × 5 条带（a、b、进位 c、和 s、完成位 d）；每帧进位向右推进 1 列，共 24 个节拍。
- 输入 `a = 11843222 (0b101101001011011010010110)`，`b = 2837353 (0b001010110100101101101001)`；屏幕读回结果 `14680575`，与 Python 整数加法一致。
- 24 帧逐帧回读，**每一帧的屏幕状态与理论状态逐格一致**（`results/compute_loop.json`：`all_readback_match: true`）。

![闭环加法器](results/adder_loop.gif)

代价没变：24 位加法要 24 帧，60 Hz 下 2.5 次/秒。屏幕做“状态载体”在物理上成立，但它是**每 16.7 ms 就会消失**的载体。

---

## 6. 实验六：手机录像接收 + 手机可扫演示页

把整条链路接成普通人能操作的样子：

1. **演示页 `demo/screen_link.html`**（单文件 73 KB，不联网）。打开后是一块 1920×1080 的 canvas，用深色像素画出一帧帧数据网格（4 px/格、1 bit/格、内嵌 Reed-Solomon），每帧停 450 ms 循环播放，点一下页面进入全屏。页面里打包的是一个真实文件 `fig_pixels.png`（35,317 字节 → 清单 35,373 字节 → 4 帧）。JS 画的像素与 Python 编码结果逐字节一致（用 node 把第 0 帧渲染成 RGBA 再交给 `camcodec.decode_warped`，`ok: true`）。
2. **接收端 `src/phone_receiver.py`**：`python3 src/phone_receiver.py 照片或录像 [-o 输出目录]`。逐帧找白框四角 → 透视拉正 → 逐格采样 → 解析帧头 → RS 纠错 → 按帧号去重拼装 → 校验 SHA256。
3. **模拟手机录像**（`exp_video.py`）：1080p@30fps、3.1 MB mp4v，屏幕在 50 cm 处占画面约 86% 宽（0.88 相机像素/屏幕像素）、roll 1.5° + pitch 1.0°、离焦 0.64 视频像素、噪声 + JPEG/H.264。48 个视频帧里每 12 帧对应一个屏幕帧。

| 项目 | 数值 |
|---|---|
| 录像帧数 / 时长 | 48 帧 / 1.6 s（4 个屏幕帧 × 0.4 s） |
| 接收端解码速度 | 48 帧用 1.20 s，≈ 40 fps |
| 解出屏幕帧 | [0, 1, 2, 3]，4/4 全部 CRC + RS 通过 |
| 还原文件 | `recovered/fig_pixels.png`，35,317 字节，SHA256 一致 |
| 实测有效吞吐 | **176.6 kbit/s ≈ 22.1 KB/s**（每屏帧停 0.4 s → 2.5 屏帧/秒） |

![吞吐](results/fig_throughput.png)

后两根柱是**推算而非实测**：帧头自带帧号和 CRC，接收端不依赖额外同步，理论上每个视频帧都可以换一屏新数据——30 fps 屏帧 → 11,596 × 30 = 347.9 KB/s（2.78 Mbit/s），60 fps → 695.8 KB/s（5.57 Mbit/s）。0.4 s 的停留是保守设置，没去压它。

**一个真实踩过的坑**：4 px 格在 1080p 录像里一格只有 3.5 个相机像素，最早的角点算法（`approxPolyDP` 取整数轮廓点）只要偏 1~2 个像素，SER 就升到 1.7%，4 帧只解出 3 帧。把定位改成“轮廓点按 4 条边分组 → 各边 SVD 直线拟合 → 相邻边求交点”的亚像素版本后，4 帧 SER 全部为 0.000%。这说明这套链路的分辨率余量很薄，定位精度就是生命线——真机上还需要更稳的角点方案（更粗的格子、多帧投票、或专用定位图案）。

**命令行冒烟测试**（都实际跑过）：
- `python3 src/phone_receiver.py results/link_photo.jpg -o recovered` → 从一张 4032×3024 的照片解出 `storage.json`（2302 字节，SHA256 一致）
- `python3 src/phone_receiver.py results/phone_recording.mp4 -o recovered` → 从录像解出 `fig_pixels.png`（35317 字节，SHA256 一致）

---

## 7. 手机那几百万像素，到底够不够？

**够做“读卡器”，不够当“存储”。** 分开算：

- **读**：12.2 M 像素拍照时，屏幕占 7~9 M 个相机像素，相当于每个屏幕像素有 1.6~2.1 个相机像素（4 px 格就是 6~8 个）；正是这层覆盖让 4 px 格（1 bit）在 450–600 mm 处做到零误码。换成 1080p 录像就紧巴了：屏幕只剩 0.88 个相机像素/屏幕像素，4 px 格 = 3.5 像素，角点偏 1 px 就崩。所以“几百万像素足够把屏幕上的数据读出来”这个判断是对的，但前提是拍照而不是 1080p 录像，且距离别超过 ~65 cm。
- **存**：像素多不等于容量大。屏幕的容量是 `屏幕像素数 × 每像素比特`，不是相机像素数；经相机之后还要再打两次折——格子从 1 px 放大到 4 px（÷16）、纠错码（×87%）。1080p 屏一帧最终可靠可读 **11.6 KB**，而且这一帧 16.7 ms 后就要重写。拿它拷一部 4 GB 的电影：按实测 22.1 KB/s 要 54 小时，按 347.9 KB/s 的推算上限也要 3.4 小时，而且得一直举着手机。
- **算**：像素阵列确实天生并行（一帧 200 万~830 万路），但每路只有“亮/暗”，没有门电路和连线，所以只能做“元胞自动机”式的邻居传递（实验三/五）。它的天赋在空间并行和光输出，不在存储密度和主频。

所以结论不变，只是更完整了：**屏幕是每帧 200 Mbit 的并行走廊，手机是这只走廊的读卡器；两者加起来是一条几十~几百 KB/s 的可见光链路，而不是一块硬盘或一颗 CPU。**

---

## 8. Android APK：ScreenChip —— 可以直接装进手机来编“事情”

第二轮交的是 HTML 页 + Python 脚本；这一轮把它做成一个**能直接安装的 Android App**：`dist/ScreenChip-v1.7.apk`（minSdk 24 / Android 7.0+，targetSdk 34，APK Signature Scheme v2+v3 签名，**零第三方依赖、纯离线**；仅「接收」页的相机解码需要相机权限）。

> v1.1 相比 v1.0 多了两件事：① 格子最小到 **1 px**（每个屏幕 LED 都是 1 bit，“把所有的 LED 灯都用上”）；② App **内置相机解码**（「接收」页，Camera2 + 纯 Java 解码器，不用再靠电脑跑 Python）。
>
> v1.2 又多了第三件事（§8.8）：③ **视频导出与导入解析**——「文件」页把像素帧直接编码成 H.264 MP4 导出；「接收」页选一个视频文件（App 导出的 MP4 / 录屏 / 拍屏视频）逐帧取样 → CamDecoder 解析 → RS 纠错 → 拼回原文件并校验 SHA-256。
>
> v1.3 起（§8.9）：④ 选文件后**自动 DEFLATE 压缩**（压得动就压，清单头升级为 SC2；压不动原样走旧的 SC1），当前格子装不下时**自动调小格子**直到 1 px；预读上限提到 24 MB。
> v1.4 起（§8.8 末）：⑤ 导出的 MP4 会**发布进系统相册/视频**（Android 10+ 走 MediaStore 写 `Movies/ScreenChip/`，无需权限；Android 7~9 写公共目录 + 申请存储权限 + 通知相册扫描），修掉“提示导出成功但相册里找不到”的问题。

### 8.1 它做什么（5 个页签）

| 页签 | 做什么 |
|---|---|
| **文件** | 从系统文件选择器挑一个小文件（≤ 5 MB 预读，再按容量上限判断）→ 切成多帧、逐帧 RS 编码 → 点“全屏播放”，屏幕按**本机原生像素**画出白框像素网格，每帧停留 0.25 / 0.45 / 0.8 s 可选。播放时点一下屏幕即停止。 |
| **文字** | 输入一段文字（按 UTF-8 存成 `note.txt`），生成同样的像素帧并全屏播放；几 KB 文字 1 帧就装下。 |
| **计算** | 屏幕元胞自动机加法器：两个非负整数 + 位宽（8/16/24）→ 逐拍动画（一帧 = 一个节拍，进位从最右列往左爬一格），最终在界面报出“读自像素网格的结果 = a + b ✓”。 |
| **接收** | 用**本机后置摄像头**当读卡器：Camera2 取 YUV 帧的 Y 通道 → 盲同步识别几何 → 逐格采样 → RS 纠错 → 拼回文件并校验 SHA-256 → 写到 `Android/data/com.screenchip.app/files/Download/ScreenChip/`（见 8.7）。 |
| **说明** | 内置协议说明与使用提示（拍屏距离、格子选择等）。 |

### 8.2 自动识别屏幕像素并适配（协议 v2）

打开 App 就调用 `WindowManager.getMaximumWindowMetrics()`（Android 11+，旧系统回退 `getRealMetrics`）读出**本机真实屏幕像素 W×H** 与 dpi / 刷新率，显示在第一屏，例如：`已识别屏幕：2400 × 1080 px · 420 dpi · 60 Hz`。全屏播放时用 `getCurrentWindowMetrics()` 再读一次窗口像素（此时就是整块屏的像素），然后按下面规则现排网格：

- 格子边长 c 可选 **1 / 2 / 4 / 6 / 8 / 12 px**（设置项，**默认 1 px**），`cols = W // c − 32`，`rows = H // c − 32`；外黑边 6c、白色定位框 4c、黑隔断 6c。c=1 时每个屏幕像素就是 1 bit。
- 位图尺寸 = 窗口像素尺寸，**一格正好占 c×c 个设备像素，1:1 最近邻绘制，不缩放**（v1 固定 1920×1080 会被缩放重采样，格子边缘发糊，也浪费屏幕多出来的像素）。
- 选中的格子放不下（列数 < 128）或文件超出 16 帧容量时，App 会自动降一档格子并提示；实在放不下会在界面上直接写清楚原因。
- 顶部 30 dp 状态条（显示文件名 / 帧号 / 网格尺寸）在画布之外，不遮挡白框；画布因此是 `W × (屏高 − 30 dp)`，网格行数也随之为 `H画布 // c − 32`。
- 1920×1080 的屏 + c=4 时，v2 恰好退化为第一轮的 448×238 格布局。

**帧头升级为 128 bit 自描述几何**：`magic 0xC0DE(16) + idx(8) + n_frames(8) + payload_bits(32) + crc32(32) + cols(12) + rows(12) + tag 0xA2(8)`，后面才是载荷比特与随机填充。这样**接收端不需要预先知道对方的分辨率**：`screenlink.blind_sync()` 把白框拉正后枚举列数 `cols`，按 `p = NW/(20+cols)` 算节距、在第 0 行采 128 位帧头，谁的头能同时对上 magic、tag、cols 自洽、`rows` 合法，谁就是真几何；随后 `rows` 从帧头读出，逐格采样（3×3 点均值 + 局部白/黑归一化）→ CRC32 → 分块 RS(255,223) → 拉回文件清单校验 SHA-256。第一轮的 v1 帧（固定 1920×1080）仍能自动回退解码。

**各分辨率/格子下的容量**（每帧有效载荷 = 块数 × 223；最多 16 帧）——c=1 就是把每个 LED 都用上：2400×1080 的 2.48 M 个格子里 2,481,664 bit 全是数据/校验比特，单帧 265 KiB，16 帧 4.14 MiB（比 c=4 多 18.4 倍，比 c=6 多 46.8 倍）。但**容量大 ≠ 拍得回来**，见 8.6 的光学实测：

| 屏幕像素（横屏） | c=1（全像素） | c=2 | c=4 | c=6 | c=8 | c=12 |
|---|---|---|---|---|---|---|
| 2400×1080（6.7" 旗舰） | 2368×1048 格 · **271,168 B/帧 · 4.14 MiB/16帧** | 1168×508 · 64,670 B · 1.01 MiB | 568×238 · 14,718 B · 230 KiB | 368×148 · 5,798 B · 90.6 KiB | 268×103 · 2,899 B · 45.3 KiB | 168×58 · 892 B · 13.9 KiB |
| 1600×720（6.5" 千元机） | 1568×688 · 117,744 B · 1.80 MiB | 768×328 · 27,429 B · 428 KiB | 368×148 · 5,798 B · 90.6 KiB | 234×88 · 2,230 B · 34.8 KiB | 168×58 · 892 B · 13.9 KiB | 放不下（列数 < 128） |
| 1080×2400（6.1" 竖屏） | 1048×2368 · 271,168 B · 4.14 MiB | 508×1168 · 64,670 B · 1.01 MiB | 238×568 · 14,718 B · 230 KiB | 148×368 · 5,798 B · 90.6 KiB | 放不下 | 放不下 |

### 8.3 Java 编码器与 Python 逐字节比对

APK 里没有用任何第三方库：`RS.java` 手写 GF(2⁸)（本原多项式 0x11d、生成元 2、fcr=0）的 RS(255,223) 系统码，`FrameCodec.java` 按上面的布局画 ARGB 像素。把这两个类连同一个小工具 `android/tools/EncodeTool.java` 在桌面 JVM 上跑，和 Python 对比：

| 检查项 | 结果 |
|---|---|
| RS 编码 62 个随机/边界块 vs `reedsolo.RSCodec(32)` | 62/62 完全一致 |
| 4 帧码字 vs `screenlink.encode`（2400×1080 c6、1080×2400 c6、1920×1080 c4） | 逐字节一致 |
| Java 渲染的帧（P5 灰度）交 `screenlink.decode_warped` | 4/4 帧 `ok=True`，解出的码字与输入相等 |
| Java 渲染的帧 → 模拟拍照 → 解码 | 见 8.4 |
| `RS.decodeBlock`（v1.1 新增）vs `reedsolo.RSCodec(32).decode`：130 个码字（0~20 字节随机错误） | 130/130 一致（含 16 字节纠错成功与 >16 字节判失败） |
| `FrameCodec.decodeCodedFrame` vs Python `rs_decode`（35 KB 文件 1 帧 / 16 帧各测） | 逐字节一致 |
| **`CamDecoder`（APK 内同一份 Java 解码器，桌面 JVM 跑 `android/tools/DecodeTool.java`）** | 理想帧 c=1/2/4/6/8 全解（30~400 ms）；12 MP 模拟照片（roll 0.8°/pitch 0.4°、2°/1°、130~250 mm）c=4 全解；c=4 三帧端到端 `FrameCodec.assemble` → 还原原文件 35,317 B SHA 一致；1080p 流 c=8 在 150/200/250 mm 全解 |

### 8.4 “手机拍手机”模拟（`src/exp_apk.py` → `results/apk.json`）

用 Java 编码器渲染真实帧 → `phonecam` 模拟另一台 12 MP 手机（4032×3024、26 mm 等效、σ=1.4 px、噪声、JPEG 88）在 150 / 200 / 250 mm 处、roll 0.8° + pitch 0.4° 拍照 → `phone_receiver.decode_any`（v2 盲同步）自动识别网格并解码：

| 被拍屏幕 | 格子 | 150 mm | 200 mm | 250 mm |
|---|---|---|---|---|
| 6.7" 2400×1080 | 4 px | ✓ 0.000% | ✓ 0.000% | ✗ SER 4.32% |
| 6.7" 2400×1080 | 6 px | ✓ 0.000% | ✓ 0.000% | ✓ 0.000% |
| 6.7" 2400×1080 | 8 px | ✓ 0.000% | ✓ 0.000% | ✓ 0.000% |
| 6.5" 1600×720 | 4 px | ✓ 0.000% | ✓ 0.000% | ✓ 0.000% |
| 6.5" 1600×720 | 6 px | ✓ 0.000% | ✓ 0.000% | ✓ 0.000% |
| 6.1" 1080×2400 竖屏 | 4 px | 出画 | ✓ 0.000% | ✗ SER 4.34% |
| 6.1" 1080×2400 竖屏 | 6 px | 出画 | ✓ 0.000% | ✓ 0.000% |

（SER 只统计帧头+载荷比特，填充位两端随机源不同不计。150 mm 时小屏竖屏“出画”是物理上手机离太近没拍全。）

**端到端**：`fig_pixels.png`（35,317 B）在 6.7" 2400×1080 屏上——c=8 → 13 帧，200 mm 逐帧拍照，13 帧全解、SHA-256 一致；c=6 → 7 帧，同样全解一致。另做了一张单帧 v2 照片 `results/apk_photo_1frame_2400x1080_c8.jpg` 走命令行：`phone_receiver.py` 打印 `网格 268×103（协议 v2）` 并还原出 `storage.json`（2,302 B，SHA-256 一致）。旧的 v1 录像 `phone_recording.mp4` 与 v1 照片 `link_photo.jpg` 在新接收端下仍走回退路径解出，未被破坏。

![APK](results/fig_apk.png)

### 8.5 APK 里到底装了什么 & 怎么构建

```
dist/ScreenChip-v1.7.apk  (74,220 B；解压后 130,547 B)
├─ AndroidManifest.xml      screenOrientation=sensorLandscape, minSdk 24, targetSdk 34, v1.7 / versionCode 8,
│                           CAMERA（仅「接收」页）+ VIBRATE（仅相机解码页收到新帧震动反馈）+ WRITE_EXTERNAL_STORAGE（仅 Android 7~9，maxSdkVersion=28，写公共目录）
├─ classes.dex              com.screenchip.app: MainActivity / PixelView / AdderView / FrameCodec / RS
│                            + CamActivity / CamDecoder（v1.1，相机解码）
│                            + VideoIo（v1.2，MP4 导出 / 视频导入解析 / v1.4 发布到 MediaStore 相册 / v1.5 publishFile 发布还原文件 + 分享）
│                            FrameCodec（v1.3 起含 SC2 DEFLATE 压缩清单、encodeAuto 自动降格）
├─ res/mipmap-xxxhdpi-v4/ic_launcher.png   自绘像素芯片图标
└─ META-INF/…（v2+v3 签名，调试 keystore：android/debug.keystore）
```

构建不依赖 Gradle：`bash android/build_apk.sh` 依次 `aapt2 compile/link → javac(17, -source 11) → d8 → zipalign → apksigner`，SDK 组件（build-tools 34、platform android-34、JDK 17）放在项目根目录的 `.android-sdk/`，APK 输出到 `dist/`。

**要如实说的限制**：

1. **没有在真机或模拟器上跑过**。构建机无 KVM，起不了 Android 模拟器。做过的验证是：aapt2/javac/d8 编译通过、`aapt2 dump badging` 与 `dexdump` 核对 APK 清单和 38 个类（含内部类）、`apksigner verify` 通过、**APK 内的同一份 RS/FrameCodec 代码**在桌面 JVM 上与 Python 逐字节比对并用模拟相机端到端解回。UI 交互（文件选择器、全屏沉浸、动画、旋转）只经过代码走查，未经真机点击验证——首次真机运行若有个别机型差异，属于未验证范围。
2. **v1.1 的「接收」页（CamActivity）是新增的，同样没在真机上点过**：Camera2 的打开/权限/会话/旋转恢复都只经过编译与代码走查；**解码算法本身（CamDecoder/RS.decode/FrameCodec.assemble）** 则在桌面 JVM 上用 APK 内同一份代码对理想帧与模拟 12 MP / 1080p 照片实际跑通（见 8.3 表）。若某些机型的 YUV 行距/像素步长特殊，代码里已按 `rowStride/pixelStride` 逐行拷贝兼容，但未实测。
3. 单文件上限 **16 帧**（受帧号 8 bit 与内存策略约束）：2400×1080 屏 c=1/2/4/6/8/12 分别约 4.14 MiB / 1.01 MiB / 230 / 90.6 / 45.3 / 13.9 KiB；文件超过上限时 App 会直接提示“文件太大：这个格子大小下最多 N 字节”并建议调小格子。
4. 1 bit/格、无色彩/无多电平（v2 未扩展 bpp）；屏幕仍是易失的，停止播放数据即消失。
5. 签名是自签的调试证书：首次安装需要在系统里允许“安装未知来源应用”。

### 8.6 全像素模式：cell=1，把每个 LED 都当 1 bit（`src/exp_pixel1.py` → `results/pixel1.json`）

v1.0 的格子最小 4 px（1 bit 占 16 个像素）。v1.1 放开到 **c=1 / 2**：`cols = W − 32`、`rows = H − 32`，每个屏幕像素就是 1 bit，2400×1080 一帧 **271,168 B（265 KiB）、16 帧 4.14 MiB**，比 c=4 多 18.4×。协议不用改（几何全在 128 bit 帧头里，接收端盲同步枚举 cols 到 2368）。但接收端要跟着改，而且物理上能不能读回必须实测：

**接收端为此做的三处修改**（`src/screenlink.py`，Python 与 Java 同步）：
1. **拉正分辨率分级** `NW_TIERS=(2400, 7200, 10400)`：c≥4 时 2400 够用（每格 ≥4 拉正像素）；c=1/2 时每格只有 1~2 拉正像素会被混叠，先用 2400 盲同步失败后自动升到 7200（每格 3 拉正像素）再试。
2. **亚像素四角** `refine_quad_subpix`：轮廓拟合出的角点误差可达 4~5 个相机像素，对 c=1（每格 3.3 相机像素）是 >1 格的相位误差。新方法沿四条边各取 200 条强度剖面，找局部白/黑 50% 过零点（0.25 px 步长线性插值），再做直线拟合求交点——角点误差压到 ~0.1 px。
3. **采样点坐标**：白框轮廓落在最外圈白像素的中心（比外边界内缩 0.5 px），拉正把 w 像素映射到 nw 时格子中心在 `(10.5+c)·p` 而不是 `(10+c)·p`；对 c=4 只差 12.5% 格宽无所谓，对 c=1 正好是半个格 → 会全部落在两格边界上，必须按正确约定采样。Java 的 `CamDecoder` 同样做了「边界点 PCA 直线拟合 → 亚像素四角 → 单应性拉正」。

**光学实测（50 MP 与 12 MP 相机模型，屏幕 2400×1080 / 154.7 mm，`phonecam` 模拟：σ_blur=1.4 相机像素、读出噪声 2.5、JPEG 88、roll 0.8°+pitch 0.4°；焦比 ≈26 mm）** — 每格判定为“能读回”要求整帧经 CRC + RS 纠错后完全还原；SER 是用正式解码同款“亚像素四角 + 分级拉正”采样后与真值的逐比特误码率报告。关键数字：能分辨的最小特征受“相机横向像素数 / 屏幕横向像素数”限制：12 MP 是 4032/2400 = **1.68 相机像素/屏幕像素**（不管怎么变焦、凑多近，只要整屏入画就是这个上限），50 MP 是 8160/2400 = **3.40**。

| 相机 | 整屏最多相机像素/屏幕像素 | c=1（1 LED=1bit） | c=2 | c=4 |
|---|---|---|---|---|
| 12 MP 主摄（4032×3024） | 1.68 | ✗ 118~200 mm 全败（SER 27~38%，格内混叠） | ✗ 118~200 mm 全败（SER 3.6~21%） | ✓ 118~150 mm（SER 0）；200 mm 时只有 0.98 相机像素/格，SER 0.073% 就超过 RS 纠错能力 → 失败 |
| 12 MP 3× 长焦 | 1.68 | ✗ 350~450 mm 全败（SER 28~31%） | ✗（SER 3.0~10%） | ✓ 350~450 mm（SER 0） |
| 50 MP 高像素（8160×6120） | 3.40 | ✗ 117~200 mm 全败（SER 11~24%）；单独扫描（无倾角）显示：116 mm（3.36 相机像素/格）且**镜头模糊 σ ≤ 0.5 相机像素**才 SER 0，σ=1.0 → SER 1.4% 失败，130 mm 失败 | ✓ 117~150 mm（SER 0；每格 6.7~5.2 相机像素）；200 mm 时 0.15% 失败 | ✓ 117~200 mm（SER 0） |

**结论（实话）**：
- “把每个 LED 都用上”在**格式与 App 上已经做到**：c=1 可选、默认就是 c=1，一帧 265 KiB、16 帧 4.14 MiB；理想屏幕图（无镜头）用 Java 解码器 0.3 s 解出。
- 但**在这套真实参数模拟里（σ_blur=1.4 相机像素、read noise 2.5、JPEG 88、roll 0.8°+pitch 0.4°）c=1 一次都没读出来**：12 MP 传感器横向只有 4032 个像素，映射到 2400 个屏幕像素上 1.65 个采样点/格，混叠必错（SER 27~38%）；换成 50 MP（3.33 采样点/格）后 SER 仍有 11~24%。只有把条件放宽到 无倾角 + σ≤0.5 的锐利镜头 + 116 mm 屏刚好占满画面（3.36 px/格）才 SER=0——也就是说 **c=1 在物理上需要「50 MP 高像素模式 + 屏占满画幅 + 很锐的镜头」同时满足，容差极小**，不是拿起来就能拍。
- **c=2 + 50 MP 是“近似全像素”的实用极限**：117~150 mm、每格 5.2~6.7 相机像素，SER 0，可解；一帧 63 KiB（16 帧 1.01 MiB，是 c=6 的 11×）。日常 12 MP 相机最实用仍是 c=4~8（2400×1080 屏 16 帧 230 / 90.6 KiB）。
- 另注：手机相机的 **YUV 预览/连拍流通常最高只给 ~12 MP**（50 MP 多数机型要走拍照模式生成 JPEG/RAW）——所以 App 内置的「接收」页对 c=1/2 帮助有限；c=1/2 的 50 MP 照片可以拿 `src/phone_receiver.py` 在电脑上解（同一套算法）。

![全像素容量与光学边界](results/fig_pixel1.png)

### 8.7 App 内相机解码（v1.1 新增：`CamActivity` + `CamDecoder`，纯 Java 无 OpenCV）

「接收」页点“打开相机扫屏解码”→ `CamActivity`：Camera2 打开后置摄像头，`ImageReader(YUV_420_888)` 取本机支持的最大 YUV 尺寸（≤ ~13 MP），把 Y 平面按 `rowStride/pixelStride` 拷成紧凑灰度数组，丢给解码线程跑 `CamDecoder.decode(y, w, h)`：

1. **Otsu 阈值**（抽样直方图）→ 亮掩码 → 亮像素的**边界点**（亮且有暗邻居）。
2. 边界点里 x+y / x−y 的四个极值当粗四角 → **每条边用附近 ≤2 px 的边界点做 PCA 直线拟合** → 相邻边交点 = 亚像素角点 → 外扩 0.5 px 到白框真实外边界。
3. 四角 → 解 8×8 线性方程组得**单应性矩阵 H**（盒子坐标 (u,v) → 相机像素），所以**旋转、俯仰、近大远小都能采**（比简单仿射强：模拟里 roll 2.0°+pitch 1.0° 也能解）。
4. **盲同步**：枚举 cols（64 .. 白框边长）→ `p = 白框宽/(cols+20)` → 沿 H 采第 0 行 128 位帧头 → 校验 magic / tag / cols 自洽 / rows / len → 命中即得到 cols、rows、帧号、总帧数、载荷比特数、CRC32。
5. 逐格 **5 点十字均值**（每格 ≥3.2 相机像素时）→ **21×21 滑窗局部白/黑归一化**（可分离 max/min）→ 取比特 → **CRC32 校验** → 交给 `FrameCodec.decodeCodedFrame`（`RS.decodeBlock`，Berlekamp–Massey + Chien + Forney，纠 16 字节）→ 帧按帧号存入 `TreeMap`。
6. 收齐 n 帧 → `FrameCodec.assemble` 逐帧 RS 纠错、拼清单、**校验 SHA-256** → 写到 `Android/data/com.screenchip.app/files/Download/ScreenChip/<原文件名>`，界面显示字节数与路径；“继续扫下一份”清空重来。

**解码算法在桌面 JVM 上的实测**（`android/tools/DecodeTool.java`，与 APK 内同一份 `CamDecoder.java`）：

| 输入 | 结果 |
|---|---|
| 理想帧 2400×1080 c=1（40545 B 码字的一帧） | OK，`eq=true`，394 ms（含 2368 次候选 cols 的盲同步与 2.48 M 格采样） |
| 理想帧 c=2 / c=4 / c=6 / c=8 / c=12（2400×1080、1600×720、1080×2400） | 全 OK，`eq=true`，30~210 ms |
| 12 MP 模拟照片 2400×1080 c=4：118 mm（roll0.8°+pitch0.4°）、200 mm 同倾角、200 mm 正对、200 mm（roll 2.0°+pitch 1.0°）、roll 0.8° 单独、pitch 0.4° 单独、roll 0.4° 单独 | 7/7 OK，`eq=true`，158~178 ms |
| 12 MP 模拟照片 c=4 三帧（200 mm，roll0.8°+pitch0.4°）→ 端到端 `assemble` | 3 帧全解 → `name=fig_pixels.png len=35317 eq_original=true` |
| 1080p 相机流（1920×1440，f=1441）2400×1080 c=8 @150/200/250 mm（roll0.5°+pitch0.3°） | 3/3 OK，`eq=true`，59~71 ms |

**如实说明的未验证点**：`CamActivity` 的 Camera2 交互（权限弹窗、`onResume` 重开、SurfaceView 生命周期、部分机型的 YUV 缓冲布局）只经过编译与代码走查，没有真机。若真机上相机预览正常但一直“识别不到”，大概率是：屏幕占比太小 / 反光 / 格子太小（c=1、2 对 12 MP 流超纲）/ 相机流分辨率不够（可在「说明」页对照 8.6 的数字），此时把编码端格子调到 4~8 px、拉近到 13~20 cm。


### 8.8 视频导出与导入解析（v1.2 新增：`VideoIo.java`）

**导出（文件页 →「③ 导出成 MP4 视频」）**：把当前待发送的文件/文字，按**视频自己的像素尺寸**重新建几何（`cols = W/c − 32`，`rows = H/c − 32`，与屏幕几何同一套公式；几何全在 128 bit 帧头里，解码端盲同步不需要知道视频尺寸），逐帧渲染成白框像素网格后直接喂给系统 **MediaCodec H.264 编码器**（优先 `COLOR_FormatYUV420Flexible`，用 `getInputImage` 按 `rowStride/pixelStride` 写 Y 平面、色度填 128；不支持时退回紧凑 YUV420 字节缓冲），**MediaMuxer** 封装成 MP4：
- 视频尺寸 = 屏幕画布尺寸向下对齐 16（如 2400×1050 → 2400×1040），并自动查询本机编码器能力，不支持就按 0.95/0.9/0.85… 缩小并用新尺寸重算几何（**不缩放插值**，每个格子仍是整数个像素）；
- 10 fps，每张屏幕帧重复 **3 次 = 停留 300 ms**；**每 1 秒一个关键帧**；码率 ≈ 6 bit/像素/秒（1920×1080@10fps ≈ 10 Mbps，上限 120 Mbps）；
- 输出到 `Android/data/com.screenchip.app/files/Movies/ScreenChip/<名字>.mp4`，界面显示分辨率、几何、帧数、码率、编码器名、路径。

**导入解析（接收页 →「从视频文件解析 🎞」）**：系统选择器选任意视频（App 导出的 MP4、对全屏播放的录屏、另一台手机拍的屏幕视频）→ 后台线程：
1. `MediaMetadataRetriever` 读时长与旋转元数据；**每 100 ms** 用 `getFrameAtTime(t, OPTION_CLOSEST)` 取一帧（旋转 90/180/270 时先转回屏幕方向）；
2. Bitmap → 灰度数组 → **粗量化指纹去重**（每 17 个像素取 1 个、右移 5 位累加 hash；H.264 有损导致逐像素不完全相同，粗指纹才能识别“屏幕没换帧”）；
3. 指纹变了就交给**与相机解码同一份 `CamDecoder`**：Otsu → 亮边界点 PCA 亚像素四角 → 单应性拉正 → 盲同步枚举 cols → 逐格 5 点采样 + 局部归一化 → CRC32 → RS 纠错；
4. 收齐 n 帧 → `FrameCodec.assemble`（逐帧 RS + 清单 + SHA-256）→ 写到 `Download/ScreenChip/<原文件名>`；界面实时显示“解析到 t 秒 / 已解出 k/n 帧”。

**桌面实测（`src/exp_video_export.py` → `results/video_export.json`）**：用与 APK 内**同一份 Java `FrameCodec`** 生成 1920×1080 像素帧，ffmpeg `libx264` 编成与上面参数同样的 H.264/yuv420p/10 fps/每帧重复 3 次/GOP=1 s 的 MP4，再走两条解析路径——(a) `phone_receiver.py` 逐帧读 + 盲同步 + RS；(b) 模拟 App 的导入逻辑（逐帧取样 → 指纹去重 → `DecodeTool photos` 即 `CamDecoder` → `FrameCodec.assemble`）。源文件 `fig_pixels.png` 35,317 B：

| 格子 | 帧数（每帧有效载荷） | 码率 | MP4 大小 | 桌面接收端 | App 同款 CamDecoder 导入 |
|---|---|---|---|---|---|
| 4 px | 4 帧 × 11,596 B | 3 Mbps | 298 KB | ✓ 还原一致 | ✓ 12 次取样全部解出 → 拼装一致 |
| 4 px | 同上 | 8 Mbps | 318 KB | ✓ | ✓ |
| 4 px | 同上 | 20 Mbps | 381 KB | ✓ | ✓ |
| 2 px | 1 帧 × 51,513 B | 8 Mbps | 298 KB | ✓ | ✓（去重后只解 1 次） |
| 2 px | 同上 | 20 Mbps | 385 KB | ✓ | ✓ |
| 1 px | 1 帧 × 216,087 B | 20 Mbps | 860 KB | ✓ 一致 | ✓ 一致 |
| 1 px | 同上 | 8 Mbps | 599 KB | ✓ 一致（Python 端升采样到 2400 拉正） | ✗ `CamDecoder` 原生分辨率下 1 像素/格被 H.264 糊掉，识别不到 |

**结论**：H.264 MP4 在 **cell = 2 px 或 4 px** 时非常稳（3 Mbps 都过）；**cell = 1 px 对压缩极敏感**——每格只有 1 个像素，8 Mbps 已糊，20 Mbps 才“勉强过”。所以导出视频请用 2 px 或 4 px 格（App 里导出若当前是 1 px 会提示）。

**v1.4：导出视频保存到系统相册（修 “提示成功但相册里没有”）**。v1.2/v1.3 只把 MP4 写进应用私有外部目录 `Android/data/com.screenchip.app/files/Movies/ScreenChip/`——Android 11+ 的文件管理器看不到 `Android/data`，相册更不会索引它，所以“导出成功”却在相册里找不到。v1.4 在编码完成后增加 `publishToGallery`：
- **Android 10+（API 29+）**：`ContentValues` 插入 `MediaStore.Video.Media`（`DISPLAY_NAME=<名字>.mp4`、`MIME=video/mp4`、`RELATIVE_PATH=Movies/ScreenChip`、`IS_PENDING=1`）→ 写入字节 → `IS_PENDING=0` 提交；**不需要任何权限**，系统相册/图库的“视频”里立即可见，文件管理器 `Movies/ScreenChip/` 也能看到；应用目录仍留一份副本。
- **Android 7~9（API 24~28）**：先在 MainActivity 申请 `WRITE_EXTERNAL_STORAGE`（只在这些旧系统上声明，`maxSdkVersion=28`），再把 MP4 写到公共目录 `/sdcard/Movies/ScreenChip/` 并 `MediaScannerConnection.scanFile` 通知相册。
- 若发布失败（没给权限/系统拒绝），界面会明确写“⚠ 未能发布到相册（原因），只留在应用目录：<路径>”，不再只说“成功”。
- **未在真机验证**：发布到 MediaStore 的代码路径只经过编译与代码走查（本机无真机/模拟器）；用户已在真机上确认 v1.2/v1.3 的编码本身能跑通并弹出“导出成功”。

**如实说明的未验证点**：`VideoIo` 里的 MediaCodec / MediaMuxer / MediaMetadataRetriever 调用只能在真机运行，本机没有真机/模拟器，**只过了编译（javac + d8）与代码走查**；验证过的是它复用的 `FrameCodec` / `CamDecoder` / `RS`（APK 内同一份代码）对上面这些 H.264 MP4 解码结果。不同厂商编码器的颜色格式/步长、`getInputImage` 是否可用、muxer 行为都可能有个体差异，代码里已做 `getInputImage → YUV420 字节缓冲` 回退与 0.95~0.4 多档尺寸降级，但未在真机上实测。

### 8.9 选文件自动压缩 + 自动选格（v1.3）

“文件总是太大，转化不了”的根因有两个：① 16 帧的容量上限就那么点（2400×1080 屏：c=4 约 240 KiB、c=8 约 45 KiB；c=1 才 4.14 MiB）；② 原实现选完文件后只用当前格子硬试，放不下就报错。v1.3 做了三件事：

1. **自动 DEFLATE 压缩（清单格式 SC2）**。`FrameCodec.packPayload()` 先用 raw DEFLATE（RFC 1951，`Deflater(level=9, nowrap=true)`；Python 端 `zlib.compressobj(9, DEFLATED, -15)`）压；压缩后 + 12 字节仍比原文件小才用，否则原样走旧格式。清单布局：

   | 版本 | 布局（小端） |
   |---|---|
   | SC1（v1.0~v1.2，未压缩） | `"SC1\0"` + u16 名长 + 名字(UTF-8) + u32 数据长 + sha256(原始数据) + 原始数据 |
   | SC2（v1.3，压缩/原样） | `"SC2\0"` + u16 名长 + 名字(UTF-8) + u32 原始数据长 + sha256(原始数据) + u8 方法(0=原样,1=DEFLATE) + u32 载荷长 + 载荷 |

   sha256 永远对**原始文件**计算，接收端解压后再校验。压不动的文件（随机数据/已压缩的图/视频/zip）仍产出 SC1 → **旧接收端（v1.0~v1.2、旧 Python）照样能解**；能压的产出 SC2 → v1.3+ 接收端（`FrameCodec.unpackManifest` / `manifest.unpack`）自动解压还原。
2. **自动降格**。`FrameCodec.encodeAuto(name, data, w, h, cellWanted)`：从当前格子往下逐档试到 1 px（格子越小每帧容量越大），第一档装得下就用它，并在界面写“⚠ 当前 N px 格装不下，已自动降为 M px 格”。全屏播放、导出视频、文件页信息刷新都走这套。
3. **预读上限 5 MB → 24 MB**；仍装不下时错误信息明确说“已尝试 DEFLATE 压缩；文本/代码/JSON 能压到 1/3 以下，已压缩过的图片/视频/压缩包压不动——请选更小的文件或把格子调小”。

**实测（`src/test_manifest_compat.py` → `results/compression.json`，Java 用 APK 内同一份 `FrameCodec`，桌面工具 `android/tools/PackTool.java`）**：

| 样本 | 原始 | 清单 blob | 选择 | 压缩后载荷 | Java→Py 解 | Py→Java 解 | 两侧字节完全相同 |
|---|---|---|---|---|---|---|---|
| note.txt（中文 35.4 KB） | 35,400 | 309 B | SC2 / DEFLATE | 254 B（0.7%） | ✓ | ✓ | ✓ |
| big.txt（英文 340 KB） | 340,000 | 11,224 B | SC2 / DEFLATE | 11,170 B（3.3%） | ✓ | ✓ | ✓ |
| data.json（12.3 KB） | 12,290 | 1,031 B | SC2 / DEFLATE | 978 B（8.0%） | ✓ | ✓ | ✓ |
| zeros.bin（200 KB 全零） | 200,000 | 267 B | SC2 / DEFLATE | 211 B（0.1%） | ✓ | ✓ | ✓ |
| fig_pixels.png（35.3 KB，PNG 已压缩） | 35,317 | 29,515 B | SC2 / DEFLATE | 29,454 B（省 16.6%） | ✓ | ✓ | ✓ |
| random.bin（5 KB 随机） | 5,000 | 5,052 B | SC1 / 原样 | 5,000 B | ✓ | ✓ | ✓ |
| empty.txt / small.txt | 0 / 16 | 51 / 67 B | SC1 / 原样 | — | ✓ | ✓ | ✓ |

整条像素帧链路（`screenlink.encode` → 1920×1080 c=4 理想帧 → `decode_gray` → `manifest.unpack`）：`big.txt` 340,000 B → 压缩后 11,224 B → **1 帧**装下并还原一致（原样传输要 30 帧，超 16 帧上限根本发不了）；`fig_pixels.png` 35,317 B → 29,515 B → 3 帧 → 一致；`note.txt` 1 帧一致。Java 桌面端 `EncodeTool`（SC2）→ `DecodeTool photos`（CamDecoder → RS → assemble）对 340,000 B 文本 1 帧 `eq_original=true`，20 KB 随机数据 2 帧 SC1 同样 `eq_original=true`。

**结论**：文本/代码/JSON/日志/CSV 这类能压 5~100 倍，原本“太大”的文件大多能直接装下；已经压缩过的媒体文件压不动（这是信息论，不是 bug），这时只能换更小文件或调小格子（最大到 1 px 格 16 帧 4.14 MiB）。


### 8.10 还原出的文件落到用户能看到的地方（v1.5）

**问题**：v1.2 起「接收」页的视频解析、以及相机扫屏解码，还原出的文件只写到应用私有目录 `Android/data/com.screenchip.app/files/Download/ScreenChip/`——Android 11+ 的文件管理器和相册都看不到它；界面又只写“解析完成”，等于东西没交给用户。

**v1.5 做法**：
- `VideoIo.publishFile(ctx, name, data)`：按扩展名定类型 → 选公共位置发布，返回 `Published{ok, uri, relativePath, kind, mime}`：
  - 图片（png/jpg/gif/webp/bmp/heic）→ 相册 **Pictures/ScreenChip**（相册/图片）
  - 视频（mp4/mov/webm/mkv）→ 相册 **Movies/ScreenChip**（相册/视频）
  - 音频（mp3/m4a/wav/ogg/flac）→ 音乐 **Music/ScreenChip**
  - 其余（txt/json/bin/zip/apk/pdf…）→ **Download/ScreenChip**（文件管理器「下载」里可见）
- **Android 10+**：`MediaStore` 插入 `IS_PENDING=1` → 写字节 → `IS_PENDING=0`，不需要任何权限（`MediaStore.Downloads` 放在单独的 `VideoIo$Api29` 类里，避免旧系统类加载时解析 API 29 字段）。
- **Android 7~9**：写 `/sdcard/<Pictures|Movies|Music|Download>/ScreenChip/` + `MediaScannerConnection.scanFile`；需要 `WRITE_EXTERNAL_STORAGE`（manifest 里 `maxSdkVersion=28`），「导出视频」和「从视频文件解析」两条路径都走 `needWritePermFirst(...)` 先申请再继续。
- **界面反馈**：解析/解码完成后显示具体位置，例如「✓ 视频解析完成：共 5 帧 → a.json（978 字节），SHA-256 校验通过 → 已保存到 相册/图片：Pictures/ScreenChip/a.json …」或「⚠ 未能写入公共目录（相册/下载），只留在应用目录：<路径>（Android 7~9 需要存储权限…）」；应用私有目录仍保留一份副本。
- **分享按钮**：「接收」页与相机解码页新增「分享 / 发送」按钮（Android 10+ 的 `content://` Uri 走 `ACTION_SEND` + `FLAG_GRANT_READ_URI_PERMISSION`，可把还原文件直接发给微信/邮件等；Android 7~9 的 `file://` 不弹分享，改为提示到相册/文件管理查看）。
- 应用内「说明」页同步写明上述保存位置规则。
- **未在真机验证**：本机无真机/模拟器，MediaStore 插入、旧系统公共目录写与分享面板只过了编译（javac+d8）与代码走查；`dexdump` 确认 `VideoIo$Published`、`VideoIo$Api29` 已打进 APK。

**建议自测路径**：在 App 里编码一个文件 → 导出视频（或录屏）→ 回「接收」页“从视频文件解析”选该视频 → 完成后看提示的路径 → 打开系统相册/文件管理「下载」确认文件存在 → 点“分享 / 发送”能否把它发给别的 App。


### 8.11 文字也能导出（v1.6）

**问题**：「文字」页只有“生成并全屏播放”，没有导出按钮；导出视频的按钮只在「文件」页，所以输入的文字没法导出成视频或文件。

**v1.6 做法**（`MainActivity.buildTextPanel` / `prepareText` / `startExportVideo`）：
- 「文字」页新增两个按钮：
  - **导出成 MP4 视频 ⤓**：把输入框文字按 UTF-8 存成 `note.txt` → 走与文件页相同的 `VideoIo.exportMp4`（自动压缩 SC2、自动降格、H.264 10 fps 每帧重复 3 次）→ **发布到相册 Movies/ScreenChip**（Android 10+ 走 MediaStore 免权限；7~9 先申请存储权限），可回「接收」页“从视频文件解析”还原成 `note.txt`。
  - **存成 note.txt 到「下载」⤓**：用 `VideoIo.publishFile` 直接把原始文字写到 **Download/ScreenChip/note.txt**（文件管理「下载」可见），并出现「分享 / 发送 note.txt」按钮。
- 导出进度与结果显示在文字页自己的状态栏（原来固定写在文件页的 `fileInfo`，在文字页看不到）；文件页/文字页两个导出按钮在导出期间同时禁用。
- **未在真机验证**：只过了 javac+d8 编译与 dexdump 检查（`prepareText`、`textExportBtn` 已在 dex 中），无真机/模拟器。


### 8.12 v1.7 体验优化（诊断 / 自检 / 图片解析 / 记住设置 / 导出选项 / 提速 / 相机工具）

1. **解析失败诊断（`CamDecoder.why`）**：解码器每一步 `return null` 前都记录原因——亮区占比异常、找不到白框边界、白框边太短/太小、边线拟合失败、四角求交失败、白框尺寸异常、透视拉正失败、帧头盲同步失败、某帧载荷 CRC 失败。视频解析失败时消息里带「诊断：最后一次未解出的原因 → …」；图片解析失败同样；相机页在还没收到任何帧时每 1.5 s 把最近原因写到状态栏。桌面 JVM 测试：纯白图 → `画面亮区占比异常（100%）`；纯黑图 → `0%`；随机噪声 → `帧头盲同步失败…`。
2. **本机自检（「接收」页）**：不经过相机/相册——把当前待发送文件（没选就用内置样例文字）`encodeAuto` → 逐帧 `renderFrame` → 转灰度 → 同一份 `CamDecoder.decode` → `assemble` → 比对字节与 SHA-256；逐帧列出 ✓/✗、失败原因、编码/解码耗时。桌面用同一份 Java 源码跑过：2400×1050，cell=1/2/4/8 各 1 帧全部通过（解码 42~525 ms/帧），40 KB 随机数据 cell=4 → 3 帧全部通过并还原一致。
3. **从图片解析（「接收」页）**：`VideoIo.importImage` 解码位图（含 EXIF 旋转校正）→ CamDecoder；单帧文件直接 `assemble` + `publishFile` 发布到相册/下载；多帧文件提示这是第几帧/共几帧。适用于全屏无损截图或拍屏照片（单帧）。**未在真机验证**，且截图上方含 30 dp 状态条文字可能干扰白框定位，属尽力而为。
4. **记住设置**：`SharedPreferences("screenchip")` 保存格子边长 `cell`、每帧停留 `hold`、位数 `bits`、导出重复 `repeat`，启动时读回并校验合法性。
5. **导出选项 + 导出后分享**：文件页新增「导出 MP4 每帧重复：2 次（200 ms）/ 3 次（300 ms）」；导出成功后若拿到 `content://` 相册 Uri，文件页/文字页出现「分享 / 发送导出的 MP4 ↗」按钮。
6. **视频解析提速（`VideoIo.importVideo`）**：三段取样——先 200 ms 粗扫（自己导出的视频每帧停留 ≥200 ms 必中，收齐立即结束，取样约省一半）→ 未收齐按 100 ms 标准步长重扫 → 若已识别但缺帧再 50 ms 细扫；若标准步长仍一帧都没识别到则不再细扫。**未在真机验证**（逻辑与原 100 ms 单遍扫描等价，仅遍数与步长变化）。
7. **相机解码体验（CamActivity）**：变焦 1×/2×/3×（`SCALER_CROP_REGION`，API 21+ 通用）；「锁定曝光/对焦」切换 `CONTROL_AE_LOCK` 与 `CONTROL_AF_MODE_OFF`（若设备不支持则保持连续对焦）；每收到新帧 `vibrate(45)`（新增 `VIBRATE` 普通权限，无需用户授权）。**未在真机验证**，变焦在部分机型上可能改变预览比例。

---

## 9. 体积 / 面密度：到底能装多少

一帧的容量就是 `分辨率 × 每像素比特`，没有别的玄机。27 英寸 4K（163.4 ppi）算下来：

- 4138 像素/cm² → 24 bit/像素 → **9.93×10⁴ bit/cm² ≈ 12.1 KB/cm²**
- 整块面板（约 2006 cm²）→ **23.8 MiB**（等于一帧 4K 24bit 的 23.7 MiB，自洽）

![密度](results/fig_density.png)

| 介质 | 面密度（bit/cm²） | 相对屏幕 |
|---|---|---|
| 手写纸张 | ~1.3×10¹ | 1/7600 |
| **屏幕（24 bit/像素）** | **~9.9×10⁴** | **1** |
| 机械硬盘（HAMR，3 TB/盘片） | ~1.8×10¹¹ | ×1.8×10⁶ |
| 3D NAND（QLC，28.5 Gb/mm²） | ~2.9×10¹² | ×2.9×10⁷ |

NAND 的 28.5 Gb/mm² 出自 Samsung 280 层 QLC（ISSCC 2024）；硬盘按 Seagate Mozaic 3+ 的 3 TB/盘片、双面有效面积约 132 cm² 折算。DNA 存储按 41 EB/g（Nature 2026，1.66 bit/nt）算是另一个维度（体积密度），不参与面密度比较。

结论：**屏幕的面密度比机械硬盘低 6 个数量级、比 NAND 低 7 个数量级**，而且是易失的。它赢不了存储，也不该去赢。

---

## 10. 物理边界：为什么它注定不是存储器

![状态寿命](results/fig_latch.png)

1. **地址是逐行的**。1080p@60Hz 下每行只有 15 µs 的选通时间（16.7 ms / 1080），源极驱动同时给整行写电压，整屏写完才是一帧。
2. **保持靠电容，不靠结构**。Cs 靠 TFT 关断漏电（<1 pA）撑过一帧；液晶需要交流反转驱动，长时间直流会极化损伤。
3. **写入会磨损面板**。OLED 静态图案会因**差异老化**留下永久残影：RTINGS 的长测在每天 5 小时静态 logo 内容下，约 4000 小时出现烧屏；戴尔的面板维护建议每累计 1500 小时做一次刷新。所以“把屏幕当存储反复写同一块区域”是**在物理上烧掉那块像素**——这是屏幕唯一的“非易失存储”，而且只能写坏，不能擦净。
4. **可读性必须外挂**。屏幕只能写不能读，读要靠相机；一过相机就有离焦、摩尔纹、滚动快门、白平衡、视角、环境光六重不确定性。
5. **易失**。断电即失；哪怕不断电，也必须持续以 60 Hz 重写。这条电流（整机几十瓦）就是它的“待机功耗”。

---

## 11. 如果真把它做成芯片，三条现实路线

1. **像素级存储（最接近你的原意）**：把 SRAM 做进像素。这在硅基液晶（LCOS/SLIC）里是现成技术——每个像素背后就是一块小 SRAM，光只负责读出。代价是每个像素要几十个晶体管，像素尺寸做不小，成本按平方厘米算，只适合投影/光计算，不适合当 RAM。
2. **双稳态显示（最像“存储”的屏幕）**：电子纸靠电泳颗粒的双稳态，断电后图像能留几个月，读写次数约 10⁵ 量级。它才是真正“屏幕级非易失存储”，代价是刷新要几百毫秒。
3. **屏-相机光链路（唯一有商用价值的方向）**：不追求存，而是把屏幕当成下行光信道。已有一批系统（PixNet、ChromaCode、SunBox、动态 QR）在几十 kbps 到几 Mbit/s 量级工作，本项目的实验二给出的正是这条链路的容量-鲁棒性边界。

反过来说，如果你的目标是“用屏幕算”，那正确的抽象不是“每个像素一个晶体管”，而是“**屏幕是一块 8.3M  lane 的 SIMD 输出阵列，帧是它的时钟**”。本项目的 32 位加法器就是这个抽象的最小可运行证明。

---

## 12. 复现

```bash
git clone https://github.com/Bullobis/screen-as-chip.git
cd screen-as-chip
pip install reedsolo                       # 只有 RS 纠错需要
# —— 第一轮：桌面自环 ——
python3 src/exp_storage.py        # 实验一：真实帧缓冲逐位回环（启动 Xvfb :77）-> results/storage.json
python3 src/exp_channel.py        # 实验二：离焦通道扫描 -> results/channel.json
python3 src/exp_compute.py        # 实验三：屏幕加法器（状态在内存，屏幕校验）-> results/compute.json
python3 src/demo_file_roundtrip.py# 把一段中文写进屏幕再读回来
# —— 第二轮：手机通道 / 闭环 / 录像 ——
python3 src/exp_phone.py          # 实验四：12MP 相机模型扫描 + 倾斜 + RS + 13 帧文件端到端 -> results/phone.json
python3 src/exp_compute_loop.py   # 实验五：闭环加法器（屏幕是唯一状态）-> results/compute_loop.json
python3 src/make_demo_page.py     # 生成手机可扫演示页 demo/screen_link.html
python3 src/exp_video.py          # 实验六：合成长视频并用手机接收端解出 -> results/video.json, recovered/fig_pixels.png
# —— 接收端（可对真实手机拍的照片/录像用；v2 自动识别网格，v1 自动回退） ——
python3 src/phone_receiver.py results/phone_recording.mp4 -o recovered
python3 src/phone_receiver.py results/link_photo.jpg -o recovered
python3 src/phone_receiver.py results/apk_photo_1frame_2400x1080_c8.jpg -o recovered
# —— APK（Android App，可装进手机） ——
ANDROID_SDK=/path/to/android-sdk bash android/build_apk.sh   # aapt2 + javac + d8 + zipalign + apksigner -> dist/ScreenChip-v1.7.apk
python3 src/test_manifest_compat.py  # 8.9 SC1/SC2 压缩清单 Java<->Python 兼容 + 像素帧回环 -> results/compression.json
python3 src/exp_video_export.py    # 8.8 视频导出/导入解析：1920×1080 H.264 MP4 各码率各格子 -> results/video_export.json
python3 src/exp_pixel1.py        # 8.6 全像素 c=1/2 容量与光学边界 → results/pixel1.json + fig_pixel1.png
python3 src/make_fig_pixel1.py
python3 src/exp_apk.py             # 用 APK 里同一份 Java 编码器生成帧 -> 模拟手机拍手机 -> results/apk.json
python3 src/make_figures.py        # 出全部图
```

依赖：Python 3.12 + numpy + Pillow + matplotlib + opencv-python + scipy + scikit-image + reedsolo；系统需要 `Xvfb`、ImageMagick（`display` / `import`）；构建 APK 需要 JDK 17 + Android build-tools 34 + platform android-34（都在 `.android-sdk/` 里，脚本自动找）。脚本固定用 `:77` 虚拟屏，不碰桌面 `:99`。`phonecam.py` 是软件光线投影模拟（机器上没有 `/dev/video`），`demo/screen_link.html` 可用任何浏览器打开，再用手机拍屏幕录像/拍照即可。

```
screen-as-chip/
├─ src/
│  ├─ screen.py            # 驱动 Xvfb：上屏 + 截屏（真实帧缓冲回环）
│  ├─ codec.py             # 实验一/二用：同步行 + magic + 长度 + CRC32 + 多电平
│  ├─ camcodec.py          # 屏-相机用：白框定位 + 亚像素四角 + 透视拉正 + 逐格判决 + RS + SHA
│  ├─ manifest.py          # 文件清单：文件名/长度/分片/清单校验
│  ├─ phonecam.py          # 12MP 手机相机模型（投影、离焦、暗角、噪声、JPEG）
│  ├─ screenlink.py        # 协议 v2：几何自适应帧编码 + 接收端盲同步（自动识别 cols/rows）
│  ├─ phone_receiver.py    # 接收端 CLI：照片或录像 -> 还原文件（v2 自动、v1 回退）
│  ├─ exp_apk.py           # 实验七：APK 的 Java 编码器 -> 模拟手机拍手机
│  ├─ exp_video_export.py  # 实验八：导出 H.264 MP4 再解析（接收端 + App 同款 CamDecoder）
│  ├─ test_manifest_compat.py # SC1/SC2 自动压缩清单 Java<->Python 兼容测试
│  ├─ exp_storage.py       # 实验一
│  ├─ exp_channel.py       # 实验二
│  ├─ exp_compute.py       # 实验三
│  ├─ exp_compute_loop.py  # 实验五：闭环加法器
│  ├─ exp_phone.py         # 实验四：手机照片通道
│  ├─ exp_video.py         # 实验六：手机录像通道（生成 mp4 再解回）
│  ├─ make_demo_page.py    # 生成 demo/screen_link.html
│  ├─ demo_file_roundtrip.py
│  └─ make_figures.py
├─ demo/screen_link.html   # 手机可扫的全屏演示页（内嵌 4 帧，循环 450 ms/帧）
├─ dist/                   # ScreenChip-v1.5.apk（约 60 KB，可直接安装）+ 旧版对比
├─ android/
│  ├─ app/AndroidManifest.xml
│  ├─ app/java/com/screenchip/app/  RS / FrameCodec / PixelView / AdderView / MainActivity / CamDecoder / CamActivity / VideoIo
│  ├─ app/res/mipmap-xxxhdpi/ic_launcher.png
│  ├─ tools/EncodeTool.java        # 桌面校验工具（不进 APK）：生成参考帧
│  ├─ tools/PackTool.java          # 桌面校验工具（不进 APK）：SC1/SC2 清单打包/解包
│  ├─ tools/DecodeTool.java        # 桌面校验工具（不进 APK）：用 APK 同一份 CamDecoder 解帧/解照片
│  ├─ build_apk.sh                 # 无 Gradle 构建脚本
│  └─ debug.keystore               # 调试签名
├─ results/                # json 原始数据 + 图 + 动图 + 模拟照片/录像（apk.json、fig_apk.png…）
├─ recovered/              # 接收端还原出的文件（fig_pixels.png, storage.json）
└─ frames/                 # 闭环加法器逐帧截图
```

## 参考

- Active matrix addressing / TFT + 存储电容、逐行扫描与行时间：IEEE Technology Navigator, *Active matrix addressing*
- 液晶像素漏电与保持时间常数 τ：*Active Matrix Driving and Circuit Simulation*（Th=16 ms 设计约束）
- OLED 差异老化与烧屏：Ghent Univ., *Impact of Long-Term Stress on the Light Output of a WRGB AMOLED Display*；Dell AW2725DF 面板维护文档（1500 h 刷新）；Samsung Newsroom 引 RTINGS 4000 h 测试
- 3D NAND 面密度：Samsung 280L 1Tb 4b/cell，28.5 Gb/mm²，ISSCC 2024；Micron 232L TLC 14.6 Gb/mm²
- 机械硬盘面密度：Seagate Mozaic 3+（HAMR），3 TB/盘片
- 屏-相机链路：MIT *Simple LCD Transmitter Camera Receiver Data Link*（4 px 符号、1 m 零错误）；*LED-camera communication with RGB coding*（450 kbit/s）；SunBox（2–10 kbps，ACM IMWUT 2022）
- DNA 存储密度：*Towards density-optimal DNA storage*（1.66 bit/nt，41 EB/g）