package com.jujin.agent.storage.maintenance;

import java.util.List;

/** abilities 所需因子归档维护能力；文件/DB 执行留在 storage adapter。 */
public interface FactorArchiveMaintenancePort {

    enum Outcome { DRY_RUN, DONE, NOOP, PARTIAL, FAILED }

    record Report(Outcome outcome, boolean dryRun, int keepYears,
                  List<Integer> activeYears, List<Integer> pendingYears,
                  List<Integer> archivedYears, long activeRowsBefore, long activeRowsAfter,
                  long archiveBytes, String message) {}

    Report maintainForPort(boolean dryRun, Integer keepYearsOverride, boolean precomputeRunning);
}
