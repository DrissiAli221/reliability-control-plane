package dev.ali.rcp.reporting;

import dev.ali.rcp.availability.AvailabilityMonitorNotFoundException;
import dev.ali.rcp.availability.AvailabilityRepository;
import dev.ali.rcp.availability.ReportWindow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Shares one report between console pages that ask for the same preset period within {@link #TIME_TO_LIVE}. The monitor
 * page asks twice (its tiles and its chart), and every demo visitor sees the same monitors. Requests that arrive while
 * a report is being built wait for it without holding a database connection. Downloads and explicit windows skip this.
 */
@Component
public class RecentReliabilityReports {
    static final Duration TIME_TO_LIVE = Duration.ofSeconds(30);

    private final ReliabilityReportService service;
    private final AvailabilityRepository monitors;
    private final LongSupplier nanoTime;
    private final Map<Key, Entry> entries = new ConcurrentHashMap<>();

    @Autowired
    public RecentReliabilityReports(ReliabilityReportService service, AvailabilityRepository monitors) {
        this(service, monitors, System::nanoTime);
    }

    RecentReliabilityReports(ReliabilityReportService service, AvailabilityRepository monitors, LongSupplier nanoTime) {
        this.service = Objects.requireNonNull(service);
        this.monitors = Objects.requireNonNull(monitors);
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    public ReliabilityReport generate(String ownerSubject, UUID monitorId, ReportWindow window, BigDecimal sloTargetPercent) {
        if (window.days() == null) {
            return service.generate(ownerSubject, monitorId, window.from(), window.to(), sloTargetPercent);
        }
        // Checked on every request, so a deleted monitor is gone at once rather than when its report expires.
        if (!monitors.ownerHasMonitor(ownerSubject, monitorId)) {
            throw new AvailabilityMonitorNotFoundException();
        }
        long now = nanoTime.getAsLong();
        entries.values().removeIf(entry -> entry.expired(now));
        Key key = new Key(ownerSubject, monitorId, window.days(), sloTargetPercent);
        Entry entry = entries.computeIfAbsent(key, missing -> new Entry());
        // Locks this one report only.
        synchronized (entry) {
            if (entry.built == null) {
                try {
                    ReliabilityReport report = service.generate(
                            ownerSubject, monitorId, window.from(), window.to(), sloTargetPercent);
                    entry.built = new Built(report, nanoTime.getAsLong());
                } finally {
                    if (entry.built == null) {
                        entries.remove(key, entry);
                    }
                }
            }
            return entry.built.report();
        }
    }

    private record Key(String ownerSubject, UUID monitorId, int days, BigDecimal sloTargetPercent) {
    }

    private static final class Entry {
        /** Null while the report is being built: a slow build must not expire, or it would be started again alongside. */
        private volatile Built built;

        private boolean expired(long now) {
            Built current = built;
            return current != null && now - current.finishedAt() >= TIME_TO_LIVE.toNanos();
        }
    }

    private record Built(ReliabilityReport report, long finishedAt) {
    }
}
