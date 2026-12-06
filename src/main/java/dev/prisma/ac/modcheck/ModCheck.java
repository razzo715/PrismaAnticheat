package dev.prisma.ac.modcheck;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

/**
 * v10: the modcheck "check", so it can use flags, VL and punishments like
 * all the others. The logic lives in {@link ModCheckService}.
 */
public final class ModCheck extends Check {

    public ModCheck(PlayerData data) {
        super(data, "Client", "modcheck");
    }

    public boolean enabled() {
        return isEnabled();
    }

    public double value(String key, double fallback) {
        return setting(key, fallback);
    }

    /** Cheat client found. */
    public void report(String info) {
        fail(info);
    }
}
