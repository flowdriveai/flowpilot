# USB Optimization Guide for Flowpilot

If you are experiencing "missed cycles" in `boardd`, your Android device is likely throttling the USB bus or entering a power-saving state. Follow these steps to stabilize the connection.

## 1. Disable USB Autosuspend
Most Android kernels aggressively suspend USB devices. You can disable this via ADB:
```bash
# Run these commands as root
echo -1 > /sys/bus/usb/devices/usb1/power/autosuspend_delay_ms
echo "on" > /sys/bus/usb/devices/usb1/power/control
```

## 2. Kernel Governor
Ensure your CPU is not in "powersave" mode, which increases interrupt latency for USB packets.
```bash
echo "performance" > /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor
```

## 3. ROM-Specific Fixes
If you are using a custom ROM (LineageOS/PixelExperience), ensure "USB Debugging" is enabled and "Disable USB Audio Routing" is checked in Developer Options, as audio routing can sometimes interfere with USB bulk transfers.
