package ai.flow.android.usb;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Measures Android USB bulk-IN transfer latency without changing USB power policy.
 *
 * The caller owns USB permission, interface claiming, and connection lifecycle.
 * Run only when the device is not being used by Flowpilot's Panda communication
 * path; concurrent readers would invalidate the measurements and may disrupt CAN.
 */
public final class UsbBulkTransferBenchmark {
  private UsbBulkTransferBenchmark() {}

  public static Result run(
      UsbDeviceConnection connection,
      UsbEndpoint endpoint,
      int transferSizeBytes,
      int durationMs,
      int transferTimeoutMs,
      int warmupTransfers) {
    if (connection == null) throw new IllegalArgumentException("connection must not be null");
    if (endpoint == null) throw new IllegalArgumentException("endpoint must not be null");
    if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
      throw new IllegalArgumentException("endpoint must be a bulk endpoint");
    }
    if ((endpoint.getDirection() & UsbConstants.USB_DIR_IN) == 0) {
      throw new IllegalArgumentException("endpoint must be bulk-IN");
    }
    if (transferSizeBytes <= 0 || transferSizeBytes > 16384 || durationMs <= 0 || transferTimeoutMs <= 0 || warmupTransfers < 0) {
      throw new IllegalArgumentException("transfer size must be 1..16384 bytes; duration and timeout must be positive; warmup must be non-negative");
    }

    byte[] buffer = new byte[transferSizeBytes];
    for (int i = 0; i < warmupTransfers; i++) {
      connection.bulkTransfer(endpoint, buffer, buffer.length, transferTimeoutMs);
    }

    List<Long> latencies = new ArrayList<>();
    List<Long> completionGaps = new ArrayList<>();
    long bytesTransferred = 0;
    int successfulTransfers = 0;
    int noDataOrTimeouts = 0;
    int zeroLengthTransfers = 0;
    long previousCompletionNs = -1;
    long startNs = SystemClock.elapsedRealtimeNanos();
    long deadlineNs = startNs + durationMs * 1_000_000L;

    while (SystemClock.elapsedRealtimeNanos() < deadlineNs) {
      long callStartNs = SystemClock.elapsedRealtimeNanos();
      int transferred = connection.bulkTransfer(endpoint, buffer, buffer.length, transferTimeoutMs);
      long completedNs = SystemClock.elapsedRealtimeNanos();

      latencies.add(completedNs - callStartNs);
      if (previousCompletionNs >= 0) completionGaps.add(completedNs - previousCompletionNs);
      previousCompletionNs = completedNs;

      if (transferred > 0) {
        successfulTransfers++;
        bytesTransferred += transferred;
      } else if (transferred == 0) {
        zeroLengthTransfers++;
      } else {
        // Android's API reports -1 for failed or timed-out transfers; it does not
        // expose a portable distinction between timeout and other errors.
        noDataOrTimeouts++;
      }
    }

    long elapsedNs = SystemClock.elapsedRealtimeNanos() - startNs;
    return new Result(transferSizeBytes, elapsedNs, bytesTransferred,
        successfulTransfers, noDataOrTimeouts, zeroLengthTransfers, latencies, completionGaps);
  }

  public static final class Result {
    public final int transferSizeBytes;
    public final long elapsedNs;
    public final long bytesTransferred;
    public final int successfulTransfers;
    public final int noDataOrTimeouts;
    public final int zeroLengthTransfers;
    public final int samples;
    public final double throughputBytesPerSecond;
    public final double latencyP50Ms;
    public final double latencyP95Ms;
    public final double latencyP99Ms;
    public final double latencyMaxMs;
    public final double completionGapP95Ms;
    public final double completionGapMaxMs;

    private Result(int transferSizeBytes, long elapsedNs, long bytesTransferred,
        int successfulTransfers, int noDataOrTimeouts, int zeroLengthTransfers,
        List<Long> latencies, List<Long> completionGaps) {
      this.transferSizeBytes = transferSizeBytes;
      this.elapsedNs = elapsedNs;
      this.bytesTransferred = bytesTransferred;
      this.successfulTransfers = successfulTransfers;
      this.noDataOrTimeouts = noDataOrTimeouts;
      this.zeroLengthTransfers = zeroLengthTransfers;
      this.samples = latencies.size();
      this.throughputBytesPerSecond =
          elapsedNs > 0 ? bytesTransferred * 1_000_000_000.0 / elapsedNs : 0.0;
      this.latencyP50Ms = percentileMs(latencies, 0.50);
      this.latencyP95Ms = percentileMs(latencies, 0.95);
      this.latencyP99Ms = percentileMs(latencies, 0.99);
      this.latencyMaxMs = maxMs(latencies);
      this.completionGapP95Ms = percentileMs(completionGaps, 0.95);
      this.completionGapMaxMs = maxMs(completionGaps);
    }

    public String toCsvRow() {
      return String.format(Locale.US,
          "%d,%.3f,%d,%.3f,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f",
          transferSizeBytes, elapsedNs / 1_000_000.0, bytesTransferred,
          throughputBytesPerSecond, successfulTransfers, noDataOrTimeouts,
          zeroLengthTransfers, samples, latencyP50Ms, latencyP95Ms,
          latencyP99Ms, latencyMaxMs, completionGapP95Ms, completionGapMaxMs);
    }
  }

  private static double percentileMs(List<Long> values, double percentile) {
    if (values.isEmpty()) return 0.0;
    List<Long> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int index = (int) Math.ceil(percentile * sorted.size()) - 1;
    index = Math.max(0, Math.min(index, sorted.size() - 1));
    return sorted.get(index) / 1_000_000.0;
  }

  private static double maxMs(List<Long> values) {
    if (values.isEmpty()) return 0.0;
    long max = 0;
    for (Long value : values) max = Math.max(max, value);
    return max / 1_000_000.0;
  }
}
