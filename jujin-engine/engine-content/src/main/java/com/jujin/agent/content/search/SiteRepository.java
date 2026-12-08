package com.jujin.agent.content.search;

import java.util.Map;

/** Persistence port for user-defined web-search site recipes. */
public interface SiteRepository {

    Map<String, SiteSpec> loadUserSites();

    void saveUserSites(Map<String, SiteSpec> userSites);
}
