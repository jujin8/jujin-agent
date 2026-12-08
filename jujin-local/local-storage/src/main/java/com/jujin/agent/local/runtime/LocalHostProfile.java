package com.jujin.agent.local.runtime;

/**
 * Local-host deployment flag.
 *
 * <p>This helper belongs to the local host, not to engine. It exists only for
 * local setup/settings and local background-task defaults; engine capabilities
 * receive an injected {@code HostProfile} instead.
 */
public final class LocalHostProfile {

    public static final String PROPERTY = "agent.profile";
    public static final String CLOUD = "cloud";

    private LocalHostProfile() {}

    public static boolean isCloud() {
        return CLOUD.equalsIgnoreCase(System.getProperty(PROPERTY));
    }

    public static boolean isLocal() {
        return !isCloud();
    }
}
