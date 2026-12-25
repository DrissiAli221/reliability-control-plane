package dev.ali.rcp;

import dev.ali.rcp.availability.AvailabilityRepository;
import dev.ali.rcp.monitors.MonitorHistoryRepository;
import dev.ali.rcp.reporting.ReliabilityReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Queries that read a monitor's whole history must be answerable from the index alone. A column added to one of them but
 * not to its covering index brings back one table read per check, which stalled the demo. The planner is told to avoid
 * the alternatives because the test tables are tiny; an index that does not cover the query still shows as "Index Scan".
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Transactional
class ReportQueryPlanTest {
    private static final UUID MONITOR = UUID.randomUUID();
    private static final Instant TO = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant FROM = TO.minusSeconds(30 * 86_400L);
    private static final String RESULTS = "Index Only Scan using probe_results_monitor_time_covering_idx";
    private static final String EXECUTIONS = "Index Only Scan using probe_executions_monitor_time_covering_idx";

    @Autowired
    private DataSource dataSource;

    private ExplainingJdbcTemplate jdbc;

    @BeforeEach
    void preferIndexes() {
        jdbc = new ExplainingJdbcTemplate(dataSource);
        jdbc.execute("SET LOCAL enable_seqscan = off");
        jdbc.execute("SET LOCAL enable_bitmapscan = off");
    }

    @Test
    void reportQueriesReadOnlyTheIndexes() {
        var reports = new ReliabilityReportRepository(jdbc);
        reports.latencySamples(MONITOR, FROM, TO);
        assertThat(jdbc.lastPlan).contains(RESULTS);
        reports.sourceDataWatermark(MONITOR, FROM, TO);
        assertThat(jdbc.lastPlan).contains(RESULTS, EXECUTIONS);

        new AvailabilityRepository(jdbc).countExecutionVerdicts(MONITOR, FROM, TO);
        assertThat(jdbc.lastPlan).contains(EXECUTIONS);
    }

    @Test
    void historyAndChartQueriesReadOnlyTheIndexes() {
        var history = new MonitorHistoryRepository(jdbc);
        history.dailyEvidence(List.of(MONITOR), LocalDate.parse("2026-09-02"), LocalDate.parse("2026-12-01"));
        assertThat(jdbc.lastPlan).contains(EXECUTIONS);
        history.latencyCells(MONITOR, FROM, TO, 3600, List.of(50L, 100L));
        assertThat(jdbc.lastPlan).contains(RESULTS);
        history.latencyPercentiles(MONITOR, FROM, TO, 3600);
        assertThat(jdbc.lastPlan).contains(RESULTS);
        history.windowPercentiles(MONITOR, FROM, TO);
        assertThat(jdbc.lastPlan).contains(RESULTS);
    }

    /** Explains each parameterized query exactly as the repository wrote it, then runs it. */
    private static final class ExplainingJdbcTemplate extends JdbcTemplate {
        private String lastPlan = "";

        private ExplainingJdbcTemplate(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public <T> T query(String sql, PreparedStatementSetter setter, ResultSetExtractor<T> extractor) {
            StringBuilder plan = new StringBuilder();
            super.query("EXPLAIN " + sql, setter, rows -> {
                while (rows.next()) {
                    plan.append(rows.getString(1)).append('\n');
                }
                return null;
            });
            lastPlan = plan.toString();
            return super.query(sql, setter, extractor);
        }
    }
}
