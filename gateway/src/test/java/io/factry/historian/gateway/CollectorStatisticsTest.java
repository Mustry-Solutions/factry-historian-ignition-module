package io.factry.historian.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.codahale.metrics.Meter;
import com.codahale.metrics.MetricRegistry;
import com.google.protobuf.util.Timestamps;
import com.inductiveautomation.historian.common.model.data.AtomicPoint;
import com.inductiveautomation.historian.common.model.data.DataPointFactory;
import com.inductiveautomation.historian.common.model.data.StorageResult;
import com.inductiveautomation.historian.gateway.api.storage.StorageEngine;
import com.inductiveautomation.ignition.common.QualifiedPath;
import com.inductiveautomation.ignition.common.model.values.QualityCode;
import com.inductiveautomation.ignition.common.resourcecollection.ChangeOperation;
import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.gateway.config.ConfigurationManager;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.model.ProfileStatus;
import com.inductiveautomation.ignition.gateway.storeforward.StoreAndForwardManager;
import com.inductiveautomation.ignition.gateway.storeforward.engine.EngineInformation;
import com.inductiveautomation.ignition.gateway.storeforward.engine.EngineStatus;
import com.inductiveautomation.ignition.gateway.system.SystemManager;
import io.factry.historian.proto.Collector;
import io.factry.historian.proto.CreatePointsReply;
import io.factry.historian.proto.CreateStatisticsReply;
import io.factry.historian.proto.GetMeasurementsByFilterRequest;
import io.factry.historian.proto.HealthUpdateReply;
import io.factry.historian.proto.HealthUpdates;
import io.factry.historian.proto.HistorianGrpc;
import io.factry.historian.proto.Measurement;
import io.factry.historian.proto.Measurements;
import io.factry.historian.proto.Points;
import io.factry.historian.proto.RegisterCollectorSchema;
import io.factry.historian.proto.Statistics;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The module reports collector statistics to Factry with CreateStatistics, one row per interval.
 * The counts come from the real storage engine and client, against an in-test Factry that keeps
 * every row it takes. Reporting must never get in the way of collecting.
 */
class CollectorStatisticsTest {

    private static final long START = 1_700_000_000_000L;
    /** Stands in for the gateway's data directory. */
    private static final File DATA_DIR = new File(System.getProperty("java.io.tmpdir"));

    private Server server;
    private FactryGrpcClient client;
    private final AtomicLong now = new AtomicLong(START);
    private final HistorianMetrics metrics = new HistorianMetrics();
    private final WriteHealth health = new WriteHealth("factry-s", now::get);
    private final CollectorStatistics statistics = new CollectorStatistics("factry-s", metrics, now::get);
    private FactryStorageEngine engine;
    private FactryHistoryProvider provider;

    /** The rows Factry took, in order. */
    private final List<Statistics> rows = new CopyOnWriteArrayList<>();
    /** How Factry answers CreateStatistics. */
    private volatile Status statisticsStatus = Status.OK;
    private volatile boolean statisticsHang;
    private final AtomicInteger statisticsCalls = new AtomicInteger();
    private volatile Status createPointsStatus = Status.OK;
    /** CreatePoints calls from this one on (counted from 1) are refused; 0 for none. */
    private volatile int refuseCreatePointsFrom;
    private final AtomicInteger createPointsCalls = new AtomicInteger();
    private final List<String> healthSent = new CopyOnWriteArrayList<>();

    private class Factry extends HistorianGrpc.HistorianImplBase {
        @Override
        public void getCollector(com.google.protobuf.Empty request, StreamObserver<Collector> observer) {
            observer.onNext(Collector.newBuilder().setUuid("collector-uuid").setStatus("Active").build());
            observer.onCompleted();
        }

        @Override
        public void registerCollector(RegisterCollectorSchema request, StreamObserver<Collector> observer) {
            getCollector(null, observer);
        }

        @Override
        public void updateCollectorState(com.google.protobuf.Struct request,
                                         StreamObserver<com.google.protobuf.Empty> observer) {
            observer.onNext(com.google.protobuf.Empty.getDefaultInstance());
            observer.onCompleted();
        }

        /** Every name looked up is an Active measurement of this collector; a listing is empty. */
        @Override
        public void getMeasurementsByFilter(GetMeasurementsByFilterRequest request,
                                            StreamObserver<Measurements> observer) {
            Measurements.Builder found = Measurements.newBuilder();
            if (request.hasKeyword()) {
                found.addMeasurements(Measurement.newBuilder().setUuid("uuid-" + request.getKeyword())
                        .setName(request.getKeyword()).setStatus("Active")).setTotal(1);
            }
            observer.onNext(found.build());
            observer.onCompleted();
        }

        @Override
        public void updateHealth(HealthUpdates request, StreamObserver<HealthUpdateReply> observer) {
            request.getHealthUpdatesList().forEach(u -> healthSent.add(u.getHealth()));
            observer.onNext(HealthUpdateReply.getDefaultInstance());
            observer.onCompleted();
        }

        @Override
        public void createPoints(Points request, StreamObserver<CreatePointsReply> observer) {
            int call = createPointsCalls.incrementAndGet();
            if (!createPointsStatus.isOk()) {
                observer.onError(createPointsStatus.asRuntimeException());
            } else if (refuseCreatePointsFrom > 0 && call >= refuseCreatePointsFrom) {
                observer.onError(Status.INTERNAL.withDescription("influxdb: connection refused").asRuntimeException());
            } else {
                observer.onNext(CreatePointsReply.getDefaultInstance());
                observer.onCompleted();
            }
        }

        @Override
        public void createStatistics(Statistics request, StreamObserver<CreateStatisticsReply> observer) {
            statisticsCalls.incrementAndGet();
            if (statisticsHang) {
                return; // never answers; the client's deadline ends the call
            }
            if (!statisticsStatus.isOk()) {
                observer.onError(statisticsStatus.asRuntimeException());
                return;
            }
            rows.add(request);
            observer.onNext(CreateStatisticsReply.getDefaultInstance());
            observer.onCompleted();
        }
    }

    /** What Factry v8.2.3 answers when its internal database is not set up (seen live). */
    private static final Status NO_INTERNAL_DATABASE = Status.UNKNOWN.withDescription(
            "error creating Influx Batch of points: no database client found for internal database");

    @BeforeEach
    void start() throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .maxInboundMessageSize(Integer.MAX_VALUE)
                .addService(new Factry()).build().start();
        client = new FactryGrpcClient(InetAddress.getLoopbackAddress().getHostAddress(), server.getPort(),
                "collector-uuid", "token", false, false, null);
        engine = new FactryStorageEngine(gatewayContext(), "factry-s", new FactryHistorianSettings(), client,
                new MeasurementCache(), metrics, health);
        // What the provider's scheduled connection check does
        health.connectionChecked(client.checkConnection());
    }

    @AfterEach
    void stop() throws Exception {
        if (provider != null) {
            provider.shutdown();
        }
        client.shutdown();
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // --- what a row holds ---

    @Test
    void aRowHoldsWhatFactryTookInItsInterval() throws Exception {
        assertEquals(StorageResult.Type.SUCCESS, flush(good(1), good(2), good(3), bad(4)).type());
        after(60);
        report(5, 2);

        assertEquals(1, rows.size());
        Statistics row = rows.get(0);
        assertEquals(4, row.getCollectorPointsSent());
        assertEquals(3, row.getCollectorGoodPoints());
        assertEquals(1, row.getCollectorBadPoints(), "the point Ignition had as Bad");
        assertEquals(7, row.getBufferCurrentSize(), "pending and quarantined records of the profile's engine");
        assertEquals(60.0, row.getCollectorUptime(), "seconds since the profile started");
        assertEquals(START + 60_000, Timestamps.toMillis(row.getTimestamp()));
    }

    /** Factry's own collectors report each interval's counts (its docs: "amount per minute"), not totals. */
    @Test
    void countsArePerIntervalNotRunningTotals() throws Exception {
        flush(good(1), good(2));
        after(60);
        report(0, 0);
        flush(good(3));
        after(60);
        report(0, 0);
        after(60);
        report(0, 0);

        assertEquals(List.of(2L, 1L, 0L), rows.stream().map(Statistics::getCollectorPointsSent).toList());
        assertEquals(List.of(60.0, 120.0, 180.0), rows.stream().map(Statistics::getCollectorUptime).toList());
    }

    /**
     * Factry stores every field of a row, an unset one as 0 (seen on v8.2.3), and drops a row that
     * holds a NaN. So the row has the host's real free disk space and CPU usage; what the module
     * cannot measure the way Factry's collectors do stays 0.
     */
    @Test
    void theRowHasTheHostsFreeDiskSpaceAndCpuUsage() throws Exception {
        report(0, 0);
        report(0, 0);

        for (Statistics row : rows) {
            long free = DATA_DIR.getUsableSpace();
            assertTrue(row.getSystemFreeDiskSpace() > 0, "bytes free on the data directory's drive");
            assertTrue(Math.abs(row.getSystemFreeDiskSpace() - free) < free / 10, "about what the drive has now");
            double cpu = row.getSystemCPUUsage();
            assertTrue(cpu >= 0 && cpu <= 100, "percent, never NaN: " + cpu);
            assertEquals(0, row.getSystemMemoryUsage());
            assertEquals(0, row.getSystemUptime());
            assertEquals(0, row.getBufferDiskFlushes());
            assertEquals(0, row.getBufferErrorFiles());
            assertFalse(row.hasOther());
        }
    }

    // --- refused writes ---

    /**
     * A write Factry refuses is not sent: store and forward keeps it, so it shows in the backlog,
     * and it is counted once, when Factry takes the retry.
     */
    @Test
    void aRefusedWriteCountsOnlyOnceFactryTakesIt() throws Exception {
        createPointsStatus = Status.INTERNAL.withDescription("influxdb: connection refused");
        assertTrue(flush(good(1), good(2)).error().isPresent(), "store and forward keeps the refused flush");
        assertTrue(flush(good(1), good(2)).error().isPresent(), "and its retry");
        report(2, 0);

        createPointsStatus = Status.OK;
        assertEquals(StorageResult.Type.SUCCESS, flush(good(1), good(2)).type());
        report(0, 0);

        assertEquals(List.of(0L, 2L), rows.stream().map(Statistics::getCollectorPointsSent).toList());
        assertEquals(List.of(0L, 2L), rows.stream().map(Statistics::getCollectorGoodPoints).toList());
        assertEquals(List.of(0L, 0L), rows.stream().map(Statistics::getCollectorBadPoints).toList(),
                "a refused write is not a Bad point");
        assertEquals(List.of(2L, 0L), rows.stream().map(Statistics::getBufferCurrentSize).toList());
    }

    /** A flush sent in parts, of which Factry refuses the second: the first part is in Factry. */
    @Test
    void aFlushRefusedHalfwayCountsThePartFactryTook() throws Exception {
        String megabyte = "x".repeat(1024 * 1024);
        List<AtomicPoint<?>> points = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            points.add(point("Text" + i, megabyte, QualityCode.Good, i));
        }
        refuseCreatePointsFrom = 2;

        assertTrue(engine.storeAtomic(points).toCompletableFuture().get(30, TimeUnit.SECONDS).error().isPresent());
        report(6, 0);

        assertEquals(2, createPointsCalls.get(), "two parts of at most 4 MiB, the second refused");
        assertEquals(3, rows.get(0).getCollectorPointsSent());
    }

    // --- Factry does not take the statistics ---

    /**
     * No internal database (UNKNOWN), a Factry without the call (UNIMPLEMENTED), or Factry down
     * (UNAVAILABLE): writes, the profile status and the health stay as they are, and the log gets
     * one line.
     */
    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "UNIMPLEMENTED", "UNAVAILABLE", "PERMISSION_DENIED"})
    void aFactryThatDoesNotTakeStatisticsChangesNothingElse(String code) throws Exception {
        statisticsStatus = code.equals("UNKNOWN") ? NO_INTERNAL_DATABASE : Status.Code.valueOf(code).toStatus();

        List<ILoggingEvent> logged;
        try (LogCapture log = new LogCapture(Logger.ROOT_LOGGER_NAME, Level.INFO)) {
            for (int i = 0; i < 5; i++) {
                assertEquals(StorageResult.Type.SUCCESS, flush(good(i)).type(), "writes go on");
                after(60);
                report(0, 0);
                health.connectionChecked(client.checkConnection());
            }
            logged = log.events();
        }

        assertEquals(5, statisticsCalls.get(), "one try per interval");
        assertSame(ProfileStatus.RUNNING, health.status());
        assertEquals("Collecting", health.health());
        assertTrue(client.isConnected(), "the quarantine retry waits while this flag is off");
        FactryHistoryProvider.sendHealthUpdate(client, health);
        assertEquals(List.of("Collecting"), healthSent);
        List<ILoggingEvent> warnings = logged.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN)).toList();
        assertEquals(1, warnings.size(), "said once: " + logged);
        assertEquals(Level.WARN, warnings.get(0).getLevel());
        String line = warnings.get(0).getFormattedMessage();
        assertTrue(line.startsWith("Historian 'factry-s': Factry did not take the collector statistics (" + code), line);
        assertTrue(line.contains("Collecting data is not affected"), line);
        if (code.equals("UNKNOWN")) {
            assertTrue(line.contains("no database client found for internal database"), line);
        }
    }

    /** A Factry that never answers CreateStatistics: the call gives up at its deadline (1 s in tests). */
    @Test
    void aCallThatNeverAnswersEndsAtItsDeadlineAndChangesNothingElse() throws Exception {
        statisticsHang = true;
        flush(good(1));

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> report(0, 0));

        assertEquals(1, statisticsCalls.get());
        assertTrue(client.isConnected(), "a statistics timeout is not an outage: the quarantine retry reads this flag");
        assertSame(ProfileStatus.RUNNING, health.status());
        assertEquals(StorageResult.Type.SUCCESS, flush(good(2)).type());
    }

    /**
     * Rows Factry did not take are sent later, each with its own time and counts: nothing is
     * counted twice and nothing is lost. The log says once that Factry takes them again.
     */
    @Test
    void rowsFactryDidNotTakeAreSentLaterWithTheirOwnTimeAndCounts() throws Exception {
        flush(good(1), good(2));
        after(60);
        report(0, 0);

        statisticsStatus = NO_INTERNAL_DATABASE;
        flush(good(3), bad(4), good(5));
        after(60);
        report(4, 0);
        flush(good(6));
        after(60);
        report(9, 1);
        assertEquals(1, rows.size(), "Factry took the first row only");

        statisticsStatus = Status.OK;
        flush(good(7), good(8), good(9), good(10));
        after(60);
        List<ILoggingEvent> logged;
        try (LogCapture log = new LogCapture(Logger.ROOT_LOGGER_NAME, Level.INFO)) {
            report(0, 0);
            after(60);
            report(0, 0);
            logged = log.events();
        }

        assertEquals(List.of(2L, 3L, 1L, 4L, 0L), rows.stream().map(Statistics::getCollectorPointsSent).toList());
        assertEquals(List.of(0L, 1L, 0L, 0L, 0L), rows.stream().map(Statistics::getCollectorBadPoints).toList());
        assertEquals(List.of(0L, 4L, 10L, 0L, 0L), rows.stream().map(Statistics::getBufferCurrentSize).toList(),
                "the backlog as it was when the row was made");
        assertEquals(List.of(60L, 120L, 180L, 240L, 300L),
                rows.stream().map(r -> (Timestamps.toMillis(r.getTimestamp()) - START) / 1000).toList());
        assertEquals(10, rows.stream().mapToLong(Statistics::getCollectorPointsSent).sum(), "every point once");
        assertEquals(1, logged.stream().filter(e -> e.getFormattedMessage()
                .equals("Historian 'factry-s': Factry takes the collector statistics again")).count(), logged.toString());
    }

    /** A failed row is retried first, so rows reach Factry in time order. */
    @Test
    void aRowIsNotSentBeforeAnOlderOneThatFailed() throws Exception {
        statisticsStatus = NO_INTERNAL_DATABASE;
        report(0, 0);
        report(0, 0);
        report(0, 0);

        assertEquals(3, statisticsCalls.get(), "one try per run: the oldest row, not all of them");
        assertTrue(rows.isEmpty());
    }

    /** Factry never takes them: a day of rows is kept, then the oldest go. Catching up is spread over runs. */
    @Test
    void keepsADayOfRowsAndCatchesUpInSteps() throws Exception {
        statisticsStatus = NO_INTERNAL_DATABASE;
        flush(good(1));
        for (int i = 0; i < CollectorStatistics.MAX_ROWS + 10; i++) {
            after(60);
            report(0, 0);
        }

        statisticsStatus = Status.OK;
        after(60);
        report(0, 0);
        assertEquals(CollectorStatistics.MAX_ROWS_PER_RUN, rows.size(), "the scheduler has other work too");
        for (int i = 0; i < CollectorStatistics.MAX_ROWS / CollectorStatistics.MAX_ROWS_PER_RUN; i++) {
            report(0, 0);
        }

        assertEquals(START + 12 * 60_000, Timestamps.toMillis(rows.get(0).getTimestamp()),
                "the 11 oldest rows went: 10 over the limit, and one for the row made when Factry came back");
        long last = Timestamps.toMillis(rows.get(rows.size() - 1).getTimestamp());
        assertEquals(now.get(), last, "caught up");
        for (int i = 1; i < rows.size(); i++) {
            assertTrue(Timestamps.compare(rows.get(i - 1).getTimestamp(), rows.get(i).getTimestamp()) <= 0,
                    "in time order");
        }
    }

    /** New settings for another collector: counts and rows of the old collector are not sent as the new one's. */
    @Test
    void anotherCollectorStartsOver() throws Exception {
        statisticsStatus = NO_INTERNAL_DATABASE;
        flush(good(1), good(2));
        report(0, 0);
        flush(good(3));

        statistics.startOver();
        statisticsStatus = Status.OK;
        flush(good(4));
        report(0, 0);

        assertEquals(List.of(1L), rows.stream().map(Statistics::getCollectorPointsSent).toList());
    }

    // --- the profile ---

    /**
     * The profile as Ignition starts it: every interval a row arrives, with the points its own
     * storage engine sent and the backlog of its own store and forward engine.
     */
    @Test
    void theProfileReportsEveryInterval() throws Exception {
        provider = new FactryHistoryProvider(profileContext(), "factry-s", settingsFor(server.getPort()));
        // Before startup this is the profile's own engine, which store and forward calls
        StorageEngine own = provider.getStorageEngine().orElseThrow();
        provider.statisticsIntervalMs = 200;
        provider.startup();

        own.storeAtomic(List.of(good(1), good(2), bad(3))).toCompletableFuture().get(30, TimeUnit.SECONDS);
        waitFor(() -> rows.size() >= 3);

        assertEquals(3, rows.stream().mapToLong(Statistics::getCollectorPointsSent).sum());
        assertEquals(2, rows.stream().mapToLong(Statistics::getCollectorGoodPoints).sum());
        assertEquals(1, rows.stream().mapToLong(Statistics::getCollectorBadPoints).sum());
        assertTrue(rows.stream().allMatch(r -> r.getBufferCurrentSize() == 12), "11 pending and 1 quarantined");
        assertTrue(rows.stream().allMatch(r -> r.getSystemFreeDiskSpace() > 0), "of the gateway's data directory");
        assertTrue(rows.get(2).getCollectorUptime() > rows.get(0).getCollectorUptime());
        assertEquals(ProfileStatus.State.Good, provider.getStatus().getState());
    }

    /** The same profile on a Factry without an internal database keeps running and keeps storing. */
    @Test
    void theProfileKeepsCollectingWhenFactryRefusesStatistics() throws Exception {
        statisticsStatus = NO_INTERNAL_DATABASE;
        provider = new FactryHistoryProvider(profileContext(), "factry-s", settingsFor(server.getPort()));
        StorageEngine own = provider.getStorageEngine().orElseThrow();
        provider.statisticsIntervalMs = 100;
        List<ILoggingEvent> logged;
        try (LogCapture log = new LogCapture(CollectorStatistics.class.getName(), Level.INFO)) {
            provider.startup();
            waitFor(() -> statisticsCalls.get() >= 4);
            logged = log.events();
        }

        assertEquals(1, logged.size(), "said once in four tries: " + logged);
        assertEquals(ProfileStatus.State.Good, provider.getStatus().getState());
        assertEquals(StorageResult.Type.SUCCESS,
                own.storeAtomic(List.of(good(1))).toCompletableFuture().get(30, TimeUnit.SECONDS).type());
    }

    /**
     * Rows that wait belong to the collector they were counted for. A save for the same collector
     * keeps them; a save with another collector's token drops them, so they are not sent as the
     * new collector's.
     */
    @Test
    void aSaveForAnotherCollectorDropsTheRowsThatWait() throws Exception {
        statisticsStatus = NO_INTERNAL_DATABASE;
        provider = new FactryHistoryProvider(profileContext(), "factry-s", settingsFor(server.getPort()));
        StorageEngine own = provider.getStorageEngine().orElseThrow();
        provider.statisticsIntervalMs = 100;
        provider.startup();
        own.storeAtomic(List.of(good(1), good(2))).toCompletableFuture().get(30, TimeUnit.SECONDS);
        waitForRefusedRows(2);

        FactryHistorianSettings sameCollector = settingsFor(server.getPort());
        sameCollector.setDelimiter("/");
        assertTrue(provider.handleSettingsChange(sameCollector));
        statisticsStatus = Status.OK;
        waitFor(() -> !rows.isEmpty());
        waitFor(() -> rows.stream().mapToLong(Statistics::getCollectorPointsSent).sum() == 2);

        statisticsStatus = NO_INTERNAL_DATABASE;
        own.storeAtomic(List.of(good(3), good(4), good(5))).toCompletableFuture().get(30, TimeUnit.SECONDS);
        waitForRefusedRows(2);
        assertTrue(provider.handleSettingsChange(settingsFor(server.getPort(), "another-collector-uuid")));
        statisticsStatus = Status.OK;
        int before = rows.size();
        waitFor(() -> rows.size() >= before + 3);

        assertEquals(2, rows.stream().mapToLong(Statistics::getCollectorPointsSent).sum(),
                "the three points counted for the old collector are not reported as the new one's");
    }

    /** Waits until Factry refused {@code n} more rows, so the points written before are in a row that waits. */
    private void waitForRefusedRows(int n) throws InterruptedException {
        int from = statisticsCalls.get();
        waitFor(() -> statisticsCalls.get() >= from + n);
    }

    // --- helpers ---

    private void report(int pending, int quarantined) {
        statistics.report(client, Optional.of(engineInformation("factry-s", pending, quarantined)), DATA_DIR);
    }

    private void after(long seconds) {
        now.addAndGet(seconds * 1000);
    }

    private StorageResult<AtomicPoint<?>> flush(AtomicPoint<?>... points) throws Exception {
        return engine.storeAtomic(List.of(points)).toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    /** A point of one tag, {@code n} ms after the start, so every point has its own time. */
    private static AtomicPoint<?> good(int n) {
        return point("Flow", (double) n, QualityCode.Good, n);
    }

    private static AtomicPoint<?> bad(int n) {
        return point("Flow", (double) n, QualityCode.Bad, n);
    }

    private static AtomicPoint<?> point(String tag, Object value, QualityCode quality, int n) {
        return DataPointFactory.createAtomicPoint(value, quality, Instant.ofEpochMilli(START + n),
                QualifiedPath.newBuilder().setProvider("default").setTag("Pump1/" + tag).build());
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting");
            Thread.sleep(20);
        }
    }

    private static EngineInformation engineInformation(String name, int pending, int quarantined) {
        return EngineInformation.newBuilder().engineId(name).engineStatus(EngineStatus.fullyOperationStatus())
                .storeMetric(new Meter()).forwardMetric(new Meter())
                .totalPending(pending).totalQuarantined(quarantined).build();
    }

    private static GatewayContext gatewayContext() {
        MetricRegistry registry = new MetricRegistry();
        return (GatewayContext) Proxy.newProxyInstance(GatewayContext.class.getClassLoader(),
                new Class<?>[]{GatewayContext.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getMetricRegistry")) {
                        return registry;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A gateway whose store and forward engine for the profile holds 11 pending and 1 quarantined records. */
    private static GatewayContext profileContext() {
        MetricRegistry registry = new MetricRegistry();
        List<Resource> engines = new ArrayList<>();
        StoreAndForwardManager storeAndForward = (StoreAndForwardManager) Proxy.newProxyInstance(
                StoreAndForwardManager.class.getClassLoader(), new Class<?>[]{StoreAndForwardManager.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getEngineInformation" -> Optional.of(engineInformation((String) args[0], 11, 1));
                    case "registerSink", "unregisterSink" -> null;
                    case "getQuarantineInterface" -> Optional.empty();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        ConfigurationManager configuration = (ConfigurationManager) Proxy.newProxyInstance(
                ConfigurationManager.class.getClassLoader(), new Class<?>[]{ConfigurationManager.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getResources" -> new ArrayList<>(engines);
                    case "push" -> {
                        for (Object o : (List<?>) args[0]) {
                            engines.add(ChangeOperation.getResourceFromChange((ChangeOperation) o));
                        }
                        yield CompletableFuture.completedFuture(null);
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        SystemManager system = (SystemManager) Proxy.newProxyInstance(SystemManager.class.getClassLoader(),
                new Class<?>[]{SystemManager.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getDataDir" -> DATA_DIR;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return (GatewayContext) Proxy.newProxyInstance(GatewayContext.class.getClassLoader(),
                new Class<?>[]{GatewayContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMetricRegistry" -> registry;
                    case "getSystemManager" -> system;
                    case "getStoreAndForwardManager" -> storeAndForward;
                    case "getConfigurationManager" -> configuration;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A profile for the in-test Factry, which speaks plain text. */
    private static FactryHistorianSettings settingsFor(int port) {
        return settingsFor(port, "collector-uuid");
    }

    private static FactryHistorianSettings settingsFor(int port, String collector) {
        String payload = "{\"uuid\":\"" + collector + "\",\"name\":\"Ignition\","
                + "\"aud\":\"http://127.0.0.1\",\"grpc-port\":\"" + port + "\"}";
        FactryHistorianSettings settings = new FactryHistorianSettings();
        settings.setLegacyToken("e30." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig");
        settings.setPlainText(true);
        return settings;
    }
}
