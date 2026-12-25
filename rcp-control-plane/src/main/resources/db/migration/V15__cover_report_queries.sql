-- Reports, the uptime history and the latency chart read one monitor's checks over up to 90 days. The indexes found the
-- rows, but every value came from the table, where one monitor's rows are spread over nearly as many pages as there are
-- rows: a 30-day report read about 20,000 pages and took 14 s in the demo, holding up everything else on that disk.
-- Carrying the few columns those queries need lets PostgreSQL answer from the index alone.
--
-- Each index replaces the one with the same key, so writes maintain no extra index. Flyway runs this in one transaction
-- before the application starts serving; the old files are freed only at commit, so both sets need disk space until then.

DROP INDEX probe_results_monitor_time_idx;
CREATE INDEX probe_results_monitor_time_covering_idx
    ON probe_results (monitor_id, scheduled_at)
    INCLUDE (probe_region, outcome, latency_ms, bot_protection, received_at);

DROP INDEX probe_executions_monitor_time_idx;
CREATE INDEX probe_executions_monitor_time_covering_idx
    ON probe_executions (monitor_id, scheduled_at)
    INCLUDE (status, verdict, finalized_at);

-- An index-only scan still visits the table for pages vacuum has not marked all-visible. The default thresholds (20% of
-- the table) left that to about once every ten days, so the recent rows every report reads were never covered.
ALTER TABLE probe_results SET (
    autovacuum_vacuum_scale_factor = 0.01,
    autovacuum_vacuum_insert_scale_factor = 0.01
);
ALTER TABLE probe_executions SET (
    autovacuum_vacuum_scale_factor = 0.01,
    autovacuum_vacuum_insert_scale_factor = 0.01
);
