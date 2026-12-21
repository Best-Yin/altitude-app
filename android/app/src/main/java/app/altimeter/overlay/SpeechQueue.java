package app.altimeter.overlay;

/**
 * Makes sure a warning is heard. The speech engine takes a moment to start and can fail outright;
 * a warning raised meanwhile is held briefly and spoken once the engine is ready, or replaced by a tone.
 * No Android classes, so it can be tested directly.
 */
final class SpeechQueue {

    interface Voice {
        /** Returns false when the text could not be handed to the engine. */
        boolean speak(String text);
    }

    interface Tone {
        void beep();
    }

    enum Status { STARTING, READY, FAILED }

    static final long HOLD_MS = 8000; // a warning older than this is no longer worth saying

    private final Voice voice;
    private final Tone tone;
    private Status status = Status.STARTING;
    private String pending;
    private long pendingAt;

    SpeechQueue(Voice voice, Tone tone) {
        this.voice = voice;
        this.tone = tone;
    }

    Status status() {
        return status;
    }

    void say(String text, long now) {
        if (status == Status.READY) {
            if (!voice.speak(text)) tone.beep();
        } else if (status == Status.STARTING) {
            pending = text; // the newest warning wins
            pendingAt = now;
        } else {
            tone.beep();
        }
    }

    void onReady(long now) {
        status = Status.READY;
        String p = pending;
        pending = null;
        if (p != null && now - pendingAt <= HOLD_MS && !voice.speak(p)) tone.beep();
    }

    void onFailed(long now) {
        status = Status.FAILED;
        boolean fresh = pending != null && now - pendingAt <= HOLD_MS;
        pending = null;
        if (fresh) tone.beep();
    }

    /** The engine is being started again after a failure. */
    void onRestart() {
        status = Status.STARTING;
    }

    /** The engine accepted a text but could not speak it. */
    void onUtteranceError() {
        tone.beep();
    }
}
