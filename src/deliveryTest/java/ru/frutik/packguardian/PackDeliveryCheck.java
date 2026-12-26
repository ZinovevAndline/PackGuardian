package ru.frutik.packguardian;

import static java.util.concurrent.TimeUnit.SECONDS;
import static ru.frutik.packguardian.PackDelivery.Action.*;
import static ru.frutik.packguardian.PackDelivery.Stage.*;

/** Standalone Gradle deliveryCheck, without sleeping or starting a Minecraft server. */
public final class PackDeliveryCheck {
    private static long at(long seconds) { return SECONDS.toNanos(seconds); }
    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var defaults = new PackDelivery.Policy(240, 300, 1, true);
        var slow = new PackDelivery("pack", 100, 1, true, 0);
        require(slow.advance(ACCEPTED, at(239)), "accepted");
        require(slow.check(defaults, at(240)) == WAIT, "old absolute timeout");
        slow.transfer.start(at(400));
        require(slow.check(defaults, at(479)) == WAIT, "GET began");
        slow.transfer.progress(80, at(550));
        require(slow.sentPercent() == 80 && slow.windowStage().equals("accepted"), "window HTTP progress");
        require(slow.check(defaults, at(640)) == WAIT, "active download");
        slow.transfer.progress(100, at(750));
        slow.transfer.end(true, false, at(751));
        require(!slow.loaded(), "HTTP completion cannot unlock gameplay");
        require(slow.advance(DOWNLOADED, at(770)), "downloaded");
        require(slow.sentPercent() == 100 && slow.windowStage().equals("downloaded"), "window application stage");
        require(!slow.advance(ACCEPTED, at(810)), "late acceptance");
        require(!slow.advance(DOWNLOADED, at(860)), "duplicate downloaded");
        require(!slow.scheduleRetry(defaults), "do not resend while applying");
        require(slow.check(defaults, at(1070) - 1) == WAIT, "allow full apply window");
        require(slow.check(defaults, at(1070)) == TIMEOUT, "apply timeout");
        require(slow.advance(LOADED, at(1070)), "success");
        require(!slow.matches(slow.id) && slow.check(defaults, at(3000)) == WAIT, "terminal success");

        var idle = new PackDelivery("pack", 100, 1, true, 0);
        require(idle.check(defaults, at(240) - 1) == WAIT, "allow full download window");
        require(idle.check(defaults, at(240)) == RETRY, "one retry on first stall");
        require(idle.scheduleRetry(defaults) && !idle.scheduleRetry(defaults), "single pending retry");
        require(idle.check(defaults, at(250)) == WAIT && idle.matches(idle.id), "backoff accepts late status");
        require(idle.advance(DOWNLOADED, at(251)) && !idle.retryPending(), "late download cancels retry");
        require(idle.advance(LOADED, at(252)) && idle.loaded(), "late success is preserved");
        var lateSuccess = new PackDelivery("pack", 100, 1, true, 0);
        require(lateSuccess.scheduleRetry(defaults) && lateSuccess.advance(LOADED, at(241))
                && !lateSuccess.retryPending(), "direct success cancels retry");
        var retry = new PackDelivery("pack", 100, 2, true, at(242));
        require(!retry.matches(idle.id) && retry.matches(retry.id), "isolate attempts");
        retry.advance(ACCEPTED, at(243));
        retry.transfer.start(at(244));
        retry.transfer.progress(50, at(245));
        retry.transfer.end(false, false, at(246));
        retry.transfer.start(at(250));
        retry.transfer.progress(50, at(251));
        retry.transfer.end(false, false, at(252));
        require(!retry.advance(ACCEPTED, at(350)), "ignore duplicate status");
        require(retry.check(defaults, at(485) - 1) == WAIT, "last new byte");
        require(retry.check(defaults, at(485)) == TIMEOUT, "replay does not extend timeout");
        require(!retry.scheduleRetry(defaults), "retry cap");
        require(retry.check(new PackDelivery.Policy(240, 300, 1, false), at(900)) == WAIT, "disabled timer");
        var blocked = new PackDelivery("pack", 100, 1, true, 0);
        blocked.transfer.start(at(1));
        blocked.transfer.start(at(2));
        blocked.transfer.end(false, true, at(31));
        require(blocked.check(defaults, at(32)) == WAIT, "concurrent GET is still active");
        blocked.transfer.end(false, true, at(32));
        require(blocked.check(defaults, at(33)) == RETRY, "stalled writer triggers retry");
        blocked.transfer.start(at(34));
        require(blocked.check(defaults, at(35)) == WAIT, "client has reconnected");
        blocked.transfer.end(true, false, at(36));
        require(blocked.check(defaults, at(37)) == WAIT, "completed GET overrides stalled stream");
        require(blocked.advance(DOWNLOADED, at(38)), "applying");
        blocked.transfer.start(at(39));
        blocked.transfer.end(false, true, at(69));
        require(blocked.check(defaults, at(70)) == WAIT, "preserve application phase");
        var cached = new PackDelivery("pack", 100, 1, false, 0);
        require(cached.sentPercent() == -1, "unknown progress without HTTP");
        var partial = new PackDelivery("pack", 100, 1, true, 0);
        partial.transfer.start(at(1));
        partial.transfer.progress(20, at(2));
        partial.transfer.end(false, false, at(3));
        require(partial.check(defaults, at(6)-1) == WAIT, "give client time to reconnect");
        require(partial.check(defaults, at(6)) == RETRY, "partial socket reset");
        partial.transfer.start(at(7));
        require(partial.transferring(), "recovery is active");
        require(partial.check(defaults, at(8)) == WAIT, "do not interrupt an active recovery");
        partial.transfer.end(false, false, at(9));
        partial.advance(DOWNLOADED, at(10));
        require(partial.check(defaults, at(20)) == WAIT, "late download acknowledgement");
        require(cached.advance(LOADED, at(3)) && cached.check(defaults, at(400)) == WAIT, "cached pack");
        var policy = new PackDelivery.Policy(1, 0, 4, true);
        require(policy.idleSeconds() == 10 && policy.applySeconds() == 10 && policy.retries() == 3, "limits");
        System.out.println("PASS PackDelivery 240s idle, 300s application, progress, retries and cached success");
    }
}
