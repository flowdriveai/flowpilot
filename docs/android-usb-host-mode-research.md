# Diagnosing Android USB host dropouts and slow reads

[Issue #46](https://github.com/flowdriveai/flowpilot/issues/46) reports USB cutoffs and missed
receive cycles on particular ROMs. This guide separates loss of the USB device from a late
read on a device that remains connected. It is based on source inspection. No phone, ROM or
Panda measurements were available to establish the cause.

## First check whether the device stays attached

Use a bench setup with a known working peripheral. Keep the phone, cable, adapter, peripheral
firmware, power arrangement and traffic pattern fixed when comparing ROMs. Record the phone
model, Android build, kernel version and Flowpilot revision. Note the screen and charging
state. Capture the same information from a working setup if one is available.

1. Check that the phone supports [Android USB host mode](https://developer.android.com/develop/connectivity/usb/host).
   An app can check `android.hardware.usb.host`, enumerate devices through `UsbManager.getDeviceList()`
   and check permission for the selected device. Record attach and detach events separately
   from failures to open or claim the interface.
2. If the device is absent from the list, try a known working host adapter and cable on the
   same phone. If it appears briefly and then disappears, correlate the detach time with
   available kernel or Android USB logs. Look for a reset, disconnect or role change. Check
   whether a different known working peripheral stays attached under the same conditions.
3. If the device stays present, check permission again after reconnecting. Record the device
   and endpoint selected by the app, the return code for each failed operation and its time.
   Permission errors, a slow transfer and a physical disconnect need different evidence.
4. If stalls follow a period of inactivity, compare continuous traffic with a controlled idle
   interval. Where the ROM exposes them, record the device's `power/control` and
   `power/runtime_status` before and after the gap. The [Linux USB power management guide](https://docs.kernel.org/driver-api/usb/power-management.html)
   explains runtime suspend. An `auto` policy permits suspend and alone cannot establish that
   a device actually suspended.

### Does host mode require a separate OTG adapter?

A compatible direct connection may already negotiate the required host role. If the phone
does not enter that role, there is no portable Android app setting that guarantees it.
Check the phone's connector, supported cable arrangements, power requirements, controller
driver and vendor role policy. An app needs the device to be enumerated before it can open
it. A permission prompt cannot change the physical connection.

For ROM developers, compare the working and failing kernel configurations and device trees.
The [Linux dual-role binding](https://github.com/torvalds/linux/blob/master/Documentation/devicetree/bindings/usb/usb-drd.yaml)
lists `host`, `peripheral` and `otg` for `dr_mode`. Verify which controller driver uses that
binding and which driver selects the active role on this phone. The upstream
[extcon implementation](https://github.com/torvalds/linux/blob/master/drivers/extcon/extcon.c)
exposes read-only state. Treat sysfs observations as device-specific. Do not force a power
role or change wiring to diagnose a data transfer delay.

## Measure timing with or without a Panda

Without a Panda, use a bench peripheral that produces a repeatable USB bulk IN stream with
known sequence numbers. Keep the endpoint, transfer size, read timeout and sender rate
constant across runs. Record the negotiated speed if available. A storage copy can measure
throughput but cannot establish the latency of periodic reads.

- On each ROM, run the same sequence of active traffic, idle time and resumed traffic. Repeat
  it and record the duration and number of samples. Use a monotonic clock for elapsed time.
- For each read record the start, end, return code, bytes received and any sequence gaps.
  Separate the time waiting to start a read from the time inside the transfer. Record empty
  reads, errors, resets and detach events even when no data arrives.
- Report median, p95, p99 and maximum read time, counts above 10 ms, bytes per second,
  missing sequence numbers and disconnects. Compare the same phases and traffic rates.
  A 10 ms read consumes one Flowpilot receive period by itself. Shorter reads may still leave
  too little time for the rest of the loop.
- Repeat with the actual Panda on the bench before attributing a Flowpilot failure to the
  ROM. A generic peripheral cannot reproduce Panda framing, firmware timing or contention
  with other operations in `boardd`.

## Relate the measurements to Flowpilot

- [`can_recv_thread`](../selfdrive/boardd/boardd.cc#L269-L312) targets one iteration every
  10 ms. It reads each Panda in sequence, constructs a CAN message, publishes it and then
  checks the deadline. Instrument the start of each iteration, each receive call, publishing
  and the deadline check. Include the number of connected Pandas.
- [`Panda::can_receive`](../selfdrive/boardd/panda.cc#L474-L487) requests up to
  [`RECV_SIZE` (16 KiB)](../selfdrive/boardd/panda.h) from endpoint `0x81`.
  [`Panda::usb_bulk_read`](../selfdrive/boardd/panda.cc#L274-L300) holds the Panda's
  `usb_lock` while calling `libusb_bulk_transfer` and retrying errors while connected.
  Measure time waiting for the lock separately from time in each transfer. Capture the
  return code and transferred byte count before any retry.
- The default timeout is zero. The [libusb synchronous I/O reference](https://libusb.sourceforge.io/api-1.0/group__libusb__syncio.html)
  defines that as an unlimited wait. This allows a long wait but does not show that one
  occurred. On timeout the wrapper leaves the retry loop and returns the transferred byte
  count. A nonempty result can still reach the packet decoder. Any experiment with a finite
  timeout needs bench tests for partial transfers, packet boundaries, empty reads, reconnects
  and data loss. A per-transfer timeout cannot bound lock wait or the entire receive loop.

### Interpreting the missed-cycle warning

The warning is gated on ignition and the integer quotient of lateness divided by the 10 ms
period being greater than one. A deadline missed by 12 ms yields a quotient of one and no
warning. At 20 ms late the quotient is two. These figures measure lateness relative to the
deadline, separate from total iteration time. After an overrun the code schedules the next
deadline relative to the current time. Counting warnings therefore misses shorter overruns
and cannot recover total drift.

When reporting a comparison, include the two builds, the exact bench workload, the latency
summary and a short timestamped excerpt around a failure. Remove device identifiers and
unrelated log contents. State which stage was slow or which event preceded a detach, and
list any stages that could not be measured.
