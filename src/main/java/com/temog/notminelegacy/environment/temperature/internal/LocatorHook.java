package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.api.thermal.ThermalCandidateLocator;
import com.temog.notminelegacy.api.thermal.ThermalLocators;
import org.slf4j.Logger;

import javax.annotation.Nullable;

/**
 * Not API. Holds the one registered {@link ThermalCandidateLocator} behind {@link ThermalLocators}
 * and the counters of the candidate path. The registration is one volatile reference, so a mod
 * registering from a loader thread is safe; the counters are written on the server thread only.
 * Null by default: {@link LocalField} then takes exactly its original walk.
 */
public final class LocatorHook {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** An owner and its locator; {@code faulted} is set once it threw. */
    public static final class Registration {
        final Object token;
        final ThermalCandidateLocator locator;
        volatile boolean faulted;

        Registration(Object token, ThermalCandidateLocator locator) {
            this.token = token;
            this.locator = locator;
        }

        public ThermalCandidateLocator locator() {
            return locator;
        }
    }

    private static volatile Registration registration;

    /** Scans that used the candidate path. */
    public static long hits;
    /** Scans where the locator answered UNAVAILABLE or null. */
    public static long unavailable;
    /** Scans where the locator answered for another generation. */
    public static long stale;
    /** Locator calls that threw. */
    public static long faults;

    private LocatorHook() {}

    public static synchronized boolean register(Object token, int apiRevision, ThermalCandidateLocator locator) {
        if (apiRevision != ThermalLocators.API_REVISION) {
            LOGGER.warn("[NML] thermal locator rejected: caller API revision {} but NML has {}", apiRevision, ThermalLocators.API_REVISION);
            return false;
        }
        Registration current = registration;
        if (current != null && !current.token.equals(token)) {
            LOGGER.warn("[NML] thermal locator rejected: slot already held by {}", current.token);
            return false;
        }
        registration = new Registration(token, locator);
        return true;
    }

    public static synchronized boolean unregister(Object token) {
        Registration current = registration;
        if (current == null || !current.token.equals(token)) {
            return false;
        }
        registration = null;
        return true;
    }

    /** The registered locator, or null. */
    @Nullable
    public static Registration active() {
        return registration;
    }

    /** The registration to consult, or null when none or latched off by a fault. */
    @Nullable
    static Registration usable() {
        Registration r = registration;
        return r == null || r.faulted ? null : r;
    }

    static void fault(Registration r, Throwable t) {
        faults++;
        if (!r.faulted) {
            r.faulted = true;
            LOGGER.warn("[NML] thermal locator of {} threw; it is not consulted again until re-registered", r.token, t);
        }
    }

    /** Test support: zero the counters. */
    public static void resetCounters() {
        hits = 0L;
        unavailable = 0L;
        stale = 0L;
        faults = 0L;
    }
}
