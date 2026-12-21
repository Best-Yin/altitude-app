package app.altimeter.overlay;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 12. The speech engine is slow to start, or fails. */
public class SpeechQueueTest {
    private final List<String> spoken = new ArrayList<>();
    private int beeps;
    private boolean accept = true;
    private final SpeechQueue q = new SpeechQueue(text -> {
        if (accept) spoken.add(text);
        return accept;
    }, () -> beeps++);

    @Test
    public void warningRaisedWhileStartingIsSpokenOnceReady() {
        q.say("前方500 公尺測速照相", 1000);
        assertEquals(0, spoken.size());
        q.onReady(4000);
        assertEquals(1, spoken.size());
        q.onReady(5000);
        assertEquals("not repeated", 1, spoken.size());
    }

    @Test
    public void staleWarningIsDropped() {
        q.say("前方500 公尺測速照相", 1000);
        q.onReady(1000 + SpeechQueue.HOLD_MS + 1);
        assertEquals(0, spoken.size());
        assertEquals(0, beeps);
    }

    @Test
    public void engineFailureFallsBackToATone() {
        q.say("前方500 公尺測速照相", 1000);
        q.onFailed(2000);
        assertEquals("the waiting warning becomes a tone", 1, beeps);
        q.say("前方300 公尺測速照相", 9000);
        assertEquals("later warnings too", 2, beeps);
        assertEquals(0, spoken.size());
    }

    @Test
    public void engineRecoveringAfterARestartSpeaksAgain() {
        q.onFailed(1000);
        q.onRestart();
        q.say("前方500 公尺測速照相", 2000);
        q.onReady(3000);
        assertEquals(1, spoken.size());
        q.say("已超速", 4000);
        assertEquals(2, spoken.size());
        assertEquals(0, beeps);
    }

    @Test
    public void refusedOrFailedUtteranceBecomesATone() {
        q.onReady(0);
        accept = false;
        q.say("前方500 公尺測速照相", 1000);
        assertEquals(1, beeps);
        q.onUtteranceError();
        assertEquals(2, beeps);
    }
}
