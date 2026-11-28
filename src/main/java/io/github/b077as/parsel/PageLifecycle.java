package io.github.b077as.parsel;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * What Java knows about the page that is in one window: whether it replaced an earlier one (after a crash or a reload), and
 * whether it can be asked before the window closes.
 *
 * <p>Closing: only the page knows what would be lost (an unsent message, a move still on its way to the server), so a close
 * request is sent to it as {@value #CLOSE_REQUESTED}. It confirms at once that it heard ({@link #acknowledge}) and answers
 * once the user has decided or the work is done ({@link #answer}). A page that is not there, or does not confirm in time,
 * cannot keep the window open.
 */
final class PageLifecycle {

    static final String CLOSE_REQUESTED = "window.closeRequested";

    /** How long the page has to confirm a close request; generous, because a busy page must not lose work to it. */
    private static final Duration ACKNOWLEDGE_WITHIN = Duration.ofSeconds(5);

    private final BiConsumer<String, Object> events;
    private final Duration acknowledgeWithin;
    private boolean attached;
    private boolean listening;
    private long questions;
    private Question open;

    private static final class Question {
        private final long id;
        private final CompletableFuture<Boolean> allowed = new CompletableFuture<>();
        private boolean acknowledged;

        private Question(long id) {
            this.id = id;
        }
    }

    /** @param replacesEarlierPage true when the very first page already follows another one (a window made again) */
    PageLifecycle(BiConsumer<String, Object> events, boolean replacesEarlierPage) {
        this(events, replacesEarlierPage, ACKNOWLEDGE_WITHIN);
    }

    PageLifecycle(BiConsumer<String, Object> events, boolean replacesEarlierPage, Duration acknowledgeWithin) {
        this.events = events;
        this.attached = replacesEarlierPage;
        this.acknowledgeWithin = acknowledgeWithin;
    }

    /**
     * A page has started. Returns whether an earlier page was there before it. The new page is not asked about closing until
     * it says it is {@link #ready}.
     */
    synchronized boolean attach() {
        boolean replaced = attached;
        attached = true;
        gone();
        return replaced;
    }

    /** The page is on screen and listens for close requests. */
    synchronized void ready() {
        listening = true;
    }

    /** The page crashed, failed to load or is being replaced: a question it was asked is dropped and the window stays. */
    synchronized void gone() {
        listening = false;
        if (open != null) {
            Question question = open;
            open = null;
            question.allowed.complete(false);
        }
    }

    /** Whether a question is waiting for its answer. */
    synchronized boolean isAsking() {
        return open != null;
    }

    /**
     * The window was asked to close. Completes with whether it may; at once when there is no page to ask. While a question is
     * waiting, asking again gives the same answer.
     *
     * @param unsentElsewhere how many other windows hold a message that was not sent and would close with this one
     */
    CompletionStage<Boolean> askToClose(int unsentElsewhere) {
        Question question;
        synchronized (this) {
            if (!listening) {
                return CompletableFuture.completedFuture(true);
            }
            if (open != null) {
                return open.allowed;
            }
            question = new Question(++questions);
            open = question;
        }
        events.accept(CLOSE_REQUESTED, Map.of("id", question.id, "unsentElsewhere", unsentElsewhere));
        CompletableFuture.delayedExecutor(acknowledgeWithin.toMillis(), TimeUnit.MILLISECONDS).execute(() -> giveUp(question));
        return question.allowed;
    }

    /** The page heard the question. Returns false if that question is no longer open. */
    synchronized boolean acknowledge(long id) {
        if (open == null || open.id != id) {
            return false;
        }
        open.acknowledged = true;
        return true;
    }

    /** The decision. An answer to a question that is no longer open is ignored. */
    synchronized void answer(long id, boolean close) {
        if (open != null && open.id == id) {
            Question question = open;
            open = null;
            question.allowed.complete(close);
        }
    }

    private synchronized void giveUp(Question question) {
        if (open == question && !question.acknowledged) {
            System.getLogger(PageLifecycle.class.getName()).log(System.Logger.Level.WARNING,
                    "The page did not respond to a close request; closing the window");
            open = null;
            listening = false;
            question.allowed.complete(true);
        }
    }
}
