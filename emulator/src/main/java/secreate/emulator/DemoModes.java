package secreate.emulator;

import org.springframework.stereotype.Component;

@Component
class DemoModes {
    private volatile Modes modes = new Modes(false, false, false, false, false);

    Modes current() {
        return modes;
    }

    void update(Modes modes) {
        this.modes = modes;
    }

    record Modes(boolean unavailable, boolean loseResponse, boolean delayNotification,
                 boolean repeatNotification, boolean failExecution) {}
}
