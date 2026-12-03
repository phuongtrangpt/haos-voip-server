package vn.vietphuong.voip;

import java.util.HashSet;
import java.util.Set;
import org.linphone.core.Core;

/** Local registration state. The SDK registers on demand when a call starts. */
final class SipIndicator {
    private static final Set<Core> registered = new HashSet<>();
    private static Runnable listener;

    private SipIndicator() {
    }

    static boolean isRegistered() {
        return !registered.isEmpty();
    }

    static void setRegistered(Core core, boolean active) {
        boolean changed = active ? registered.add(core) : registered.remove(core);
        if (changed && listener != null) listener.run();
    }

    static void observe(Runnable callback) {
        listener = callback;
        if (callback != null) callback.run();
    }
}
