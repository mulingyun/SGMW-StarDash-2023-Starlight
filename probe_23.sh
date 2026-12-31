#!/bin/bash
# StarDash 23 款星光适配：车机接口只读诊断脚本
# 所有命令均为只读查询，不修改车机任何设置、不安装任何东西。
#
# 用法（在电脑上执行）：
#   adb connect <车机IP>:<端口>       # 无线 ADB；USB 连接可跳过
#   bash probe_23.sh [输出文件]
#
# 默认输出到 ./stardash_probe_23.txt，把该文件发回即可。
# 建议执行前先在车机上打开一次 360 全景影像界面，保持打开状态再跑脚本。

set -u
OUT="${1:-./stardash_probe_23.txt}"
ADB="${ADB:-adb}"

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "未找到 adb，请先安装 Android Platform Tools" >&2
    exit 1
fi
if ! "$ADB" devices | awk 'NR>1 && $2=="device" {f=1} END{exit !f}'; then
    echo "没有已连接的车机。请先执行 adb connect <车机IP>:<端口>" >&2
    exit 1
fi

: > "$OUT"

run() {
    printf '\n===== %s =====\n' "$1" | tee -a "$OUT"
    "$ADB" shell "$2" 2>&1 | sed 's/\r$//' | tee -a "$OUT"
}

echo "诊断开始，结果写入 $OUT"

run "00 时间" 'date'

# --- 车型与平台（对应 CarCheck.java）-------------------------------------
run "01 平台与版本" 'getprop | grep -E "ro.board.platform|ro.hardware|ro.product.model|ro.product.brand|ro.product.device|ro.build.version.release|ro.build.version.sdk|ro.build.display.id|ro.product.cpu.abi"'
run "02 SGMW 相关属性" 'getprop | grep -i sgmw'
run "03 车型代号" 'getprop persist.vendor.sgmw.vehicle.model; getprop persist.vendor.sgmw.vehicle.type; getprop ro.product.model'

# --- 系统应用（对应 CarCheck 的 F511C 检测）------------------------------
run "10 /system/priv-app" 'ls /system/priv-app/ 2>/dev/null | grep -i -E "sgmw|systemui|hvac|avm|dvr|car"'
run "11 /system/app" 'ls /system/app/ 2>/dev/null | grep -i -E "sgmw|systemui|hvac|avm|dvr|car"'
run "12 /vendor/app" 'ls /vendor/app/ 2>/dev/null | grep -i -E "sgmw|systemui|hvac|avm|dvr|car"'

# --- 360 / AVM 服务（最关键，决定有无画面源）-----------------------------
run "20 AVM 进程" 'ps -A | grep -i -E "avm|360|camera|cam"'
run "21 系统服务" 'service list | grep -i -E "avm|cam|car|dvr|vehicle"'
run "22 /data/system 下的 socket" 'ls -la /data/system/ 2>/dev/null | grep -i -E "avm|cam|360|dvr"'
run "23 avm_svr 是否存在" 'ls -la /data/system/avm_svr 2>/dev/null || echo "NO /data/system/avm_svr"'
run "24 系统/厂商目录中的 avm 文件" 'find /system /vendor -iname "*avm*" 2>/dev/null | head -80'
run "25 AVM 相关属性" 'getprop | grep -i -E "avm|360|camera"'

# --- 摄像头设备节点（推断 360 输出格式与分辨率）--------------------------
run "30 video 设备节点" 'ls -l /dev/video* 2>/dev/null; echo "--- names ---"; for f in /sys/class/video4linux/video*/name; do echo "$f: $(cat "$f" 2>/dev/null)"; done'
run "31 media 设备" 'ls -la /dev/media* 2>/dev/null'
run "32 相机相关属性" 'getprop | grep -i -E "camera|cam.|video|resolution|width|height"'

# --- VHAL / android.car（对应 VehicleState.java）-------------------------
run "40 car 服务" 'service list | grep -i car'
run "41 car/vhal 属性" 'getprop | grep -i -E "car|vhal|vehicle"'
run "42 car 相关包" 'pm list packages | grep -i -E "car|vehicle"'
run "43 dumpsys car_service" 'dumpsys car_service 2>/dev/null | head -150'
run "44 car_service 命令帮助" 'cmd car_service help 2>/dev/null | head -80'

# --- 状态栏 / SGMWBus（对应 DvrStatusBar / StatusIconOverlay）------------
run "50 SystemUI 与 SGMW 包" 'pm list packages | grep -i -E "systemui|sgmw|launcher"'
run "51 DVR 属性" 'getprop | grep -i dvr; getprop persist.vendor.sgmw.support.dvr'
run "52 总线相关属性" 'getprop | grep -i -E "bus|sgmw.bus"'

# --- root adb / 存储（对应 RootShell.java / Storage.java）----------------
run "60 adb 安全开关" 'getprop ro.adb.secure; getprop service.adb.tcp.port; id'
run "61 内部存储" 'df -h /storage/emulated/0 2>/dev/null; ls -ld /storage/emulated/0 2>/dev/null'

echo "诊断完成，结果已写入 $OUT"
