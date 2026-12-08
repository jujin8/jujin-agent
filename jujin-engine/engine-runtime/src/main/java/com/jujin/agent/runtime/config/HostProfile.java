package com.jujin.agent.runtime.config;

/**
 * Host profile supplied by the embedding application.
 *
 * <p>Engine code must not read {@code agent.profile} directly. Local and cloud
 * composition roots bind the appropriate implementation; test conveniences use
 * the local default.
 */
public interface HostProfile {

    boolean isCloud();

    default boolean isLocal() {
        return !isCloud();
    }

    static HostProfile local() {
        return () -> false;
    }

    static HostProfile cloud() {
        return () -> true;
    }
}
