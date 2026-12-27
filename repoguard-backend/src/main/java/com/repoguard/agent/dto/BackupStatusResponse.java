package com.repoguard.agent.dto;

import java.time.Instant;
import java.util.Map;

/** restoreVerified reflects the last recorded rehearsal, never a live integrity check. */
public record BackupStatusResponse(
    String status, Instant checkedAt, Instant startedAt, Instant finishedAt,
    Long ageSeconds, int maxAgeHours, Integer retained, Long archiveBytes, String reasonCode,
    boolean restoreVerified, boolean archiveIntegrityChecked,
    boolean processLivenessChecked, boolean timerEnabledChecked, Map<String, Long> metrics
) { }
