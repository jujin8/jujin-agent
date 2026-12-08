package com.jujin.agent.content.search;

import java.util.Map;

/** Read-only fallback used by hosts without local config persistence. */
public final class EmptySiteRepository implements SiteRepository {

    @Override public Map<String, SiteSpec> loadUserSites() { return Map.of(); }

    @Override public void saveUserSites(Map<String, SiteSpec> userSites) {
        throw new UnsupportedOperationException("this host does not support site config persistence");
    }
}
