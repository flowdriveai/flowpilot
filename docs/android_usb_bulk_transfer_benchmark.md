# Android USB bulk-transfer benchmark

This utility provides repeatable Android USB host measurements for investigating
USB latency and missed cycles (Flowpilot issue #46). It measures Android's
synchronous bulk-IN API without changing kernel settings or requiring root.

## What it records

- Transfer size, elapsed time, bytes received, and measured throughput.
- Successful, zero-length, and no-data/timeout transfer counts.
- p50, p95, p99, and maximum time spent in each bulkTransfer() call.
- p95 and maximum gap between transfer completions.

Latency samples include calls that return no data. Android's
UsbDeviceConnection.bulkTransfer() returns -1 for a failed or timed-out transfer,
so this API cannot reliably separate those cases; the utility labels them
together rather than claiming they are all timeouts.

## Integration

The caller must obtain USB permission, open the device, and claim the interface
before invoking the benchmark. Select a bulk-IN endpoint from the claimed
interface. Example:

    UsbDeviceConnection connection = usbManager.openDevice(device);
    if (connection == null || !connection.claimInterface(intf, true)) {
      throw new IllegalStateException("Unable to open/claim USB interface");
    }

    UsbBulkTransferBenchmark.Result result =
        UsbBulkTransferBenchmark.run(
            connection, bulkInEndpoint,
            4096,   // transfer size in bytes
            60000,  // measurement duration in ms
            20,     // per-transfer timeout in ms
            10);    // warm-up transfers

    Log.i("UsbBenchmark", result.toCsvRow());
    connection.releaseInterface(intf);
    connection.close();

The sample assumes usbManager, device, intf, and bulkInEndpoint were selected
by the caller. It intentionally does not add an activity, permission receiver,
or automatic device selection to Flowpilot's main application.

## Suggested comparison matrix

Run the same device, cable, endpoint, transfer size, and duration for each
condition. Repeat each run at least three times and retain the raw CSV rows.

| Variable | Comparison |
|---|---|
| Screen | on vs. off |
| Power | default policy vs. a documented, supported no-autosuspend configuration |
| Topology | direct connection vs. powered hub |
| Transfer size | 64, 512, 4096, and 16384 bytes |
| ROM | stock vs. custom ROM on the same phone |

Record phone model, Android version, ROM/build fingerprint, USB device VID/PID,
endpoint address, negotiated USB speed (if available), cable/hub, screen state,
power configuration, and test date alongside the CSV.

## Safety and interpretation

- Do not run this while Flowpilot/boardd is actively communicating with a Panda.
  The benchmark claims the interface and consumes endpoint data.
- Use a USB device that continuously sends data on a bulk-IN endpoint. An idle
  device mostly measures timeout behavior, not useful throughput.
- Do not infer Panda performance directly from a generic USB-serial device.
  The test compares Android USB host paths; Panda-specific validation still
  requires Panda hardware and boardd timing logs.
- Do not write to undocumented sysfs nodes or change host/role policy as part
  of this benchmark. Record any ROM/kernel changes separately.
- This is a measurement helper, not a fix for missed cycles. It does not alter
  scheduling, USB autosuspend, CPU governors, or kernel configuration.
