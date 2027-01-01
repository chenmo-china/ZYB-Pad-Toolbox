#!/system/bin/sh
# usb_auto_adb.sh - 连接 USB 后自动开启 ADB（USB 调试 + 无线 tcpip 5555）
# 安装位置：/data/adb/modules/... 或 /data/adb/service.d/usb_auto_adb.sh
# Magisk 每次开机自动以 root 执行本脚本（后台常驻循环）
LOG=/data/local/tmp/usb_auto_adb.log
PORT=5555

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"; }

# 等系统启动完成，避免早期 settings 不可用
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 180 ]; do
  sleep 1; i=$((i+1))
done
log "service started (boot_completed=$(getprop sys.boot_completed))"

# 持久化 tcp 端口：adbd 每次启动都自动监听 5555（无线 adb 免手动开）
[ "$(getprop persist.adb.tcp.port)" = "$PORT" ] || setprop persist.adb.tcp.port $PORT

USB_NODE=/sys/class/power_supply/usb/online
last=""
while true; do
  online=$(cat $USB_NODE 2>/dev/null)
  if [ "$online" = "1" ]; then
    changed=0
    # 1) 打开 USB 调试总开关
    if [ "$(settings get global adb_enabled 2>/dev/null)" != "1" ]; then
      settings put global adb_enabled 1
      changed=1
    fi
    # 2) USB 配置里包含 adb
    case "$(getprop persist.sys.usb.config)" in
      *adb*) ;;
      *) setprop persist.sys.usb.config adb; changed=1 ;;
    esac
    # 3) adbd 必须在跑
    st=$(getprop init.svc.adbd)
    if [ "$st" != "running" ]; then
      start adbd 2>/dev/null
      changed=1
    fi
    # 4) 无线 tcp 端口
    if [ "$(getprop persist.adb.tcp.port)" != "$PORT" ]; then
      setprop persist.adb.tcp.port $PORT
      changed=1
    fi
    if [ "$changed" = "1" ]; then
      log "usb online: adb re-enabled (adb_enabled=$(settings get global adb_enabled 2>/dev/null), adbd=$(getprop init.svc.adbd), tcp=$PORT)"
    elif [ "$last" != "1" ]; then
      log "usb online: adb ok (adb_enabled=1, adbd=running, tcp=$PORT)"
    fi
    last=1
  else
    if [ "$last" = "1" ]; then
      log "usb unplugged"
    fi
    last=0
  fi
  sleep 2
done
