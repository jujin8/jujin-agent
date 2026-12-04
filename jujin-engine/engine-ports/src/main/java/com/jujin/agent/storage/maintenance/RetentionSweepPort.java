package com.jujin.agent.storage.maintenance;

import java.util.List;

/** 运行期文件/行清理能力；具体存储清理留在 adapter。 */
public interface RetentionSweepPort {
    record Summary(int purgedFiles, int purgedRows, List<String> bloated) {}
    Summary runForPort();
}
