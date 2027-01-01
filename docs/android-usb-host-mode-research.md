# Android USB host mode: research report

Research deliverable for [issue #46](https://github.com/flowdriveai/flowpilot/issues/46):
"Why some devices with specific ROMs have problems regarding USB cut off and slow USB
access leading to missed cycles in panda's boardd thread", plus the questions raised in
the thread: what kernel/ROM changes are needed to put Android into USB host mode
*without* an OTG cable, and how to measure USB throughput generically (without panda
hardware on hand) so results are comparable across ROMs.

This report is grounded in this repository's code:

- `selfdrive/boardd/boardd.cc` — `can_recv_thread()`, the 100 Hz receive loop
- `selfdrive/boardd/panda.cc` — `Panda::usb_bulk_read()`, `Panda::can_receive()`
- `selfdrive/boardd/panda.h` — `TIMEOUT`, `RECV_SIZE`

---

## 1. What USB host mode on Android is

USB on Android is dual-role by default: a port can act as

- **peripheral (device/gadget)** — the phone is the USB device, e.g. when plugged into a
  PC or a charger, and
- **host** — the phone supplies VBUS (5 V) and enumerates a connected peripheral. This is
  what "USB OTG" (On-The-Go) means, and what flowpilot needs on a phone/tablet mounted in
  a car to talk to a panda via libusb.

Host vs. peripheral is *not* a single software flag. The role is decided by hardware and
kernel policy in three layers:

| Layer | Decides | Where it shows up |
|---|---|---|
| Cable / connector detect | ID pin (micro-USB) or CC pull resistors (USB-C) | `dmesg`, `usbfscfg`/`init` logs |
| Role policy (TCPM / extcon / vendor HAL) | which role wins when both are possible | `/sys/class/usb_role/*/role`, `/sys/class/extcon/*/state`, `/sys/class/typec/port*/data_role` |
| Controller driver mode | dwc3/mtu3/ci_hdrc compiled and configured as host-only, device-only, or dual-role | device tree `dr_mode = "otg" \| "host" \| "peripheral"`, `CONFIG_USB_DWC3_DUAL_ROLE` etc. |

Historically the OTG **cable** (ID pin grounded, or CC resistor on USB-C) was the only
reliable way to force host. Modern kernels expose software levers that make an OTG cable
unnecessary — see section 3.

## 2. Why "USB cut off and slow access" happens on specific ROMs

The reported failure mode — the panda works on some ROMs, stalls or drops on others — is
almost never a libusb bug. In order of how often it is the actual cause:

1. **USB autosuspend (power management).** Most Android kernels enable
   `usbcore.autosuspend` (default 2–4 s idle). When the port autosuspends, the first
   transfer after wake pays a resume cost of tens to hundreds of milliseconds, and on some
   controllers the *device* also drops off the bus ("cut off") and re-enumerates. A 100 Hz
   loop with a 10 ms budget cannot absorb that; this single factor explains most
   ROM-dependent stalls.
2. **Role policy differences.** ROMs ship different vendor kernels. Some expose
   `/sys/class/usb_role` or an extcon "USB-HOST" node; some force host only when an ID pin
   is present; some gate VBUS on OTG detection. A ROM that never switches to host (or
   switches back to device on screen-off) produces exactly "USB cut off".
3. **VBUS current limits.** In host mode the phone must supply 5 V. Many phones limit the
   port to ~500 mA (some less without a "boost" prop). An unpowered hub or a hungry
   peripheral browns out → repeated re-enumeration storms that look like cut off.
4. **Doze / App Standby / thermal limits.** When the flowpilot app is backgrounded, CPU
   cores are capped and `kworker`/IRQ threads handling USB completion can be starved,
   raising latency independent of the USB stack itself.
5. **Full-speed fallback.** A bad cable or a FS-only hub drops the link from 480 Mbps to
   12 Mbps. Bulk transfers then queue for many milliseconds per packet — "slow access".
6. **Scheduler priority.** Android schedules userspace threads best-effort by default.
   The thread doing blocking `libusb_bulk_transfer` can be preempted by UI/foreground
   work, so even a healthy USB path shows multi-millisecond latency spikes.

Note the asymmetry: causes 1, 3, 4, 5, 6 affect *any* host-mode Android device, but their
severity is ROM-specific (kernel defaults, vendor power HAL, Doze implementation), which
is why the same panda + phone works on one ROM and not another.

## 3. Getting Android into host mode without an OTG cable

What the thread asked: "what changes in kernel or rom are needed to put android in host
mode without using OTG cable". Levers, in descending order of generality:

### 3.1 Kernel-side (no code change, config/policy only)

- **Device tree:** the port must be `dr_mode = "otg"` (or `"dual"`), not `"peripheral"`.
  A `peripheral` DT node can never become host in software.
- **Kernel config:** dual-role controller support must be compiled in, e.g.
  `CONFIG_USB_DWC3_DUAL_ROLE` / `CONFIG_USB_MTU3_DUAL_ROLE` / `CONFIG_USB_ROLE_SWITCH`,
  `CONFIG_TYPEC`, `CONFIG_EXTCON`.
- **Boot-time role:** kernel cmdline or init script can force the role at boot:
  - `usbcore.autosuspend=-1` (also fixes cause #1 above),
  - some vendor kernels honor `androidboot.usbcontroller` / vendor props such as
    `persist.sys.usb.config=host` (legacy; only honored by ROMs that parse it).

### 3.2 Runtime role switching (root required, no cable)

```sh
# Generic role-switch class (kernel with CONFIG_USB_ROLE_SWITCH):
ls /sys/class/usb_role/
echo host > /sys/class/usb_role/<ctrl>/role
cat  /sys/class/usb_role/<ctrl>/role        # expect: host

# extcon-based (older kernels / MTK):
ls /sys/class/extcon/
echo USB_HOST > /sys/class/extcon/extconX/state   # name varies per SoC

# USB-C TCPM (changes data role; VBUS policy stays with the port manager):
echo host > /sys/class/typec/port0/data_role
```

Caveats:

- Forcing `data_role=host` does **not** guarantee VBUS on. Some ROMs need
  `persist.sys.vbus.override=1`-style vendor props, or the port simply cannot source 5 V
  above a threshold without a powered hub.
- Screen-off often reverts the role. Persistent fixes belong in an init script
  (`on property:sys.boot_completed=1`) or in the flowpilot app via a root shell at start.

### 3.3 ROM/app-side

- Register the app as the USB host owner (`android.hardware.usb.action.USB_DEVICE_ATTACHED`
  intent filter + `device_filter.xml`) so the framework grants permission automatically.
- Exclude the app from Doze (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) and keep a
  foreground/persistent notification alive; this addresses cause #4.
- If the ROM's USB HAL owns the port and refuses host, the only remaining lever is a
  kernel/DT rebuild (3.1) — this is the real "kernel or ROM change" answer.

## 4. Why `boardd` misses cycles — code-level analysis

`can_recv_thread()` in `selfdrive/boardd/boardd.cc` runs at 100 Hz:

```cpp
const uint64_t dt = 10000000ULL;              // 10 ms budget
uint64_t next_frame_time = nanos_since_boot() + dt;
...
for (const auto& panda : pandas) {
  comms_healthy &= panda->can_receive(raw_can_data);   // blocking USB read
}
... publish "can" ...
uint64_t cur_time = nanos_since_boot();
int64_t remaining = next_frame_time - cur_time;
if (remaining > 0) {
  std::this_thread::sleep_for(std::chrono::nanoseconds(remaining));
} else {
  if (ignition) {
    if ((int)-1*remaining/dt > 1) {
      LOGW("missed cycles (%d) %lld", (int)-1*remaining/dt, remaining);
    }
  }
  next_frame_time = cur_time;   // time base reset after a miss
}
next_frame_time += dt;
```

Every iteration is bounded by the slowest of:

1. **`Panda::can_receive()` → `Panda::usb_bulk_read(0x81, data, RECV_SIZE)`**
   (`selfdrive/boardd/panda.cc`). With `TIMEOUT 0` (`panda.h`), `libusb_bulk_transfer`
   **blocks indefinitely** until the panda delivers a full 16 KiB `RECV_SIZE` packet or an
   error occurs. Under normal operation packets arrive faster than 100 Hz so the read
   returns quickly — but when the USB path stalls (autosuspend resume, re-enumeration,
   FS fallback, VBUS brownout), the *entire 100 Hz loop* is blocked for the duration of
   the stall, because there is no bounded timeout and no asynchrony.
2. **`usb_lock` contention.** `usb_bulk_read`, `usb_bulk_write`, `usb_read`, `usb_write`
   all serialize on one mutex, so a slow control transfer (e.g. a `zap`/heartbeat
   handshake on the send path) also delays the receive path.
3. **Publishing.** `pm.send("can", ...)` copies the frame list into shared memory; this
   is small but not free, and it happens *after* the reads, so publish cost counts
   against the next iteration's budget.

Two secondary defects in the loop make the diagnosis harder:

- The "missed cycles" warning only fires when more than **one full cycle** (20 ms) of
  lateness has accumulated, so 10–19 ms stalls are invisible.
- After a miss, `next_frame_time = cur_time` **resets the time base**, so a long stall is
  reported as a burst of `(N)` missed cycles rather than one event, and the loop then
  sleeps a full `dt` from the *recovery* point — effectively dropping the catch-up window.

**Conclusion:** the missed-cycle log is a symptom aggregator, not a cause. On Android the
dominant causes are external (sections 2.1, 2.3, 2.4); the code contributes two
amplifiers: an unbounded blocking read (`TIMEOUT 0`) and a single global `usb_lock`.

### 4.1 Minimal code-level mitigation (proposal, not applied here)

A bounded read timeout converts an unbounded stall into one dropped cycle instead of an
indefinite block, and keeps the 100 Hz cadence alive:

```c
// panda.h — give the 100 Hz receive path its own bounded timeout
#define RECV_TIMEOUT_MS 5   // < half of the 10 ms loop budget
```

```cpp
// panda.cc, can_receive():
int recv = usb_bulk_read(0x81, (uint8_t*)data, RECV_SIZE, RECV_TIMEOUT_MS);
```

`usb_bulk_read` already treats `LIBUSB_ERROR_TIMEOUT` as a benign early exit
(`break; // timeout is okay to exit`), and `can_receive` already handles `recv <= 0` by
returning `true` with an empty frame list — so a 5 ms bounded read degrades gracefully:
a slow cycle instead of a stalled loop. Complementary, in order of value:

1. `usbcore.autosuspend=-1` at boot (system level; biggest single win),
2. ignore-battery-optimizations + big-core affinity for the boardd process
   (`taskset`/`sched_setaffinity`, `SCHED_FIFO` if root),
3. optional: count *actual* late iterations per event instead of resetting the time base,
   so logs distinguish one 200 ms stall from ten 20 ms stalls.

## 5. Generic measurement without panda hardware

The thread asked for "a generic way of testing the throughput of usb devices … maybe some
app or framework already exists". The measurement that matters for boardd is
**worst-case bulk-read latency**, not raw throughput, because the loop budget is 10 ms.

### 5.1 What exists already

- **Kernel side:** `usbmon` (root) records every URB with timestamps;
  `cat /sys/kernel/debug/usb/devices` shows the negotiated speed (HS vs FS) — first place
  to check for cause #5. No app needed.
- **Android userspace side:** there is no mainstream canned "USB latency benchmark" app;
  the practical framework is a ~100-line app around `android.hardware.usb`
  (`UsbManager` → `UsbDeviceConnection.bulkTransfer()`), or a libusb binary pushed via
  adb/Termux for root-enabled devices. Termux + `usbutils`/`lsusb` covers the read-only
  diagnostics (speed, autosuspend state) with zero coding.

### 5.2 Recommended test (comparable across ROMs)

1. Any steady-streaming USB device (a $5 USB-serial dongle, a second phone in accessory
   mode, or the panda itself when available).
2. Dedicated thread loop: `t0 = nanoTime(); n = bulkTransfer(ep_in, buf, size, timeout);
   t1 = nanoTime();` for sizes 64 B / 512 B / 4 KiB / 16 KiB (= `RECV_SIZE`).
3. Record a histogram of per-call latency and of inter-arrival gaps; report
   p50/p95/p99/max over ≥10 minutes.
4. Run the matrix: autosuspend on vs off, screen on vs off (Doze), root-port vs hub,
   app pinned to big core vs not. Each axis isolates one cause from section 2.

**Pass criteria for flowpilot on Android (stated once so ROMs are comparable):**
p99(bulk read + unpack) < 5 ms, max single stall < 50 ms over a 10-minute soak, and zero
re-enumerations (`dmesg` diff) during the soak. A ROM failing any of these should be
fixed at the system level (section 3/4.1) before blaming boardd.

## 6. Summary of answers to the issue's questions

- **What is it / why it matters:** host mode lets the phone power and enumerate the panda
  without a PC; it is a role decided by DT + kernel config + runtime policy, not one flag.
- **Why specific ROMs fail:** role policy, VBUS gating, autosuspend defaults, Doze and
  speed-fallback differ per vendor kernel/ROM; in this repo the failure is amplified by
  `TIMEOUT 0` (unbounded blocking read) and the single `usb_lock` in `panda.cc`.
- **Host mode without an OTG cable:** `dr_mode="otg"` + dual-role kernel config, then
  runtime role via `/sys/class/usb_role`, extcon, or Type-C `data_role`; VBUS/current and
  Doze are the usual second-order failures.
- **Fix:** system level first (`usbcore.autosuspend=-1`, battery-optimization exemption,
  root-port cabling), code level second (bounded `RECV_TIMEOUT_MS` read — proposal in
  §4.1), logging third (per-iteration late counting instead of time-base reset).
- **Generic testing:** usbmon/`lsusb` for read-only checks; a `bulkTransfer` latency
  histogram app (or Termux+libusb) for comparable ROM rankings, with the pass criteria
  in §5.2.