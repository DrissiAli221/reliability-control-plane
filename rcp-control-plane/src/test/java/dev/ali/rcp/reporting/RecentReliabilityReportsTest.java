package dev.ali.rcp.reporting;

import dev.ali.rcp.availability.AvailabilityMonitorNotFoundException;
import dev.ali.rcp.availability.AvailabilityRepository;
import dev.ali.rcp.availability.ReportWindow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecentReliabilityReportsTest {
    private static final BigDecimal SLO = new BigDecimal("99.9");

    private final ReliabilityReportService service = mock(ReliabilityReportService.class);
    private final AvailabilityRepository monitors = mock(AvailabilityRepository.class);
    private final AtomicLong nanos = new AtomicLong();
    private final RecentReliabilityReports recent = new RecentReliabilityReports(service, monitors, nanos::get);
    private final UUID monitorId = UUID.randomUUID();

    @BeforeEach
    void ownedMonitorWithAFreshReportPerBuild() {
        when(monitors.ownerHasMonitor("owner", monitorId)).thenReturn(true);
        when(service.generate(any(), any(), any(), any(), any())).thenAnswer(call -> report());
    }

    @Test
    void reusesAPresetReportUntilItExpires() {
        ReliabilityReport first = generate(7);
        nanos.addAndGet(RecentReliabilityReports.TIME_TO_LIVE.toNanos() - 1);
        assertThat(generate(7)).isSameAs(first);

        nanos.incrementAndGet();
        assertThat(generate(7)).isNotSameAs(first);
    }

    @Test
    void keepsPeriodsAndTargetsApart() {
        generate(7);
        generate(30);
        recent.generate("owner", monitorId, ReportWindow.resolve(null, null, 7), new BigDecimal("95"));
        verifyBuilds(3);
    }

    @Test
    void aMonitorTheCallerNoLongerOwnsIsNotServedFromMemory() {
        generate(7);
        when(monitors.ownerHasMonitor("owner", monitorId)).thenReturn(false);

        assertThatThrownBy(() -> generate(7)).isInstanceOf(AvailabilityMonitorNotFoundException.class);
        assertThatThrownBy(() -> recent.generate("someone-else", monitorId, ReportWindow.resolve(null, null, 7), SLO))
                .isInstanceOf(AvailabilityMonitorNotFoundException.class);
    }

    @Test
    void explicitWindowsAreAlwaysBuilt() {
        Instant to = Instant.parse("2026-12-01T00:00:00Z");
        ReportWindow window = ReportWindow.resolve(to.minusSeconds(60), to, null);
        recent.generate("owner", monitorId, window, SLO);
        recent.generate("owner", monitorId, window, SLO);
        verifyBuilds(2);
    }

    @Test
    void aFailedBuildIsRetriedByTheNextRequest() {
        when(service.generate(any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenAnswer(call -> report());

        assertThatThrownBy(() -> generate(7)).hasMessage("database unavailable");
        assertThat(generate(7)).isNotNull();
    }

    @Test
    void aBuildSlowerThanTheLifetimeIsStillShared() throws Exception {
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(service.generate(any(), any(), any(), any(), any())).thenAnswer(call -> {
            building.countDown();
            finish.await();
            return report();
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> generate(7));
            building.await();
            nanos.addAndGet(RecentReliabilityReports.TIME_TO_LIVE.toNanos() * 2);
            // Another period's request sweeps expired entries; the report still being built must survive it.
            doReturn(report()).when(service).generate(any(), any(), any(), any(), eq(BigDecimal.ONE));
            recent.generate("owner", monitorId, ReportWindow.resolve(null, null, 30), BigDecimal.ONE);
            var second = executor.submit(() -> generate(7));
            finish.countDown();
            assertThat(second.get()).isSameAs(first.get());
        }
        assertThat(generate(7)).isNotNull();
        verifyBuilds(2);
    }

    @Test
    void simultaneousRequestsShareOneBuild() throws Exception {
        when(service.generate(any(), any(), any(), any(), any())).thenAnswer(call -> {
            Thread.sleep(100);
            return report();
        });
        Callable<ReliabilityReport> request = () -> generate(7);
        try (var executor = Executors.newFixedThreadPool(4)) {
            for (var response : executor.invokeAll(List.of(request, request, request, request))) {
                assertThat(response.get()).isNotNull();
            }
        }
        verifyBuilds(1);
    }

    private ReliabilityReport generate(int days) {
        return recent.generate("owner", monitorId, ReportWindow.resolve(null, null, days), SLO);
    }

    private void verifyBuilds(int count) {
        verify(service, times(count)).generate(any(), any(), any(), any(), any());
    }

    private static ReliabilityReport report() {
        return new ReliabilityReport("rcp-report-v1", Instant.EPOCH, null, "name", "https://example.com",
                null, null, null, List.of(), false, List.of(), List.of());
    }
}
