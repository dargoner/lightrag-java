package io.github.lightrag.temporal;

/**
 * Complete temporal state of one workspace as carried by snapshot schema v3 and content export v2.
 *
 * <p>Restore replaces the workspace partition instead of merging, so importing an artifact into a
 * workspace that already has temporal rows cannot leave stale assertions, events or projections
 * behind. Implementations must treat the lifecycle event stream as authoritative and recompute
 * materialized windows during restore.</p>
 */
public interface TemporalStateStore {

    /** Schema version of the temporal section inside snapshot v3 / content export v2. */
    int SCHEMA_VERSION = 1;

    TemporalSnapshot capture(String workspaceId);

    void restore(String workspaceId, TemporalSnapshot snapshot);
}
