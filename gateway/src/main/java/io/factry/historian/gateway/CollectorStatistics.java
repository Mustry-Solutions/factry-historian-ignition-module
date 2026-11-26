package io.factry.historian.gateway;

import com.google.protobuf.util.Timestamps;
import com.inductiveautomation.ignition.gateway.storeforward.engine.EngineInformation;
import io.factry.historian.proto.Statistics;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The collector statistics Factry keeps in its internal database (measurement "statistics"),
 * reported with CreateStatistics as Factry's own collectors do (checked against its OPC UA
 * collector 2.6.0 on Factry v8.2.3): one row a minute, holding that minute's counts, not running
 * totals. Points sent are the points Factry took; good and bad split them by status, Good against
 * every other one.
 * <p>
 * A row Factry does not take (unreachable, no internal database, an older Factry) waits here and
 * is sent later with its own time, as Factry's collectors do, so the counts and the backlog during
 * an outage are not lost. Nothing here touches the writes, the profile status or the health: it
 * only reads counters.
 * <p>
 * Factry stores every field of a row, a field left unset as 0. So the row has the gateway host's
 * free disk space and CPU usage, which Java reads the way Factry's collectors report them. Memory
 * usage and system uptime stay 0: Java has no reading for them that means the same on every
 * system.
 */
final class CollectorStatistics {
    private static final Logger logger = LoggerFactory.getLogger(CollectorStatistics.class);

    /** The rows kept while Factry does not take them: a day at one a minute. Then the oldest go. */
    static final int MAX_ROWS = 24 * 60;
    /** Rows sent per run, so catching up after an outage does not hold up the scheduler's other tasks. */
    static final int MAX_ROWS_PER_RUN = 60;

    private final HistorianMetrics metrics;
    private final LongSupplier clock;
    private final long startedAt;
    private volatile String prefix;

    private final Deque<Statistics> rows = new ArrayDeque<>();
    /** The counters at the last row, to take each interval's share of them. */
    private long goodBefore;
    private long notGoodBefore;
    /** Whether Factry's refusal was logged; it is said once, and once more when it ends. */
    private boolean refused;

    CollectorStatistics(String historianName, HistorianMetrics metrics) {
        this(historianName, metrics, System::currentTimeMillis);
    }

    CollectorStatistics(String historianName, HistorianMetrics metrics, LongSupplier clock) {
        rename(historianName);
        this.metrics = metrics;
        this.clock = clock;
        this.startedAt = clock.getAsLong();
    }

    /** The host's CPU usage in percent since the last call, as the gateway's own status page reads it. */
    private static double cpuUsage() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            double load = os.getCpuLoad();
            // Negative or NaN when the JVM cannot tell. Factry drops a row that holds a NaN.
            return load >= 0 ? load * 100 : 0;
        }
        return 0;
    }

    /** The profile was renamed; Ignition keeps this instance. */
    void rename(String historianName) {
        prefix = "Historian '" + historianName + "': ";
    }

    /** New settings point at another collector: what was counted and kept belongs to the old one. */
    synchronized void startOver() {
        rows.clear();
        goodBefore = metrics.getSentGoodPointCount();
        notGoodBefore = metrics.getSentNotGoodPointCount();
    }

    /**
     * Adds the row of the interval that ends now and sends the rows Factry has not taken yet,
     * oldest first.
     *
     * @param engine  the profile's store and forward engine, for the backlog
     * @param dataDir the gateway's data directory, where store and forward keeps its disk cache
     */
    synchronized void report(FactryGrpcClient grpcClient, Optional<EngineInformation> engine, File dataDir) {
        long now = clock.getAsLong();
        long good = metrics.getSentGoodPointCount();
        long notGood = metrics.getSentNotGoodPointCount();
        rows.add(Statistics.newBuilder()
                .setTimestamp(Timestamps.fromMillis(now))
                .setCollectorUptime((now - startedAt) / 1000.0)
                .setCollectorPointsSent(good - goodBefore + notGood - notGoodBefore)
                .setCollectorGoodPoints(good - goodBefore)
                .setCollectorBadPoints(notGood - notGoodBefore)
                // Quarantined records count too: the module moves them back to pending every 30 s.
                .setBufferCurrentSize(engine.map(e -> (long) e.totalPending() + e.totalQuarantined()).orElse(0L))
                .setSystemFreeDiskSpace(dataDir.getUsableSpace())
                .setSystemCPUUsage(cpuUsage())
                .build());
        goodBefore = good;
        notGoodBefore = notGood;
        if (rows.size() > MAX_ROWS) {
            rows.remove();
        }

        try {
            for (int sent = 0; sent < MAX_ROWS_PER_RUN && !rows.isEmpty(); sent++) {
                grpcClient.createStatistics(rows.peek());
                rows.remove();
            }
            if (refused) {
                refused = false;
                logger.info(prefix + "Factry takes the collector statistics again");
            }
        } catch (Exception e) {
            String line = prefix + "Factry did not take the collector statistics ("
                    + WriteHealth.describe(Status.fromThrowable(e)) + "). Collecting data is not affected.";
            if (refused) {
                logger.debug(line);
            } else {
                refused = true;
                logger.warn(line + " The module keeps up to a day of them and sends them once Factry takes"
                        + " them. Until then this is logged at debug level.");
            }
        }
    }
}
