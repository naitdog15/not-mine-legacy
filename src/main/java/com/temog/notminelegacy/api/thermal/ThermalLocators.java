package com.temog.notminelegacy.api.thermal;

import com.temog.notminelegacy.environment.temperature.internal.LocatorHook;

import java.util.Objects;

/**
 * Registration point of the optional {@link ThermalCandidateLocator}. At most one locator is active.
 * Server side only: the locator is only ever consulted from a scan of a {@code ServerLevel}.
 *
 * <p>Callers pass the {@link #API_REVISION} constant they were compiled against; a different
 * runtime revision rejects the registration, so a stale add-on falls back to NML's own scan instead
 * of calling a changed interface.
 */
public final class ThermalLocators {

    /** Revision of this API; bumped on any incompatible change to the locator contract. */
    public static final int API_REVISION = 1;

    private ThermalLocators() {}

    /**
     * Registers {@code locator}, owned by {@code token}.
     *
     * @param token       identity of the owner, needed to unregister (compared by {@code equals})
     * @param apiRevision the {@link #API_REVISION} the caller was compiled against
     * @return true when accepted; false (with a log line) on a revision mismatch or when another
     *         owner already holds the slot. Registering again with the same token replaces the
     *         locator and clears a fault latch.
     */
    public static boolean register(Object token, int apiRevision, ThermalCandidateLocator locator) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(locator, "locator");
        return LocatorHook.register(token, apiRevision, locator);
    }

    /** Removes the locator owned by {@code token}; false when none, or owned by another token. */
    public static boolean unregister(Object token) {
        return LocatorHook.unregister(token);
    }

    /** Whether a locator is currently registered (it may still be latched off after a fault). */
    public static boolean isRegistered() {
        return LocatorHook.active() != null;
    }
}
